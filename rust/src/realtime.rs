//! Realtime bindings (opngw ADR-0154–0156): TURN credentials like Cloudflare's TURN service, calls
//! of Cloudflare's Realtime SFU API and meetings like RealtimeKit, for the environment's own TURN
//! key and SFU app, which opngw creates on first use. The runner's bindings proxy forwards the
//! calls below `/v1/realtime/{name}/` with the environment's realtime token.
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! let rtc = env.realtime("rtc")?;
//! let ice = rtc.generate_ice_servers(Some(3600)).await?;
//! let meeting = rtc.create_meeting("Standup").await?;
//! let id = meeting["id"].as_str().unwrap_or_default().to_owned();
//! let joined = rtc.add_participant(&id, "Ada", "user-1", None).await?;
//! // A changes token for a browser subscriber of realtime database changes (opngw ADR-0170),
//! // the access token of a `RealtimeClient` with its public key.
//! let changes = rtc.create_changes_token(&serde_json::json!({ "sub": "user-1" }), None).await?;
//! # let _ = (ice, joined, changes);
//! # Ok(())
//! # }
//! ```

use std::fmt;
use std::sync::Arc;

use http::Method;
use serde_json::{Value as Json, json};

use crate::env::{BindingConfig, Env};
use crate::error::Result;
use crate::rpc::{Call, decode_json, send_ok};
use crate::util;

/// A realtime binding. Cheap to clone; safe for concurrent use.
#[derive(Clone)]
pub struct RealtimeBinding {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for RealtimeBinding {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "RealtimeBinding({:?})", self.name)
    }
}

/// A changes token for a subscriber of realtime database changes (opngw ADR-0170 §1).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChangesToken {
    /// HS256 JWT (`aud: realtime-changes`) the subscriber passes as its access token.
    pub token: String,
    /// RFC 3339 time it expires.
    pub expires_at: String,
    /// The environment's realtime public key (`rtpk_…`), the `api_key` of a
    /// [`RealtimeClient`](crate::realtime_changes::RealtimeClient).
    pub public_key: String,
}

fn seg(value: &str) -> String {
    util::percent_encode(value, &[])
}

impl RealtimeBinding {
    pub(crate) fn new(env: Env, name: &str, config: BindingConfig) -> Self {
        Self {
            env,
            name: name.into(),
            config: Arc::new(config),
        }
    }

    /// The binding's name.
    pub fn name(&self) -> &str {
        &self.name
    }

    /// One call below the binding; the answer's JSON.
    pub async fn call(&self, method: Method, path: &str, body: Option<&Json>) -> Result<Json> {
        let b = Some(&*self.name);
        let url = format!(
            "{}/v1/realtime/{}/{path}",
            self.env.base_url(b, Some(&self.config))?,
            seg(&self.name)
        );
        let mut call = Call::new(method, url, b);
        if let Some(body) = body {
            call = call.json(body);
        }
        let response = send_ok(self.env.transport(), call).await?;
        decode_json(response, b).await
    }

    /// Short-lived TURN credentials `{"iceServers": [...]}`; `ttl` 1–172800 seconds.
    pub async fn generate_ice_servers(&self, ttl: Option<u32>) -> Result<Json> {
        let body = ttl.map_or_else(|| json!({}), |ttl| json!({ "ttl": ttl }));
        self.call(Method::POST, "turn/ice-servers", Some(&body))
            .await
    }

    /// Cloudflare's `sessions/new`.
    pub async fn new_session(&self, body: Option<&Json>) -> Result<Json> {
        self.call(
            Method::POST,
            "sfu/sessions/new",
            Some(body.unwrap_or(&json!({}))),
        )
        .await
    }

    /// Cloudflare's `tracks/new`.
    pub async fn new_tracks(&self, session_id: &str, body: &Json) -> Result<Json> {
        let path = format!("sfu/sessions/{}/tracks/new", seg(session_id));
        self.call(Method::POST, &path, Some(body)).await
    }

    /// Cloudflare's `renegotiate` with the client's answer (or offer).
    pub async fn renegotiate(&self, session_id: &str, kind: &str, sdp: &str) -> Result<Json> {
        let path = format!("sfu/sessions/{}/renegotiate", seg(session_id));
        let body = json!({ "sessionDescription": { "type": kind, "sdp": sdp } });
        self.call(Method::PUT, &path, Some(&body)).await
    }

    /// Cloudflare's `tracks/close`.
    pub async fn close_tracks(&self, session_id: &str, body: &Json) -> Result<Json> {
        let path = format!("sfu/sessions/{}/tracks/close", seg(session_id));
        self.call(Method::PUT, &path, Some(body)).await
    }

    /// Cloudflare's `datachannels/new`: publish (`location: "local"`) or subscribe
    /// (`location: "remote"`, `sessionId`); clients open each with `negotiated` and the `id`.
    pub async fn new_data_channels(&self, session_id: &str, body: &Json) -> Result<Json> {
        let path = format!("sfu/sessions/{}/datachannels/new", seg(session_id));
        self.call(Method::POST, &path, Some(body)).await
    }

    /// The preferred simulcast layer of pulled tracks.
    pub async fn update_tracks(&self, session_id: &str, body: &Json) -> Result<Json> {
        let path = format!("sfu/sessions/{}/tracks/update", seg(session_id));
        self.call(Method::PUT, &path, Some(body)).await
    }

    /// Cloudflare's `GET sessions/{id}`.
    pub async fn get_session(&self, session_id: &str) -> Result<Json> {
        let path = format!("sfu/sessions/{}", seg(session_id));
        self.call(Method::GET, &path, None).await
    }

    /// A new meeting.
    pub async fn create_meeting(&self, title: &str) -> Result<Json> {
        self.call(Method::POST, "meetings", Some(&json!({ "title": title })))
            .await
    }

    /// A meeting by id.
    pub async fn get_meeting(&self, meeting_id: &str) -> Result<Json> {
        let path = format!("meetings/{}", seg(meeting_id));
        self.call(Method::GET, &path, None).await
    }

    /// Adds a participant (preset `group_call_participant` without one); the answer's `token`
    /// joins the meeting from a client kit.
    pub async fn add_participant(
        &self,
        meeting_id: &str,
        name: &str,
        custom_participant_id: &str,
        preset_name: Option<&str>,
    ) -> Result<Json> {
        let path = format!("meetings/{}/participants", seg(meeting_id));
        let body = json!({
            "name": name,
            "custom_participant_id": custom_participant_id,
            "preset_name": preset_name.unwrap_or("group_call_participant"),
        });
        self.call(Method::POST, &path, Some(&body)).await
    }

    /// A new token for a participant; older ones stop working.
    pub async fn refresh_participant_token(
        &self,
        meeting_id: &str,
        participant_id: &str,
    ) -> Result<Json> {
        let path = format!(
            "meetings/{}/participants/{}/token",
            seg(meeting_id),
            seg(participant_id)
        );
        self.call(Method::POST, &path, None).await
    }

    /// A changes token (opngw ADR-0170 §1) for `claims` (what the subscriber's row-level security
    /// checks run with: `sub`, `role`, `scopes`, …), valid `ttl` seconds (10–3600; the server's
    /// default 600 when `None`), and the public key a
    /// [`RealtimeClient`](crate::realtime_changes::RealtimeClient) connects with. Every holder's
    /// token stops working with `POST …/realtime/changes/tokens/revoke`.
    pub async fn create_changes_token(
        &self,
        claims: &Json,
        ttl: Option<u32>,
    ) -> Result<ChangesToken> {
        let mut body = json!({ "claims": claims });
        if let Some(ttl) = ttl {
            body["ttl"] = json!(ttl);
        }
        let answer = self
            .call(Method::POST, "changes/tokens", Some(&body))
            .await?;
        let text = |key: &str| answer[key].as_str().unwrap_or_default().to_owned();
        Ok(ChangesToken {
            token: text("token"),
            expires_at: text("expires_at"),
            public_key: text("public_key"),
        })
    }
}
