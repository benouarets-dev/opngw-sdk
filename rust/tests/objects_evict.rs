//! Eviction of idle objects (ADR-0121 §2), in a test binary of its own: it shortens the eviction
//! time for the whole process.
#![cfg(feature = "objects")]

use std::sync::atomic::{AtomicU32, Ordering};
use std::time::Duration;

use opngw::objects::{DurableObject, State, set_evict_after};
use opngw::{BoxError, Env, Invocations};
use serde_json::{Value, json};

static CONSTRUCTED: AtomicU32 = AtomicU32::new(0);

struct Counter {
    ctx: State,
}

impl DurableObject for Counter {
    fn new(ctx: State, _env: Env) -> Self {
        CONSTRUCTED.fetch_add(1, Ordering::SeqCst);
        Self { ctx }
    }

    async fn rpc(&self, _method: &str, _args: Vec<Value>) -> Result<Value, BoxError> {
        let n = self.ctx.storage().get::<i64>("count")?.unwrap_or(0) + 1;
        self.ctx.storage().put("count", &n)?;
        Ok(json!(n))
    }
}

#[tokio::test]
async fn evicts_idle_objects_and_builds_them_again() {
    set_evict_after(Duration::from_millis(50));
    let dir = std::env::temp_dir().join(format!("opngw-objects-evict-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let env = Env::builder()
        .url("http://127.0.0.1:9")
        .vars([("OPNGW_BINDINGS", r#"{"counters": {"kind": "durable_object", "class_name": "Counter", "runtime": "container", "unique_key": "app1-production-C"}}"#)])
        .build()
        .unwrap();
    let invocations = Invocations::new()
        .token("t")
        .object::<Counter>("Counter")
        .objects_env(env)
        .objects_dir(&dir);
    let mut headers = http::HeaderMap::new();
    headers.insert("authorization", "Bearer t".parse().unwrap());
    headers.insert(
        "x-opngw-object-namespace",
        "app1-production-C".parse().unwrap(),
    );
    let path = "/.opngw/v1/objects/Counter/4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db/rpc/increment";
    let call = || async {
        let r = invocations
            .handle(&http::Method::POST, path, &headers, br#"{"args":[]}"#)
            .await
            .unwrap();
        String::from_utf8_lossy(&r.body).to_string()
    };
    call().await;
    call().await;
    assert_eq!(CONSTRUCTED.load(Ordering::SeqCst), 1);
    tokio::time::sleep(Duration::from_millis(200)).await;
    assert_eq!(invocations.object_host().unwrap().live_objects(), 0);
    assert_eq!(call().await, r#"{"result":3}"#);
    assert_eq!(CONSTRUCTED.load(Ordering::SeqCst), 2);
    let _ = std::fs::remove_dir_all(&dir);
}
