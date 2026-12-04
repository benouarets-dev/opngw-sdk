//! X-Opngw-Identity verification against the vectors shared by every SDK (testdata/): minted
//! like opngw's gateway, checked against opngw-identity's reference verifier.
#![cfg(feature = "identity")]

use std::time::{Duration, UNIX_EPOCH};

use opngw::identity::{
    IdentityError, IdentityKeys, Jwk, JwkSet, RemoteIdentityKeys, VerifyIdentityOptions,
    verify_identity,
};
use serde_json::Value;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

fn vectors() -> Value {
    let path = concat!(env!("CARGO_MANIFEST_DIR"), "/../testdata/identity.json");
    serde_json::from_str(&std::fs::read_to_string(path).expect("vectors")).expect("json")
}

fn options(v: &Value, now: u64) -> VerifyIdentityOptions {
    let mut o = VerifyIdentityOptions::new(v["audience"].as_str().unwrap_or_default());
    o.now = Some(UNIX_EPOCH + Duration::from_secs(now));
    o
}

#[tokio::test]
async fn vectors_verify_as_the_reference() {
    let v = vectors();
    let keys: JwkSet = serde_json::from_value(v["jwks"].clone()).expect("jwks");
    for c in v["cases"].as_array().expect("cases") {
        let name = c["name"].as_str().unwrap_or_default();
        let got = verify_identity(
            c["token"].as_str().unwrap_or_default(),
            &keys,
            &options(&v, c["now"].as_u64().unwrap_or_default()),
        )
        .await;
        let want = c["expect"].as_str().unwrap_or_default();
        match got {
            Ok(identity) => {
                assert_eq!(want, "ok", "{name}");
                if let Some(fields) = c["identity"].as_object() {
                    let mine = serde_json::json!({
                        "subject": identity.subject, "auth_method": identity.auth_method,
                        "tenant": identity.tenant, "key_id": identity.key_id,
                        "organization": identity.organization, "issuer": identity.issuer,
                        "scopes": identity.scopes, "permissions": identity.permissions,
                        "token_id": identity.token_id, "request_id": identity.request_id,
                    });
                    for (k, value) in fields {
                        assert_eq!(&mine[k], value, "{name}: {k}");
                    }
                }
            }
            Err(e) => assert_eq!(e.reason(), want, "{name}"),
        }
    }
    let empty: Vec<Jwk> = Vec::new();
    let missing = verify_identity("  ", &empty, &VerifyIdentityOptions::new("a")).await;
    assert!(matches!(missing, Err(IdentityError::Missing)));
}

/// A server that answers every request with the key set and counts the requests.
async fn jwks_server(body: String) -> (String, std::sync::Arc<std::sync::atomic::AtomicUsize>) {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind");
    let url = format!("http://{}/jwks.json", listener.local_addr().expect("addr"));
    let count = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let counter = count.clone();
    tokio::spawn(async move {
        while let Ok((mut socket, _)) = listener.accept().await {
            counter.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            let mut buf = [0u8; 4096];
            let _ = socket.read(&mut buf).await;
            let answer = format!(
                "HTTP/1.1 200 OK\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
                body.len()
            );
            let _ = socket.write_all(answer.as_bytes()).await;
        }
    });
    (url, count)
}

#[tokio::test]
async fn remote_keys_refetch_for_an_unknown_kid_rate_limited() {
    let v = vectors();
    let ok = &v["cases"][0];
    let token = ok["token"].as_str().unwrap_or_default();
    let opts = options(&v, ok["now"].as_u64().unwrap_or_default());

    let (url, count) = jwks_server(r#"{"keys":[]}"#.into()).await;
    let mut keys = RemoteIdentityKeys::new(url);
    keys.refresh_gap = Duration::from_secs(3600);
    let first = verify_identity(token, &keys, &opts).await;
    assert!(matches!(first, Err(IdentityError::UnknownKey)));
    let again = verify_identity(token, &keys, &opts).await;
    assert!(matches!(again, Err(IdentityError::UnknownKey)));
    assert_eq!(count.load(std::sync::atomic::Ordering::SeqCst), 1);

    let (url, count) = jwks_server(v["jwks"].to_string()).await;
    let keys = RemoteIdentityKeys::new(url);
    let caller = verify_identity(token, &keys, &opts)
        .await
        .expect("verified");
    assert_eq!(caller.subject, "key:k_123");
    assert_eq!(keys.keys(false).await.expect("cached").len(), 1);
    assert_eq!(count.load(std::sync::atomic::Ordering::SeqCst), 1);
}
