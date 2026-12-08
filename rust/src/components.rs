//! Component discovery from `OPNGW_COMPONENTS` (opngw ADR-0162 §1).
//!
//! The runner names the environment's other components, reachable inside its private network:
//!
//! ```no_run
//! # fn demo() -> opngw::Result<()> {
//! let api = opngw::component("api")?;
//! let health = format!("{}/health", api.url.as_deref().unwrap_or_default());
//! let grpc_target = opngw::component("rpc")?.address();
//! # Ok(()) }
//! ```
//!
//! The names resolve only inside that network, never from a browser.

use std::collections::BTreeMap;

use serde_json::Value as Json;

use crate::error::{Error, Result};

const VARIABLE: &str = "OPNGW_COMPONENTS";

/// One component of the environment's private network.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Component {
    /// Host name inside the private network, e.g. `api`.
    pub host: String,
    /// Port the component listens on.
    pub port: u16,
    /// `http`, `http2`, `grpc` or `tcp`.
    pub protocol: String,
    /// Base URL (`http://api:8080`, `https://api:8080` with TLS); `None` for `tcp`.
    pub url: Option<String>,
    /// Whether the component serves mTLS (`components.<c>.mtls`, opngw ADR-0162 §3): call it with
    /// the client configuration of `opngw::mtls` (feature `mtls`).
    pub tls: bool,
}

impl Component {
    /// `host:port`, e.g. the target of a gRPC channel.
    pub fn address(&self) -> String {
        format!("{}:{}", self.host, self.port)
    }
}

fn invalid(message: impl AsRef<str>) -> Error {
    Error::configuration(None, "invalid", format!("{VARIABLE}: {}", message.as_ref()))
}

fn entry(name: &str, value: &Json) -> Result<Component> {
    let Some(obj) = value.as_object() else {
        return Err(invalid(format!("component {name} is not an object")));
    };
    let host = obj
        .get("host")
        .and_then(Json::as_str)
        .filter(|h| !h.is_empty())
        .ok_or_else(|| invalid(format!("component {name} has no host")))?;
    let port = obj
        .get("port")
        .and_then(Json::as_u64)
        .and_then(|p| u16::try_from(p).ok())
        .filter(|p| *p != 0)
        .ok_or_else(|| invalid(format!("component {name} has no valid port")))?;
    let protocol = obj
        .get("protocol")
        .and_then(Json::as_str)
        .filter(|p| !p.is_empty())
        .ok_or_else(|| invalid(format!("component {name} has no protocol")))?;
    let url = match obj.get("url") {
        None | Some(Json::Null) => None,
        Some(Json::String(u)) if u.is_empty() => None,
        Some(Json::String(u)) => Some(u.clone()),
        Some(_) => {
            return Err(invalid(format!(
                "component {name} has a url that is not a string"
            )));
        }
    };
    let tls = match obj.get("tls") {
        None | Some(Json::Null) => false,
        Some(Json::Bool(b)) => *b,
        Some(_) => {
            return Err(invalid(format!(
                "component {name} has a tls that is not a boolean"
            )));
        }
    };
    Ok(Component {
        host: host.to_owned(),
        port,
        protocol: protocol.to_owned(),
        url,
        tls,
    })
}

/// Parses `OPNGW_COMPONENTS`: `{"version": 1, "components": {"<name>": {…}}}`.
///
/// Empty text means no components; unknown fields are ignored. Malformed JSON and a version newer
/// than 1 are an [`ErrorKind::Configuration`](crate::ErrorKind::Configuration) error.
pub fn parse_components(text: &str) -> Result<BTreeMap<String, Component>> {
    if text.trim().is_empty() {
        return Ok(BTreeMap::new());
    }
    let raw: Json = serde_json::from_str(text).map_err(|_| invalid("not valid JSON"))?;
    let Some(doc) = raw.as_object() else {
        return Err(invalid("must be a JSON object"));
    };
    match doc.get("version") {
        None | Some(Json::Null) => {}
        Some(v) => match v.as_i64() {
            None => return Err(invalid("version must be an integer")),
            Some(n) if n > 1 => {
                return Err(invalid(format!(
                    "version {n} is newer than this SDK understands (1)"
                )));
            }
            Some(_) => {}
        },
    }
    match doc.get("components") {
        None | Some(Json::Null) => Ok(BTreeMap::new()),
        Some(Json::Object(entries)) => entries
            .iter()
            .map(|(name, v)| Ok((name.clone(), entry(name, v)?)))
            .collect(),
        Some(_) => Err(invalid("components must be a JSON object")),
    }
}

/// The components the runner names in `OPNGW_COMPONENTS`; none where it is unset.
pub fn components() -> Result<BTreeMap<String, Component>> {
    parse_components(&std::env::var(VARIABLE).unwrap_or_default())
}

/// The component of that name from `OPNGW_COMPONENTS`; an unknown name is an
/// [`ErrorKind::Configuration`](crate::ErrorKind::Configuration) error with the code
/// `component_not_found`.
pub fn component(name: &str) -> Result<Component> {
    lookup(components()?, name)
}

fn lookup(mut all: BTreeMap<String, Component>, name: &str) -> Result<Component> {
    if let Some(found) = all.remove(name) {
        return Ok(found);
    }
    let hint = if all.is_empty() {
        format!("{VARIABLE} is not set")
    } else {
        let names: Vec<&str> = all.keys().map(String::as_str).collect();
        format!("components: {}", names.join(", "))
    };
    Err(Error::configuration(
        None,
        "component_not_found",
        format!("{VARIABLE}: no component {name} ({hint})"),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ErrorKind;

    const EXAMPLE: &str = r#"{"version": 1, "extra": true, "components": {
        "api": {"host": "api", "port": 8080, "protocol": "http", "url": "http://api:8080", "weight": 3},
        "rpc": {"host": "rpc", "port": 9090, "protocol": "grpc", "url": "https://rpc:9090", "tls": true},
        "cache": {"host": "cache", "port": 6379, "protocol": "tcp"}}}"#;

    #[test]
    fn parses_a_full_example() {
        let all = parse_components(EXAMPLE).unwrap();
        assert_eq!(all.keys().collect::<Vec<_>>(), ["api", "cache", "rpc"]);
        assert_eq!(
            all["api"],
            Component {
                host: "api".into(),
                port: 8080,
                protocol: "http".into(),
                url: Some("http://api:8080".into()),
                tls: false,
            }
        );
        assert!(all["rpc"].tls);
        assert_eq!(all["rpc"].url.as_deref(), Some("https://rpc:9090"));
        assert_eq!(all["rpc"].address(), "rpc:9090");
        assert_eq!(all["cache"].protocol, "tcp");
        assert_eq!(all["cache"].url, None);
    }

    #[test]
    fn missing_or_empty_is_no_components() {
        assert!(parse_components("").unwrap().is_empty());
        assert!(parse_components("  ").unwrap().is_empty());
    }

    #[test]
    fn a_newer_version_is_an_error() {
        let err = parse_components(r#"{"version": 2, "components": {}}"#).unwrap_err();
        assert_eq!(err.kind(), ErrorKind::Configuration);
        assert!(err.to_string().contains("OPNGW_COMPONENTS"), "{err}");
    }

    #[test]
    fn malformed_json_is_an_error() {
        let err = parse_components("{not json").unwrap_err();
        assert_eq!(err.kind(), ErrorKind::Configuration);
        assert!(err.to_string().contains("OPNGW_COMPONENTS"), "{err}");
    }

    #[test]
    fn an_unknown_name_is_an_error() {
        let all = parse_components(EXAMPLE).unwrap();
        assert_eq!(lookup(all.clone(), "api").unwrap().port, 8080);
        let err = lookup(all, "nope").unwrap_err();
        assert_eq!(err.kind(), ErrorKind::Configuration);
        assert_eq!(err.code(), "component_not_found");
        assert!(err.to_string().contains("OPNGW_COMPONENTS"), "{err}");
    }
}
