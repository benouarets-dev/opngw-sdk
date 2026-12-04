//! The signed identity header `X-Opngw-Identity` (opngw ADR-0011), verified (feature
//! `identity`).
//!
//! On routes that are not public the gateway replaces the caller's credential with a compact JWS
//! (`alg: EdDSA`, `typ: opngw-identity+jwt`) that names the caller, is meant for one target pool
//! (`aud`) and is valid for 60 seconds. Every gateway publishes its public keys at
//! `/.well-known/opngw/jwks.json`.
//!
//! ```no_run
//! # async fn handler(header: &str) -> Result<(), opngw::identity::IdentityError> {
//! use opngw::identity::{RemoteIdentityKeys, VerifyIdentityOptions, verify_identity};
//!
//! let keys = RemoteIdentityKeys::new("http://gateway.internal/.well-known/opngw/jwks.json");
//! let caller = verify_identity(header, &keys, &VerifyIdentityOptions::new("pool-7f3a")).await?;
//! if !caller.scopes.iter().any(|s| s == "orders:read") { /* 403 */ }
//! # Ok(()) }
//! ```

use std::future::Future;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use ed25519_dalek::{Signature, Verifier, VerifyingKey};
use http::Method;
use serde::Deserialize;
use serde_json::{Map, Value};
use tokio::sync::Mutex;

use crate::rpc::{Call, Transport, decode_json, send_ok};
use crate::util::base64_decode;

/// The header's name.
pub const IDENTITY_HEADER: &str = "x-opngw-identity";
/// Default clock skew tolerated for `exp`, `nbf` and `iat`.
pub const IDENTITY_LEEWAY: Duration = Duration::from_secs(5);
const ISSUER: &str = "opngw";
const TOKEN_TYPE: &str = "opngw-identity+jwt";

/// The caller as the gateway authenticated it.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Identity {
    /// `key:<id>` for API keys, the subject in the directory otherwise.
    pub subject: String,
    /// `api_key`, `oauth` or `zero_trust`.
    pub auth_method: String,
    /// The route's tenant.
    pub tenant: Option<String>,
    /// The directory's issuer; `subject` is unique per issuer only.
    pub issuer: Option<String>,
    /// The organization of the directory the token is for.
    pub organization: Option<String>,
    /// The API key's id.
    pub key_id: Option<String>,
    /// The OAuth client's id.
    pub client_id: Option<String>,
    /// Granted scopes; on Zero Trust routes the person's groups.
    pub scopes: Vec<String>,
    /// Permissions; on Zero Trust routes the person's roles.
    pub permissions: Vec<String>,
    /// `jti`, for replay detection.
    pub token_id: Option<String>,
    /// The request id (the same as `X-Request-Id`).
    pub request_id: Option<String>,
}

/// Why a header was rejected; every reason but `Keys` is a 401 for the caller.
#[derive(Debug)]
pub enum IdentityError {
    /// No header.
    Missing,
    /// Not a compact JWS of the identity type with EdDSA, or a required claim is missing.
    Malformed,
    /// No key of the set has the token's `kid`, also after fetching it again.
    UnknownKey,
    /// The signature, the issuer or the audience does not match.
    Invalid,
    /// Expired, issued in the future or not valid yet (beyond the leeway).
    Expired,
    /// The key set could not be loaded.
    Keys(crate::Error),
}

impl IdentityError {
    /// `missing`, `malformed`, `unknown_key`, `invalid`, `expired` or `keys`.
    #[must_use]
    pub fn reason(&self) -> &'static str {
        match self {
            Self::Missing => "missing",
            Self::Malformed => "malformed",
            Self::UnknownKey => "unknown_key",
            Self::Invalid => "invalid",
            Self::Expired => "expired",
            Self::Keys(_) => "keys",
        }
    }
}

impl std::fmt::Display for IdentityError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Keys(e) => write!(f, "identity header: the key set: {e}"),
            other => write!(f, "identity header: {}", other.reason()),
        }
    }
}

impl std::error::Error for IdentityError {}

/// A public key of the gateways' key set (Ed25519: `kty` OKP, `crv` Ed25519).
#[derive(Debug, Clone, Deserialize, PartialEq, Eq)]
pub struct Jwk {
    /// Key type (`OKP`).
    pub kty: String,
    /// Curve (`Ed25519`).
    #[serde(default)]
    pub crv: Option<String>,
    /// The public key, base64url.
    #[serde(default)]
    pub x: Option<String>,
    /// Key id.
    #[serde(default)]
    pub kid: Option<String>,
}

/// A key set (`{"keys": [...]}`).
#[derive(Debug, Clone, Deserialize, Default)]
pub struct JwkSet {
    /// The keys.
    #[serde(default)]
    pub keys: Vec<Jwk>,
}

/// The gateways' keys; `refresh` asks for a fresh set (a token named an unknown key).
pub trait IdentityKeys: Send + Sync {
    /// The keys; `refresh` asks for a fresh set.
    fn keys(&self, refresh: bool) -> impl Future<Output = crate::Result<Vec<Jwk>>> + Send;
}

impl IdentityKeys for JwkSet {
    async fn keys(&self, _refresh: bool) -> crate::Result<Vec<Jwk>> {
        Ok(self.keys.clone())
    }
}

impl IdentityKeys for Vec<Jwk> {
    async fn keys(&self, _refresh: bool) -> crate::Result<Vec<Jwk>> {
        Ok(self.clone())
    }
}

/// Options of [`verify_identity`].
#[derive(Debug, Clone)]
pub struct VerifyIdentityOptions {
    /// The target pool's id (`${OPNGW_IDENTITY_AUDIENCE}` in opngw.yaml).
    pub audience: String,
    /// The time to check against; default now.
    pub now: Option<SystemTime>,
    /// Clock skew tolerated for `exp`, `nbf` and `iat`.
    pub leeway: Duration,
}

impl VerifyIdentityOptions {
    /// Options for that audience, now, with the default leeway.
    #[must_use]
    pub fn new(audience: impl Into<String>) -> Self {
        Self {
            audience: audience.into(),
            now: None,
            leeway: IDENTITY_LEEWAY,
        }
    }
}

fn segment(part: &str) -> Result<Vec<u8>, IdentityError> {
    if part.len() % 4 == 1
        || !part
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Err(IdentityError::Malformed);
    }
    let standard: String = part
        .chars()
        .map(|c| match c {
            '-' => '+',
            '_' => '/',
            c => c,
        })
        .collect();
    base64_decode(&standard).ok_or(IdentityError::Malformed)
}

fn object(part: &str) -> Result<Map<String, Value>, IdentityError> {
    match serde_json::from_slice(&segment(part)?) {
        Ok(Value::Object(map)) => Ok(map),
        _ => Err(IdentityError::Malformed),
    }
}

fn find(keys: &[Jwk], kid: &str) -> Option<VerifyingKey> {
    keys.iter()
        .filter(|k| {
            k.kid.as_deref() == Some(kid) && k.kty == "OKP" && k.crv.as_deref() == Some("Ed25519")
        })
        .find_map(|k| {
            let raw = segment(k.x.as_deref()?).ok()?;
            VerifyingKey::from_bytes(&raw.try_into().ok()?).ok()
        })
}

fn text(c: &Map<String, Value>, name: &str) -> Option<String> {
    c.get(name).and_then(Value::as_str).map(str::to_owned)
}

fn strings(c: &Map<String, Value>, name: &str) -> Vec<String> {
    c.get(name)
        .and_then(Value::as_array)
        .map(|a| {
            a.iter()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect()
        })
        .unwrap_or_default()
}

fn seconds(c: &Map<String, Value>, name: &str) -> Option<i64> {
    let v = c.get(name)?;
    v.as_i64().or_else(|| v.as_f64().map(|f| f as i64))
}

/// Verifies an `X-Opngw-Identity` value: EdDSA and the token type, the signature with the key
/// named by `kid` (a key source such as [`RemoteIdentityKeys`] fetches its set once more for an
/// unknown `kid`), issuer `opngw`, the audience, and `exp`, `nbf` and `iat` with a small leeway.
///
/// # Errors
///
/// Why the header is not acceptable, or [`IdentityError::Keys`] when the keys cannot be loaded.
pub async fn verify_identity(
    token: &str,
    keys: &impl IdentityKeys,
    options: &VerifyIdentityOptions,
) -> Result<Identity, IdentityError> {
    let token = token.trim();
    if token.is_empty() {
        return Err(IdentityError::Missing);
    }
    let parts: Vec<&str> = token.split('.').collect();
    let [head, body, sig] = parts[..] else {
        return Err(IdentityError::Malformed);
    };
    let header = object(head)?;
    let kid = header.get("kid").and_then(Value::as_str);
    let (Some(kid), Some("EdDSA"), Some(TOKEN_TYPE)) = (
        kid,
        header.get("alg").and_then(Value::as_str),
        header.get("typ").and_then(Value::as_str),
    ) else {
        return Err(IdentityError::Malformed);
    };
    let claims = object(body)?;
    let signature = Signature::from_slice(&segment(sig)?).map_err(|_| IdentityError::Invalid)?;
    let mut key = find(&keys.keys(false).await.map_err(IdentityError::Keys)?, kid);
    if key.is_none() {
        key = find(&keys.keys(true).await.map_err(IdentityError::Keys)?, kid);
    }
    let key = key.ok_or(IdentityError::UnknownKey)?;
    key.verify(format!("{head}.{body}").as_bytes(), &signature)
        .map_err(|_| IdentityError::Invalid)?;
    if claims.get("iss").and_then(Value::as_str) != Some(ISSUER)
        || claims.get("aud").and_then(Value::as_str) != Some(options.audience.as_str())
    {
        return Err(IdentityError::Invalid);
    }
    let (Some(iat), Some(exp), Some(subject), Some(auth_method)) = (
        seconds(&claims, "iat"),
        seconds(&claims, "exp"),
        text(&claims, "sub"),
        text(&claims, "auth_method"),
    ) else {
        return Err(IdentityError::Malformed);
    };
    let now = crate::util::unix_secs(options.now.unwrap_or_else(SystemTime::now));
    let leeway = i64::try_from(options.leeway.as_secs()).unwrap_or(i64::MAX);
    let early = seconds(&claims, "nbf").is_some_and(|nbf| nbf > now.saturating_add(leeway));
    if now > exp.saturating_add(leeway) || iat > now.saturating_add(leeway) || early {
        return Err(IdentityError::Expired);
    }
    Ok(Identity {
        subject,
        auth_method,
        tenant: text(&claims, "tenant"),
        issuer: text(&claims, "issuer"),
        organization: text(&claims, "organization"),
        key_id: text(&claims, "key_id"),
        client_id: text(&claims, "client_id"),
        scopes: strings(&claims, "scopes"),
        permissions: strings(&claims, "permissions"),
        token_id: text(&claims, "jti"),
        request_id: text(&claims, "request_id"),
    })
}

struct Cached {
    keys: Vec<Jwk>,
    at: Option<Instant>,
}

/// The key set behind a URL (any gateway's `…/.well-known/opngw/jwks.json`; `https://` needs the
/// crate feature `rustls`), kept for `ttl` and fetched again for an unknown `kid` at most every
/// `refresh_gap`, so made-up ids cannot flood the gateway. Concurrent callers share one fetch.
#[derive(Clone)]
pub struct RemoteIdentityKeys {
    url: String,
    /// How long a fetched set is used; default 5 minutes.
    pub ttl: Duration,
    /// The least time between two fetches for an unknown `kid`; default 30 seconds.
    pub refresh_gap: Duration,
    transport: Transport,
    cached: Arc<Mutex<Cached>>,
}

impl RemoteIdentityKeys {
    /// The key set behind `url`.
    #[must_use]
    pub fn new(url: impl Into<String>) -> Self {
        Self {
            url: url.into(),
            ttl: Duration::from_secs(300),
            refresh_gap: Duration::from_secs(30),
            transport: Transport::new(Some(Duration::from_secs(10))),
            cached: Arc::new(Mutex::new(Cached {
                keys: Vec::new(),
                at: None,
            })),
        }
    }
}

impl IdentityKeys for RemoteIdentityKeys {
    async fn keys(&self, refresh: bool) -> crate::Result<Vec<Jwk>> {
        // Held across the fetch: concurrent callers wait for it and then use its result.
        let mut cached = self.cached.lock().await;
        let limit = if refresh { self.refresh_gap } else { self.ttl };
        if cached.at.is_some_and(|at| at.elapsed() < limit) {
            return Ok(cached.keys.clone());
        }
        let call =
            Call::new(Method::GET, self.url.clone(), None).header("accept", "application/json")?;
        let response = send_ok(&self.transport, call).await?;
        let set: JwkSet = decode_json(response, None).await?;
        cached.keys = set.keys;
        cached.at = Some(Instant::now());
        Ok(cached.keys.clone())
    }
}
