//! Caller tokens (opngw ADR-0162): the vectors shared by every SDK (testdata/identity).
#![cfg(feature = "caller-identity")]

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use opngw::ErrorKind;
use opngw::caller_identity::{
    CallerIdentity, caller_authorization, parse_caller_authorization, parse_callers,
};
use serde_json::Value;

fn root() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../testdata/identity")
}

fn vectors() -> Value {
    serde_json::from_str(&std::fs::read_to_string(root().join("vectors.json")).unwrap()).unwrap()
}

fn at(unix: i64) -> impl Fn() -> SystemTime + Send + Sync + 'static {
    move || UNIX_EPOCH + Duration::from_secs(unix as u64)
}

fn with_env(vars: HashMap<String, String>) -> impl Fn(&str) -> Option<String> + Send + Sync {
    move |name| vars.get(name).cloned()
}

fn receiver(v: &Value, case: &Value) -> CallerIdentity {
    let mut vars = HashMap::new();
    vars.insert(
        "OPNGW_CALLERS".to_owned(),
        v["callers"].as_str().unwrap().to_owned(),
    );
    if let Some(c) = case.get("callers").and_then(Value::as_str) {
        vars.insert("OPNGW_CALLERS".to_owned(), c.to_owned());
    }
    if case.get("unset_callers").and_then(Value::as_bool) == Some(true) {
        vars.remove("OPNGW_CALLERS");
    }
    let now = case
        .get("now")
        .and_then(Value::as_i64)
        .filter(|n| *n != 0)
        .unwrap_or(v["now"].as_i64().unwrap());
    CallerIdentity::builder()
        .dir(root().join(v["receiver"].as_str().unwrap()))
        .now(at(now))
        .env(with_env(vars))
        .build()
}

fn expect(
    name: &str,
    got: opngw::Result<opngw::caller_identity::Caller>,
    want: &str,
    caller: Option<&str>,
) {
    match (want, got) {
        ("ok", Ok(c)) => {
            if let Some(id) = caller {
                assert_eq!(c.id, id, "{name}");
            }
        }
        ("ok", Err(e)) => panic!("{name}: {e}"),
        (code, Ok(_)) => panic!("{name}: accepted, want {code}"),
        (code, Err(e)) => {
            assert_eq!(e.code(), code, "{name}: {e}");
            if code == "unauthorized" {
                assert_eq!(e.kind(), ErrorKind::Rejected, "{name}");
            }
        }
    }
}

#[test]
fn vectors_verify() {
    let v = vectors();
    for case in v["cases"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let token = case["token"].as_str().unwrap();
        let r = receiver(&v, case);
        expect(
            name,
            r.verify(token),
            case["expect"].as_str().unwrap(),
            case.get("caller").and_then(Value::as_str),
        );
        if case.get("repeat").and_then(Value::as_bool) == Some(true) {
            expect(name, r.verify(token), "unauthorized", None);
        }
    }
}

#[test]
fn sign_and_verify() {
    let v = vectors();
    let now = v["now"].as_i64().unwrap();
    let app = v["application"].as_str().unwrap();
    let signer = CallerIdentity::builder()
        .dir(root().join("api"))
        .now(at(now))
        .env(with_env(HashMap::new()))
        .build();
    let token = signer.token("pay").unwrap();
    if std::env::var("OPNGW_PRINT_CALLER_TOKEN").is_ok() {
        println!("TOKEN {token}");
    }
    let r = receiver(&v, &Value::Null);
    let caller = r.verify(&token).unwrap();
    assert_eq!(
        caller.id,
        format!("spiffe://opngw/component/{app}/production/api")
    );
    assert_eq!(
        (
            caller.application.as_str(),
            caller.environment.as_str(),
            caller.component.as_str()
        ),
        (app, "production", "api")
    );
    expect("replay", r.verify(&token), "unauthorized", None);

    let token = signer
        .token(&format!("spiffe://opngw/component/{app}/production/pay"))
        .unwrap();
    let header = caller_authorization(&token);
    assert_eq!(parse_caller_authorization(&header), Some(token.as_str()));
    r.verify(&token).unwrap();

    let late = CallerIdentity::builder()
        .dir(root().join("api"))
        .now(at(now + 200 * 365 * 86_400))
        .env(with_env(HashMap::new()))
        .build();
    assert_eq!(
        late.token("pay").unwrap_err().kind(),
        ErrorKind::Configuration
    );
    for bad in ["", "a/b", "spiffe://opngw/component/x/y"] {
        let e = signer.token(bad).unwrap_err();
        assert_eq!(
            (e.kind(), e.code()),
            (ErrorKind::Configuration, "invalid"),
            "{bad}"
        );
    }

    let mut vars = HashMap::new();
    vars.insert("OPNGW_APPLICATION".to_owned(), "app".to_owned());
    vars.insert("OPNGW_ENVIRONMENT".to_owned(), "staging".to_owned());
    let other = CallerIdentity::builder()
        .dir(root().join("api"))
        .now(at(now))
        .env(with_env(vars))
        .build();
    let e = r.verify(&other.token("pay").unwrap()).unwrap_err();
    assert!(e.to_string().contains("another component"), "{e}");
}

#[test]
fn helpers() {
    for (input, want) in [
        ("Opngw-Identity abc", Some("abc")),
        ("opngw-identity   abc", Some("abc")),
        (" OPNGW-IDENTITY abc ", Some("abc")),
        ("Bearer abc", None),
        ("Opngw-Identity", None),
        ("Opngw-Identity a b", None),
    ] {
        assert_eq!(parse_caller_authorization(input), want, "{input}");
    }
    assert_eq!(parse_callers("").unwrap(), None);
    assert_eq!(
        parse_callers(r#"{"version":1,"callers":["a/","b"]}"#)
            .unwrap()
            .unwrap()
            .len(),
        2
    );
    for bad in [r#"{"version":2,"callers":[]}"#, "[", r#"{"callers":[1]}"#] {
        assert_eq!(parse_callers(bad).unwrap_err().code(), "invalid", "{bad}");
    }
}

#[test]
fn rotation() {
    let v = vectors();
    let dir = std::env::temp_dir().join(format!(
        "opngw-caller-rotation-{}-{}",
        std::process::id(),
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&dir).unwrap();
    let copy = |from: &str, mtime: Option<SystemTime>| {
        for n in ["tls.crt", "tls.key", "ca.pem"] {
            std::fs::copy(root().join(from).join(n), dir.join(n)).unwrap();
            if let Some(t) = mtime {
                std::fs::File::options()
                    .write(true)
                    .open(dir.join(n))
                    .unwrap()
                    .set_modified(t)
                    .unwrap();
            }
        }
    };
    copy("api", None);
    let signer = CallerIdentity::builder()
        .dir(&dir)
        .now(at(v["now"].as_i64().unwrap()))
        .env(with_env(HashMap::new()))
        .build();
    assert!(signer.id().unwrap().ends_with("/api"));
    copy("pay", Some(SystemTime::now() + Duration::from_secs(60)));
    assert!(signer.id().unwrap().ends_with("/pay"));
    let _ = std::fs::remove_dir_all(&dir);
}
