//! The dev runtime's stream and media bindings (opngw ADR-0131 §7): listed, every call 501
//! unsupported_in_dev (low fidelity).

#![cfg(feature = "dev")]

use std::collections::BTreeMap;

use opngw::dev::{Binding, Options, Runtime};
use opngw::{ErrorKind, MediaOutput, StreamVideosListParams};

#[tokio::test]
async fn stream_and_media_answer_unsupported_in_dev() {
    let runtime = Runtime::start(Options {
        bindings: BTreeMap::from([
            ("STREAM".to_string(), Binding::new("stream")),
            ("MEDIA".to_string(), Binding::new("media")),
        ]),
        ..Default::default()
    })
    .unwrap();
    let env = runtime.env().unwrap();
    assert_eq!(env.kind("STREAM").as_deref(), Some("stream"));
    assert_eq!(env.kind("MEDIA").as_deref(), Some("media"));
    let e = env
        .stream("STREAM")
        .unwrap()
        .videos()
        .list(&StreamVideosListParams::default())
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::Stream);
    assert_eq!((e.code(), e.status()), ("unsupported_in_dev", 501));
    assert_eq!(e.stream_error_name(), Some("InternalError"));
    let e = env
        .media("MEDIA")
        .unwrap()
        .input(b"x".to_vec())
        .output(&MediaOutput::default())
        .await
        .unwrap_err();
    assert_eq!((e.code(), e.status()), ("unsupported_in_dev", 501));
}
