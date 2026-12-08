//! Caller tokens between the components of an application (opngw ADR-0162, addendum
//! 2026-12-08).
//!
//! A component signs a short-lived token for one target with the key of its identity
//! (`OPNGW_IDENTITY_DIR`, default `/etc/opngw-identity`), and the target verifies it against the
//! installation root and its `OPNGW_CALLERS`:
//!
//! ```no_run
//! # fn demo() -> opngw::Result<()> {
//! // In the caller: a token for the sibling component "pay".
//! let token = opngw::caller_identity::caller_token("pay")?;
//! let header = opngw::caller_identity::caller_authorization(&token); // Authorization value
//!
//! // In "pay": the caller, or ErrorKind::Rejected with the code unauthorized.
//! let token = opngw::caller_identity::parse_caller_authorization(&header).unwrap_or_default();
//! let caller = opngw::caller_identity::verify_caller(token)?;
//! println!("called by {} of {}", caller.component, caller.application);
//! # Ok(()) }
//! ```

use std::collections::HashMap;
use std::fmt;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock, PoisonError};
use std::time::SystemTime;

use ring::rand::{SecureRandom, SystemRandom};
use ring::signature::{self, EcdsaKeyPair, KeyPair as _, UnparsedPublicKey};
use serde_json::{Map, Value};

use crate::error::{Error, ErrorKind, Result};
use crate::util::{base64_decode, base64_encode, days_from_civil, unix_secs};

/// The `Authorization` scheme of a caller token on HTTP: `Authorization: Opngw-Identity <token>`.
pub const CALLER_AUTHORIZATION_SCHEME: &str = "Opngw-Identity";
/// The gRPC metadata key of a caller token.
pub const CALLER_METADATA_KEY: &str = "opngw-identity";

const IDENTITY_DIR_VARIABLE: &str = "OPNGW_IDENTITY_DIR";
const DEFAULT_IDENTITY_DIR: &str = "/etc/opngw-identity";
pub(crate) const CALLERS_VARIABLE: &str = "OPNGW_CALLERS";
const COMPONENT_ID_PREFIX: &str = "spiffe://opngw/component/";
const WORKLOAD_CA_NAME: &str = "opngw workload CA";
const GATEWAY_ID_PREFIX: &str = "spiffe://opngw/gateway/";
const EDGE_ID_PREFIX: &str = "spiffe://opngw/edge/";
#[cfg(feature = "mtls")]
const TENANT_MTLS_PREFIX: &str = "opngw tenant mtls";
const LIFETIME: i64 = 300;
const SKEW: i64 = 60;
const REPLAY_CAPACITY: usize = 100_000;

/// A component that called with a verified token, named by its SPIFFE ID.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Caller {
    /// `spiffe://opngw/component/<application>/<environment>/<component>`.
    pub id: String,
    /// The application's id.
    pub application: String,
    /// The environment's name.
    pub environment: String,
    /// The component's name.
    pub component: String,
}

impl Caller {
    /// Whether the caller is one of the tenant's gateways (a certificate of the tenant mTLS CA
    /// with the URI `spiffe://opngw/gateway/<node>` or `spiffe://opngw/edge/<node>`), as
    /// `opngw::mtls::peer_caller` returns it; `application`, `environment` and `component` are
    /// empty then.
    pub fn is_gateway(&self) -> bool {
        self.id.starts_with(GATEWAY_ID_PREFIX) || self.id.starts_with(EDGE_ID_PREFIX)
    }
}

type Clock = Arc<dyn Fn() -> SystemTime + Send + Sync>;
type Lookup = Arc<dyn Fn(&str) -> Option<String> + Send + Sync>;

/// Signs and verifies caller tokens with the component's identity. It re-reads the identity's
/// files when they change, and remembers the tokens it accepted until they expire, so a token is
/// accepted once. Safe to share between threads.
pub struct CallerIdentity {
    dir: PathBuf,
    now: Clock,
    pub(crate) env: Lookup,
    state: Mutex<State>,
}

impl fmt::Debug for CallerIdentity {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("CallerIdentity")
            .field("dir", &self.dir)
            .finish_non_exhaustive()
    }
}

/// Builds a [`CallerIdentity`]; every setting defaults to the environment.
#[derive(Default)]
pub struct CallerIdentityBuilder {
    dir: Option<PathBuf>,
    now: Option<Clock>,
    env: Option<Lookup>,
}

impl fmt::Debug for CallerIdentityBuilder {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("CallerIdentityBuilder")
            .field("dir", &self.dir)
            .finish_non_exhaustive()
    }
}

impl CallerIdentityBuilder {
    /// The directory of `tls.crt`, `tls.key` and `ca.pem`; default `OPNGW_IDENTITY_DIR`, else
    /// `/etc/opngw-identity`.
    pub fn dir(mut self, dir: impl Into<PathBuf>) -> Self {
        self.dir = Some(dir.into());
        self
    }

    /// The clock; default [`SystemTime::now`].
    pub fn now(mut self, now: impl Fn() -> SystemTime + Send + Sync + 'static) -> Self {
        self.now = Some(Arc::new(now));
        self
    }

    /// Reads `OPNGW_CALLERS`, `OPNGW_APPLICATION`, `OPNGW_ENVIRONMENT` (and
    /// `OPNGW_IDENTITY_DIR`); default the process environment.
    pub fn env(mut self, lookup: impl Fn(&str) -> Option<String> + Send + Sync + 'static) -> Self {
        self.env = Some(Arc::new(lookup));
        self
    }

    /// The caller identity.
    pub fn build(self) -> CallerIdentity {
        let env: Lookup = self
            .env
            .unwrap_or_else(|| Arc::new(|name: &str| std::env::var(name).ok()));
        let dir = self.dir.unwrap_or_else(|| {
            env(IDENTITY_DIR_VARIABLE)
                .filter(|d| !d.is_empty())
                .map_or_else(|| PathBuf::from(DEFAULT_IDENTITY_DIR), PathBuf::from)
        });
        CallerIdentity {
            dir,
            now: self.now.unwrap_or_else(|| Arc::new(SystemTime::now)),
            env,
            state: Mutex::new(State::default()),
        }
    }
}

type Stamp = Option<(SystemTime, u64)>;

#[derive(Default)]
struct State {
    stamps: [Stamp; 3],
    loaded: Option<Arc<Loaded>>,
    seen: HashMap<String, i64>,
}

pub(crate) struct Loaded {
    leaf: Cert,
    pub(crate) chain: Vec<Vec<u8>>,
    /// tls.key as PKCS#8, for the TLS stack; only when it parsed and belongs to tls.crt.
    #[cfg(feature = "mtls")]
    pub(crate) key_der: Option<Vec<u8>>,
    key: std::result::Result<EcdsaKeyPair, String>,
    roots: Vec<Cert>,
    caller: Caller,
}

fn refused(reason: &str) -> Error {
    Error::new(
        ErrorKind::Rejected,
        "unauthorized",
        format!("caller token: {reason}"),
    )
}

pub(crate) fn unavailable(message: impl fmt::Display) -> Error {
    Error::configuration(None, "identity_unavailable", format!("identity: {message}"))
}

fn callers_error(message: impl fmt::Display) -> Error {
    Error::configuration(None, "invalid", format!("{CALLERS_VARIABLE}: {message}"))
}

pub(crate) fn default_identity() -> &'static CallerIdentity {
    static DEFAULT: OnceLock<CallerIdentity> = OnceLock::new();
    DEFAULT.get_or_init(CallerIdentity::from_env)
}

/// Signs a token for `audience`, a sibling component's name or a full SPIFFE ID, with the
/// identity in `OPNGW_IDENTITY_DIR`. Send it with [`caller_authorization`] or under
/// [`CALLER_METADATA_KEY`].
pub fn caller_token(audience: &str) -> Result<String> {
    default_identity().token(audience)
}

/// Verifies a caller token for this component and returns the caller; a refused token is
/// [`ErrorKind::Rejected`] with the code `unauthorized`.
pub fn verify_caller(token: &str) -> Result<Caller> {
    default_identity().verify(token)
}

/// The `Authorization` header value for a caller token.
pub fn caller_authorization(token: &str) -> String {
    format!("{CALLER_AUTHORIZATION_SCHEME} {token}")
}

/// The token of an `Opngw-Identity <token>` `Authorization` header value (the scheme in any
/// case); `None` for any other value.
pub fn parse_caller_authorization(value: &str) -> Option<&str> {
    let (scheme, rest) = value.trim().split_once(' ')?;
    if !scheme.eq_ignore_ascii_case(CALLER_AUTHORIZATION_SCHEME) {
        return None;
    }
    let token = rest.trim_start_matches([' ', '\t']);
    (!token.is_empty() && !token.contains([' ', '\t'])).then_some(token)
}

/// Parses `OPNGW_CALLERS`: `{"version": 1, "callers": ["spiffe://…/", …]}`. A pattern ending in
/// `/` matches every ID it prefixes, any other pattern one ID. Empty text is `None` (no
/// callers); malformed JSON and a version newer than 1 are [`ErrorKind::Configuration`] with the
/// code `invalid`.
pub fn parse_callers(text: &str) -> Result<Option<Vec<String>>> {
    if text.trim().is_empty() {
        return Ok(None);
    }
    let Ok(Value::Object(doc)) = serde_json::from_str::<Value>(text) else {
        return Err(callers_error("not a valid JSON object"));
    };
    match doc.get("version") {
        None | Some(Value::Null) => {}
        Some(Value::Number(n)) => match n.as_i64() {
            Some(v) if v > 1 => {
                return Err(callers_error(format!(
                    "version {v} is newer than this SDK understands (1)"
                )));
            }
            Some(_) => {}
            None if n.as_u64().is_some() => {
                return Err(callers_error(format!(
                    "version {n} is newer than this SDK understands (1)"
                )));
            }
            None => return Err(callers_error("version must be an integer")),
        },
        Some(_) => return Err(callers_error("version must be an integer")),
    }
    match doc.get("callers") {
        None | Some(Value::Null) => Ok(Some(Vec::new())),
        Some(Value::Array(items)) => items
            .iter()
            .map(|v| v.as_str().map(str::to_owned))
            .collect::<Option<Vec<_>>>()
            .map(Some)
            .ok_or_else(|| callers_error("callers must be an array of strings")),
        Some(_) => Err(callers_error("callers must be an array of strings")),
    }
}

pub(crate) fn caller_allowed(patterns: &[String], id: &str) -> bool {
    patterns
        .iter()
        .any(|p| p == id || (p.ends_with('/') && id.starts_with(p.as_str())))
}

fn parse_component_id(id: &str) -> Option<Caller> {
    let rest = id.strip_prefix(COMPONENT_ID_PREFIX)?;
    let parts: Vec<&str> = rest.split('/').collect();
    if parts.len() != 3 || parts.iter().any(|p| p.is_empty()) {
        return None;
    }
    Some(Caller {
        id: id.to_owned(),
        application: parts[0].to_owned(),
        environment: parts[1].to_owned(),
        component: parts[2].to_owned(),
    })
}

fn b64url_encode(data: &[u8]) -> String {
    base64_encode(data)
        .trim_end_matches('=')
        .replace('+', "-")
        .replace('/', "_")
}

fn b64url_decode(text: &str) -> Option<Vec<u8>> {
    if text.contains(['+', '/', '=']) {
        return None;
    }
    base64_decode(&text.replace('-', "+").replace('_', "/"))
}

fn segment(text: &str) -> Option<Map<String, Value>> {
    match serde_json::from_slice(&b64url_decode(text)?).ok()? {
        Value::Object(m) => Some(m),
        _ => None,
    }
}

fn claim_str<'a>(claims: &'a Map<String, Value>, name: &str) -> &'a str {
    claims.get(name).and_then(Value::as_str).unwrap_or_default()
}

impl CallerIdentity {
    /// A caller identity from the environment (`OPNGW_IDENTITY_DIR`, `OPNGW_CALLERS`, …).
    pub fn from_env() -> Self {
        Self::builder().build()
    }

    /// A builder for a caller identity with its own directory, clock or environment.
    pub fn builder() -> CallerIdentityBuilder {
        CallerIdentityBuilder::default()
    }

    /// This component's own SPIFFE ID, from `tls.crt`.
    pub fn id(&self) -> Result<String> {
        Ok(self.load()?.caller.id.clone())
    }

    /// Signs a token for `audience`, a sibling component's name (in `OPNGW_APPLICATION` and
    /// `OPNGW_ENVIRONMENT`, else this component's own) or a full SPIFFE ID. It is valid for 300
    /// seconds.
    pub fn token(&self, audience: &str) -> Result<String> {
        let id = self.load()?;
        let key = id.key.as_ref().map_err(unavailable)?;
        let now = unix_secs((self.now)());
        if now > id.leaf.not_after {
            return Err(unavailable(format!(
                "the certificate in {} expired",
                self.dir.join("tls.crt").display()
            )));
        }
        let target = self.audience(audience, &id.caller)?;
        let rng = SystemRandom::new();
        let mut jti = [0u8; 16];
        rng.fill(&mut jti)
            .map_err(|_| unavailable("no random bytes"))?;
        let claims = serde_json::json!({
            "iss": id.caller.id, "sub": id.caller.id, "aud": target,
            "iat": now, "exp": now + LIFETIME, "jti": b64url_encode(&jti),
        });
        sign(key, &id.chain, &claims, &rng)
    }

    fn audience(&self, audience: &str, own: &Caller) -> Result<String> {
        if audience.starts_with("spiffe://") {
            if parse_component_id(audience).is_none() {
                return Err(Error::configuration(
                    None,
                    "invalid",
                    format!("caller token: audience {audience} is not a component's SPIFFE ID"),
                ));
            }
            return Ok(audience.to_owned());
        }
        if audience.is_empty() || audience.contains('/') {
            return Err(Error::configuration(
                None,
                "invalid",
                "caller token: audience must be a component name or a SPIFFE ID",
            ));
        }
        let app = (self.env)("OPNGW_APPLICATION")
            .filter(|v| !v.is_empty())
            .unwrap_or_else(|| own.application.clone());
        let env = (self.env)("OPNGW_ENVIRONMENT")
            .filter(|v| !v.is_empty())
            .unwrap_or_else(|| own.environment.clone());
        Ok(format!("{COMPONENT_ID_PREFIX}{app}/{env}/{audience}"))
    }

    /// Verifies a caller token for this component: the chain to the installation root through
    /// the workload CA, the signature, `sub` = `iss` = the certificate's SPIFFE ID, `aud` = this
    /// component's ID, the lifetime (±60 s), a `jti` not seen before and `OPNGW_CALLERS`. A
    /// refused token is [`ErrorKind::Rejected`] with the code `unauthorized`.
    pub fn verify(&self, token: &str) -> Result<Caller> {
        let parts: Vec<&str> = token.split('.').collect();
        if parts.len() != 3 {
            return Err(refused("not a compact JWS"));
        }
        let header = segment(parts[0]).ok_or_else(|| refused("malformed header"))?;
        if header.get("alg").and_then(Value::as_str) != Some("ES256") {
            return Err(refused("alg must be ES256"));
        }
        let x5c: Vec<&str> = match header.get("x5c") {
            Some(Value::Array(items)) => items.iter().filter_map(Value::as_str).collect(),
            _ => Vec::new(),
        };
        if x5c.len() != 2 || header.get("x5c").and_then(Value::as_array).map(Vec::len) != Some(2) {
            return Err(refused("x5c must hold the certificate and the workload CA"));
        }
        let mut certs = Vec::with_capacity(2);
        for b in x5c {
            let der = base64_decode(b).ok_or_else(|| refused("x5c is not base64"))?;
            certs.push(Cert::parse(&der).ok_or_else(|| refused("x5c holds no valid certificate"))?);
        }
        let (leaf, inter) = (&certs[0], &certs[1]);

        let id = self.load()?;
        let now = unix_secs((self.now)());

        if inter.cn.as_deref() != Some(WORKLOAD_CA_NAME) || !inter.is_ca {
            return Err(refused("the intermediate is not the workload CA"));
        }
        if !id
            .roots
            .iter()
            .any(|root| inter.issuer == root.subject && inter.signed_by(root))
        {
            return Err(refused("the chain does not lead to the installation root"));
        }
        if leaf.issuer != inter.subject || !leaf.signed_by(inter) {
            return Err(refused("the certificate is not signed by the workload CA"));
        }
        if certs
            .iter()
            .any(|c| now + SKEW < c.not_before || now - SKEW > c.not_after)
        {
            return Err(refused("a certificate is not valid now"));
        }
        if leaf.key_alg != OID_EC_PUBLIC_KEY || leaf.key_curve != OID_P256 {
            return Err(refused("the certificate's key is not P-256"));
        }
        let sig = b64url_decode(parts[2])
            .filter(|s| s.len() == 64)
            .ok_or_else(|| refused("malformed signature"))?;
        let input = &token[..parts[0].len() + 1 + parts[1].len()];
        UnparsedPublicKey::new(&signature::ECDSA_P256_SHA256_FIXED, &leaf.key_point)
            .verify(input.as_bytes(), &sig)
            .map_err(|_| refused("invalid signature"))?;
        let caller = leaf
            .component_id()
            .ok_or_else(|| refused("the certificate names no component"))?;
        let claims = segment(parts[1]).ok_or_else(|| refused("malformed claims"))?;
        if claim_str(&claims, "sub") != caller.id || claim_str(&claims, "iss") != caller.id {
            return Err(refused("sub and iss must be the certificate's SPIFFE ID"));
        }
        if claim_str(&claims, "aud") != id.caller.id {
            return Err(refused("the token is for another component"));
        }
        let (Some(iat), Some(exp)) = (
            claims.get("iat").and_then(Value::as_i64),
            claims.get("exp").and_then(Value::as_i64),
        ) else {
            return Err(refused("iat and exp must be integers"));
        };
        if exp < iat || exp - iat > LIFETIME {
            return Err(refused("the token lives longer than 300 seconds"));
        }
        if iat > now + SKEW {
            return Err(refused("the token is issued in the future"));
        }
        if exp < now - SKEW {
            return Err(refused("the token expired"));
        }
        let jti = claim_str(&claims, "jti");
        if jti.is_empty() {
            return Err(refused("no jti"));
        }
        let text = (self.env)(CALLERS_VARIABLE).unwrap_or_default();
        let Some(patterns) = parse_callers(&text)? else {
            return Err(refused(&format!("{CALLERS_VARIABLE} is not set")));
        };
        if !caller_allowed(&patterns, &caller.id) {
            return Err(refused(&format!("{} is not among the callers", caller.id)));
        }
        let mut state = self.state.lock().unwrap_or_else(PoisonError::into_inner);
        if state.seen.get(jti).is_some_and(|forget| *forget >= now) {
            return Err(refused("the token was used before"));
        }
        if state.seen.len() >= REPLAY_CAPACITY {
            state.seen.retain(|_, forget| *forget >= now);
            if state.seen.len() >= REPLAY_CAPACITY {
                return Err(refused("too many tokens to remember"));
            }
        }
        state.seen.insert(jti.to_owned(), exp + SKEW);
        Ok(caller)
    }

    /// The identity, re-read when one of its files changed.
    pub(crate) fn load(&self) -> Result<Arc<Loaded>> {
        let names = ["tls.crt", "tls.key", "ca.pem"];
        let stamps = names.map(|n| {
            std::fs::metadata(self.dir.join(n))
                .ok()
                .and_then(|m| Some((m.modified().ok()?, m.len())))
        });
        let mut state = self.state.lock().unwrap_or_else(PoisonError::into_inner);
        if state.stamps == stamps {
            if let Some(loaded) = &state.loaded {
                return Ok(loaded.clone());
            }
        }
        state.loaded = None;
        let loaded = Arc::new(read(&self.dir)?);
        state.loaded = Some(loaded.clone());
        state.stamps = stamps;
        Ok(loaded)
    }
}

#[cfg(feature = "mtls")]
fn mtls_refused(reason: &str) -> Error {
    Error::new(
        ErrorKind::Rejected,
        "unauthorized",
        format!("mtls: {reason}"),
    )
}

#[cfg(feature = "mtls")]
impl CallerIdentity {
    /// Checks a presented chain (leaf first, then its intermediate) against `ca.pem`: a component
    /// through the workload CA; with `client`, also a gateway through the tenant mTLS CA; with a
    /// server name, the leaf must carry it as a DNS name. The leaf's extended key usage must
    /// contain clientAuth (`client`) or serverAuth (a server).
    pub(crate) fn check_peer(
        &self,
        chain: &[&[u8]],
        client: bool,
        server_name: Option<&str>,
    ) -> Result<Caller> {
        if chain.len() < 2 {
            return Err(mtls_refused(
                "the peer must present its certificate and the intermediate",
            ));
        }
        let leaf = Cert::parse(chain[0])
            .ok_or_else(|| mtls_refused("the peer's certificate is not valid"))?;
        let inter = Cert::parse(chain[1])
            .ok_or_else(|| mtls_refused("the peer's intermediate is not valid"))?;
        let id = self.load()?;
        if !inter.is_ca {
            return Err(mtls_refused("the intermediate is no CA"));
        }
        if !id
            .roots
            .iter()
            .any(|root| inter.issuer == root.subject && inter.signed_by(root))
        {
            return Err(mtls_refused(
                "the chain does not lead to the installation root",
            ));
        }
        if leaf.issuer != inter.subject || !leaf.signed_by(&inter) {
            return Err(mtls_refused(
                "the certificate is not signed by the intermediate",
            ));
        }
        // Extended key usage: clientAuth for a client, serverAuth for a server (gateway leaves
        // carry clientAuth only, server-profile leaves of the internal ACME server serverAuth only).
        let (usage, missing) = if client {
            (
                OID_CLIENT_AUTH,
                "the client's certificate does not allow clientAuth",
            )
        } else {
            (
                OID_SERVER_AUTH,
                "the server's certificate does not allow serverAuth",
            )
        };
        if !leaf.ext_key_usage.iter().any(|u| u == usage) {
            return Err(mtls_refused(missing));
        }
        let now = unix_secs((self.now)());
        if [&leaf, &inter]
            .iter()
            .any(|c| now < c.not_before || now > c.not_after)
        {
            return Err(mtls_refused("a certificate is not valid now"));
        }
        let cn = inter.cn.as_deref().unwrap_or_default();
        if cn == WORKLOAD_CA_NAME {
            let caller = leaf
                .component_id()
                .ok_or_else(|| mtls_refused("the certificate names no component"))?;
            if let Some(name) = server_name {
                if !leaf.dns.iter().any(|d| d == name) {
                    return Err(mtls_refused(&format!(
                        "the server's certificate is not for {name}"
                    )));
                }
            }
            return Ok(caller);
        }
        if client && cn.to_ascii_lowercase().starts_with(TENANT_MTLS_PREFIX) {
            let gateway = match leaf.uris.as_slice() {
                [uri] => [GATEWAY_ID_PREFIX, EDGE_ID_PREFIX].iter().find_map(|p| {
                    uri.strip_prefix(p)
                        .filter(|node| !node.is_empty() && !node.contains('/'))
                        .map(|_| uri.clone())
                }),
                _ => None,
            };
            return gateway
                .map(|id| Caller {
                    id,
                    application: String::new(),
                    environment: String::new(),
                    component: String::new(),
                })
                .ok_or_else(|| mtls_refused("the tenant certificate names no gateway"));
        }
        Err(mtls_refused(
            "the intermediate is neither the workload CA nor the tenant mTLS CA",
        ))
    }

    /// Applies `OPNGW_CALLERS` to a component found by [`check_peer`](Self::check_peer).
    pub(crate) fn admit_peer(&self, caller: Caller) -> Result<Caller> {
        if caller.is_gateway() {
            return Ok(caller);
        }
        let text = (self.env)(CALLERS_VARIABLE).unwrap_or_default();
        let Some(patterns) = parse_callers(&text)? else {
            return Err(mtls_refused(&format!("{CALLERS_VARIABLE} is not set")));
        };
        if !caller_allowed(&patterns, &caller.id) {
            return Err(mtls_refused(&format!(
                "{} is not among the callers",
                caller.id
            )));
        }
        Ok(caller)
    }
}

fn read(dir: &Path) -> Result<Loaded> {
    let crt_path = dir.join("tls.crt");
    let crt = std::fs::read_to_string(&crt_path).map_err(|e| {
        unavailable(format!(
            "cannot read {} (OPNGW_IDENTITY_DIR): {e}",
            crt_path.display()
        ))
    })?;
    let mut chain = pem_blocks(&crt, "CERTIFICATE");
    if chain.len() < 2 {
        return Err(unavailable(format!(
            "{} must hold the certificate and the workload CA",
            crt_path.display()
        )));
    }
    chain.truncate(2);
    let leaf = Cert::parse(&chain[0])
        .ok_or_else(|| unavailable(format!("{}: not a certificate", crt_path.display())))?;
    let caller = leaf.component_id().ok_or_else(|| {
        unavailable(format!(
            "{} names no component (spiffe://opngw/component/…)",
            crt_path.display()
        ))
    })?;
    let ca_path = dir.join("ca.pem");
    let ca = std::fs::read_to_string(&ca_path)
        .map_err(|e| unavailable(format!("cannot read {}: {e}", ca_path.display())))?;
    let roots: Vec<Cert> = pem_blocks(&ca, "CERTIFICATE")
        .iter()
        .filter_map(|d| Cert::parse(d))
        .collect();
    if roots.is_empty() {
        return Err(unavailable(format!(
            "{} holds no certificate",
            ca_path.display()
        )));
    }
    // The key is needed only to sign; a receiver may verify without it.
    let key_path = dir.join("tls.key");
    let key = match std::fs::read_to_string(&key_path) {
        Err(e) => Err(format!("cannot read {}: {e}", key_path.display())),
        Ok(text) => match pem_blocks(&text, "PRIVATE KEY").first() {
            None => Err(format!(
                "{} holds no PKCS#8 private key",
                key_path.display()
            )),
            Some(der) => EcdsaKeyPair::from_pkcs8(
                &signature::ECDSA_P256_SHA256_FIXED_SIGNING,
                der,
                &SystemRandom::new(),
            )
            .map_err(|_| format!("{} is not a P-256 key", key_path.display())),
        },
    };
    #[cfg(feature = "mtls")]
    let key_der = key
        .as_ref()
        .ok()
        .filter(|k| k.public_key().as_ref() == leaf.key_point.as_slice())
        .and_then(|_| std::fs::read_to_string(&key_path).ok())
        .and_then(|text| pem_blocks(&text, "PRIVATE KEY").into_iter().next());
    let key = key.and_then(|k| {
        if k.public_key().as_ref() == leaf.key_point.as_slice() {
            Ok(k)
        } else {
            Err(format!(
                "{} does not belong to {}",
                key_path.display(),
                crt_path.display()
            ))
        }
    });
    Ok(Loaded {
        leaf,
        chain,
        #[cfg(feature = "mtls")]
        key_der,
        key,
        roots,
        caller,
    })
}

fn sign(
    key: &EcdsaKeyPair,
    chain: &[Vec<u8>],
    claims: &Value,
    rng: &SystemRandom,
) -> Result<String> {
    let x5c: Vec<String> = chain.iter().map(|d| base64_encode(d)).collect();
    let header = serde_json::json!({ "alg": "ES256", "typ": "JWT", "x5c": x5c });
    let input = format!(
        "{}.{}",
        b64url_encode(header.to_string().as_bytes()),
        b64url_encode(claims.to_string().as_bytes())
    );
    let sig = key
        .sign(rng, input.as_bytes())
        .map_err(|_| unavailable("signing failed"))?;
    Ok(format!("{input}.{}", b64url_encode(sig.as_ref())))
}

fn pem_blocks(text: &str, kind: &str) -> Vec<Vec<u8>> {
    let begin = format!("-----BEGIN {kind}-----");
    let end = format!("-----END {kind}-----");
    let mut out = Vec::new();
    let mut body: Option<String> = None;
    for line in text.lines().map(str::trim) {
        if line == begin {
            body = Some(String::new());
        } else if line == end {
            if let Some(der) = body.take().and_then(|b| base64_decode(&b)) {
                out.push(der);
            }
        } else if let Some(b) = body.as_mut() {
            b.push_str(line);
        }
    }
    out
}

// --- a minimal DER reader for X.509 -----------------------------------------------------------

const OID_EC_PUBLIC_KEY: &[u8] = &[0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01];
const OID_P256: &[u8] = &[0x2a, 0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07];
const OID_P384: &[u8] = &[0x2b, 0x81, 0x04, 0x00, 0x22];
const OID_ECDSA_SHA256: &[u8] = &[0x2a, 0x86, 0x48, 0xce, 0x3d, 0x04, 0x03, 0x02];
const OID_ECDSA_SHA384: &[u8] = &[0x2a, 0x86, 0x48, 0xce, 0x3d, 0x04, 0x03, 0x03];
const OID_SAN: &[u8] = &[0x55, 0x1d, 0x11];
const OID_BASIC_CONSTRAINTS: &[u8] = &[0x55, 0x1d, 0x13];
const OID_EXT_KEY_USAGE: &[u8] = &[0x55, 0x1d, 0x25];
#[cfg(feature = "mtls")]
const OID_SERVER_AUTH: &[u8] = &[0x2b, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01];
#[cfg(feature = "mtls")]
const OID_CLIENT_AUTH: &[u8] = &[0x2b, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x02];
const OID_CN: &[u8] = &[0x55, 0x04, 0x03];

struct Der<'a>(&'a [u8]);

impl<'a> Der<'a> {
    /// The next element: (tag, content, the whole element).
    fn next(&mut self) -> Option<(u8, &'a [u8], &'a [u8])> {
        let data = self.0;
        let tag = *data.first()?;
        let first = *data.get(1)?;
        let (len, head) = if first < 0x80 {
            (usize::from(first), 2)
        } else {
            let n = usize::from(first & 0x7f);
            if n == 0 || n > 4 {
                return None;
            }
            let mut len = 0usize;
            for b in data.get(2..2 + n)? {
                len = (len << 8) | usize::from(*b);
            }
            (len, 2 + n)
        };
        let end = head.checked_add(len)?;
        let whole = data.get(..end)?;
        self.0 = &data[end..];
        Some((tag, &whole[head..], whole))
    }

    fn expect(&mut self, tag: u8) -> Option<&'a [u8]> {
        let (t, content, _) = self.next()?;
        (t == tag).then_some(content)
    }

    fn peek(&self) -> Option<u8> {
        self.0.first().copied()
    }
}

struct Cert {
    tbs: Vec<u8>,
    sig_alg: Vec<u8>,
    signature: Vec<u8>,
    issuer: Vec<u8>,
    subject: Vec<u8>,
    cn: Option<String>,
    not_before: i64,
    not_after: i64,
    key_alg: Vec<u8>,
    key_curve: Vec<u8>,
    key_point: Vec<u8>,
    uris: Vec<String>,
    #[cfg_attr(not(feature = "mtls"), allow(dead_code))]
    dns: Vec<String>,
    is_ca: bool,
    /// The OIDs of the extended key usage extension (empty without one).
    #[cfg_attr(not(feature = "mtls"), allow(dead_code))]
    ext_key_usage: Vec<Vec<u8>>,
}

impl Cert {
    fn parse(der: &[u8]) -> Option<Self> {
        let mut outer = Der(der);
        let mut cert = Der(outer.expect(0x30)?);
        if !outer.0.is_empty() {
            return None;
        }
        let (tag, tbs_content, tbs) = cert.next()?;
        if tag != 0x30 {
            return None;
        }
        let sig_alg = Der(cert.expect(0x30)?).expect(0x06)?.to_vec();
        let bits = cert.expect(0x03)?;
        let signature = bits.get(1..)?.to_vec();

        let mut t = Der(tbs_content);
        if t.peek() == Some(0xa0) {
            t.next()?;
        }
        t.expect(0x02)?; // serial
        t.expect(0x30)?; // signature algorithm
        let (tag, issuer_content, issuer) = t.next()?;
        let _ = issuer_content;
        if tag != 0x30 {
            return None;
        }
        let mut validity = Der(t.expect(0x30)?);
        let not_before = time(validity.next()?)?;
        let not_after = time(validity.next()?)?;
        let (tag, subject_content, subject) = t.next()?;
        if tag != 0x30 {
            return None;
        }
        let mut spki = Der(t.expect(0x30)?);
        let mut alg = Der(spki.expect(0x30)?);
        let key_alg = alg.expect(0x06)?.to_vec();
        let key_curve = alg.expect(0x06).unwrap_or_default().to_vec();
        let key_point = spki.expect(0x03)?.get(1..)?.to_vec();

        let mut uris = Vec::new();
        let mut dns = Vec::new();
        let mut is_ca = false;
        let mut ext_key_usage = Vec::new();
        while let Some((tag, content, _)) = t.next() {
            if tag != 0xa3 {
                continue;
            }
            let mut exts = Der(Der(content).expect(0x30)?);
            while let Some((tag, ext, _)) = exts.next() {
                if tag != 0x30 {
                    return None;
                }
                let mut e = Der(ext);
                let oid = e.expect(0x06)?;
                if e.peek() == Some(0x01) {
                    e.next()?;
                }
                let value = e.expect(0x04)?;
                if oid == OID_SAN {
                    let mut names = Der(Der(value).expect(0x30)?);
                    while let Some((tag, name, _)) = names.next() {
                        if tag == 0x86 {
                            uris.push(String::from_utf8(name.to_vec()).ok()?);
                        } else if tag == 0x82 {
                            dns.push(String::from_utf8(name.to_vec()).ok()?);
                        }
                    }
                } else if oid == OID_BASIC_CONSTRAINTS {
                    let mut bc = Der(Der(value).expect(0x30)?);
                    if bc.peek() == Some(0x01) {
                        is_ca = bc.expect(0x01)?.first().is_some_and(|b| *b != 0);
                    }
                } else if oid == OID_EXT_KEY_USAGE {
                    let mut usages = Der(Der(value).expect(0x30)?);
                    while let Some((tag, usage, _)) = usages.next() {
                        if tag == 0x06 {
                            ext_key_usage.push(usage.to_vec());
                        }
                    }
                }
            }
        }
        Some(Self {
            tbs: tbs.to_vec(),
            sig_alg,
            signature,
            issuer: issuer.to_vec(),
            subject: subject.to_vec(),
            cn: common_name(subject_content),
            not_before,
            not_after,
            key_alg,
            key_curve,
            key_point,
            uris,
            dns,
            is_ca,
            ext_key_usage,
        })
    }

    /// Whether `parent`'s key signed this certificate (ECDSA with SHA-256 or SHA-384).
    fn signed_by(&self, parent: &Cert) -> bool {
        if parent.key_alg != OID_EC_PUBLIC_KEY {
            return false;
        }
        let p256 = parent.key_curve == OID_P256;
        let p384 = parent.key_curve == OID_P384;
        let sha256 = self.sig_alg == OID_ECDSA_SHA256;
        let sha384 = self.sig_alg == OID_ECDSA_SHA384;
        let alg: &dyn signature::VerificationAlgorithm = match (p256, p384, sha256, sha384) {
            (true, _, true, _) => &signature::ECDSA_P256_SHA256_ASN1,
            (true, _, _, true) => &signature::ECDSA_P256_SHA384_ASN1,
            (_, true, true, _) => &signature::ECDSA_P384_SHA256_ASN1,
            (_, true, _, true) => &signature::ECDSA_P384_SHA384_ASN1,
            _ => return false,
        };
        UnparsedPublicKey::new(alg, &parent.key_point)
            .verify(&self.tbs, &self.signature)
            .is_ok()
    }

    /// The one spiffe://opngw/component/… URI SAN.
    fn component_id(&self) -> Option<Caller> {
        let mut found = None;
        for uri in &self.uris {
            match parse_component_id(uri) {
                Some(c) if found.is_none() => found = Some(c),
                Some(_) => return None,
                None if uri.starts_with(COMPONENT_ID_PREFIX) => return None,
                None => {}
            }
        }
        found
    }
}

fn common_name(name: &[u8]) -> Option<String> {
    let mut rdns = Der(name);
    let mut cn = None;
    while let Some((_, set, _)) = rdns.next() {
        let mut atvs = Der(set);
        while let Some((_, atv, _)) = atvs.next() {
            let mut a = Der(atv);
            if a.expect(0x06)? == OID_CN {
                let (_, value, _) = a.next()?;
                cn = Some(String::from_utf8(value.to_vec()).ok()?);
            }
        }
    }
    cn
}

/// UTCTime (YYMMDDHHMMSSZ) or GeneralizedTime (YYYYMMDDHHMMSSZ) as Unix seconds.
fn time((tag, content, _): (u8, &[u8], &[u8])) -> Option<i64> {
    let text = std::str::from_utf8(content).ok()?;
    let text = text.strip_suffix('Z')?;
    if !text.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let (year, rest) = match (tag, text.len()) {
        (0x17, 12) => {
            let yy: i64 = text[..2].parse().ok()?;
            (if yy < 50 { 2000 + yy } else { 1900 + yy }, &text[2..])
        }
        (0x18, 14) => (text[..4].parse().ok()?, &text[4..]),
        _ => return None,
    };
    let n = |i: usize| rest[i..i + 2].parse::<u32>().ok();
    let (month, day, hour, minute, second) = (n(0)?, n(2)?, n(4)?, n(6)?, n(8)?);
    if !(1..=12).contains(&month)
        || !(1..=31).contains(&day)
        || hour > 23
        || minute > 59
        || second > 60
    {
        return None;
    }
    let days = days_from_civil(year, month, day);
    Some(days * 86_400 + i64::from(hour) * 3600 + i64::from(minute) * 60 + i64::from(second))
}
