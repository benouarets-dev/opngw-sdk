//! Vector indexes (kind vectorize, opngw ADR-0126) against a fake bindings proxy: the bodies
//! sent, the answers mapped, the limits checked before a call, and the error codes.

use std::sync::{Arc, Mutex};

use axum::body::Bytes;
use axum::http::{Method, StatusCode, Uri};
use axum::response::IntoResponse;
use opngw::{Env, ErrorKind, ReturnMetadata, Vector, VectorIndexInfo, VectorMutation, VectorQuery};
use serde_json::{Map, Value as Json, json};

#[derive(Clone, Debug)]
struct Seen {
    method: Method,
    path: String,
    content_type: Option<String>,
    body: Bytes,
}

fn error(status: StatusCode, code: &str) -> axum::response::Response {
    (
        status,
        [("x-opngw-error", code.to_string())],
        json!({"error": {"code": code, "message": format!("refused: {code}")}}).to_string(),
    )
        .into_response()
}

fn ok(v: &Json) -> axum::response::Response {
    ([("content-type", "application/json")], v.to_string()).into_response()
}

async fn proxy() -> (String, Arc<Mutex<Vec<Seen>>>) {
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    let app = axum::Router::new().fallback(
        move |method: Method, uri: Uri, headers: axum::http::HeaderMap, body: Bytes| {
            let log = log.clone();
            async move {
                log.lock().unwrap().push(Seen {
                    method: method.clone(),
                    path: uri.path().to_string(),
                    content_type: headers
                        .get("content-type")
                        .and_then(|v| v.to_str().ok())
                        .map(str::to_string),
                    body: body.clone(),
                });
                match uri.path() {
                    "/v1/vectorize/docs/insert" | "/v1/vectorize/docs/upsert" => {
                        ok(&json!({"mutationId": "7", "count": 1, "ids": ["a"]}))
                    }
                    "/v1/vectorize/docs/delete_by_ids" => {
                        ok(&json!({"mutationId": "8", "count": 0, "ids": []}))
                    }
                    "/v1/vectorize/docs/query" => ok(&json!({"count": 2, "matches": [
                        {"id": "a", "score": 0.99, "values": [1, 0.10000000149011612, 0],
                            "namespace": "n", "metadata": {"genre": "doc", "year": 2001}},
                        {"id": "b", "score": null}
                    ]})),
                    "/v1/vectorize/docs/get_by_ids" => ok(&json!({"vectors": [
                        {"id": "b", "values": [0, 1, 0]},
                        {"id": "a", "values": [1, 0, 0], "namespace": "n", "metadata": {"g": 1}}
                    ]})),
                    "/v1/vectorize/docs" => ok(&json!({"dimensions": 3, "metric": "cosine",
                        "vectorCount": 2, "processedUpToDatetime": 1_764_928_800_000_i64,
                        "processedUpToMutation": 8})),
                    "/v1/vectorize/broken/query" => error(StatusCode::BAD_REQUEST, "invalid"),
                    "/v1/vectorize/broken/insert" => {
                        error(StatusCode::PAYLOAD_TOO_LARGE, "too_large")
                    }
                    "/v1/vectorize/broken" => error(StatusCode::BAD_GATEWAY, "unavailable"),
                    _ => error(StatusCode::NOT_FOUND, "unknown_call"),
                }
            }
        },
    );
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    (url, seen)
}

fn env(url: &str) -> Env {
    Env::builder()
        .url(url)
        .vars([(
            "OPNGW_BINDINGS",
            r#"{"docs": {"kind": "vectorize", "dimensions": 3, "metric": "cosine"},
                "broken": {"kind": "vectorize", "dimensions": null, "metric": "euclidean"},
                "cache": {"kind": "sqlite"}}"#,
        )])
        .build()
        .unwrap()
}

fn seen(log: &Arc<Mutex<Vec<Seen>>>) -> Vec<Seen> {
    log.lock().unwrap().clone()
}

fn body(s: &Seen) -> Json {
    serde_json::from_slice(&s.body).unwrap()
}

fn object(v: Json) -> Map<String, Json> {
    v.as_object().cloned().unwrap()
}

#[tokio::test]
async fn accessor() {
    let (url, _) = proxy().await;
    let env = env(&url);
    assert_eq!(env.kind("docs").as_deref(), Some("vectorize"));
    assert!(opngw::KINDS.contains(&"vectorize"));
    assert_eq!(
        env.vectorize("cache").unwrap_err().kind(),
        ErrorKind::WrongKind
    );
    assert_eq!(
        env.vectorize("nope").unwrap_err().kind(),
        ErrorKind::BindingNotFound
    );
    assert_eq!(env.vectorize("docs").unwrap().name(), "docs");
}

#[tokio::test]
async fn writes() {
    let (url, log) = proxy().await;
    let index = env(&url).vectorize("docs").unwrap();
    let m = index
        .upsert(&[
            Vector::new("a", vec![1.0, 0.1, 0.0])
                .namespace("n")
                .metadata(object(json!({"genre": "doc", "html": "<b>ä"}))),
            Vector::new("b", vec![0.0, 1.0, 0.0]),
        ])
        .await
        .unwrap();
    assert_eq!(
        m,
        VectorMutation {
            mutation_id: "7".into(),
            count: 1,
            ids: vec!["a".into()]
        }
    );
    let s = &seen(&log)[0];
    assert_eq!(
        (&s.method, s.path.as_str(), s.content_type.as_deref()),
        (
            &Method::POST,
            "/v1/vectorize/docs/upsert",
            Some("application/json")
        )
    );
    assert_eq!(
        body(s),
        json!({"vectors": [
            {"id": "a", "values": [1.0, 0.1, 0.0], "namespace": "n",
                "metadata": {"genre": "doc", "html": "<b>ä"}},
            {"id": "b", "values": [0.0, 1.0, 0.0]}
        ]})
    );
    index
        .insert(&[Vector::new("a", vec![1.0, 2.0, 3.0])])
        .await
        .unwrap();
    assert_eq!(seen(&log)[1].path, "/v1/vectorize/docs/insert");
    let m = index.delete_by_ids(Vec::<String>::new()).await.unwrap();
    assert_eq!((m.mutation_id.as_str(), m.count), ("8", 0));
    assert_eq!(body(&seen(&log)[2]), json!({"ids": []}));
}

#[tokio::test]
async fn limits() {
    let (url, log) = proxy().await;
    let index = env(&url).vectorize("docs").unwrap();
    let long = "x".repeat(65);
    let big = object(json!({"t": "x".repeat(10 << 10)}));
    let q = VectorQuery::default();
    let one = |id: &str| Vector::new(id, vec![1.0]);
    let invalid = [
        index.insert(&[one("")]).await.unwrap_err(),
        index.insert(&[one(&long)]).await.unwrap_err(),
        index.insert(&[one(&"ä".repeat(33))]).await.unwrap_err(),
        index
            .insert(&[Vector::new("a", Vec::new())])
            .await
            .unwrap_err(),
        index
            .insert(&[Vector::new("a", vec![0.0; 1537])])
            .await
            .unwrap_err(),
        index
            .upsert(&[Vector::new("a", vec![f32::NAN])])
            .await
            .unwrap_err(),
        index.query(&[f32::INFINITY], &q).await.unwrap_err(),
        index
            .upsert(&[one("a").namespace(long.clone())])
            .await
            .unwrap_err(),
        index.upsert(&[one("a").metadata(big)]).await.unwrap_err(),
        index.delete_by_ids([""]).await.unwrap_err(),
        index
            .query(
                &[1.0],
                &VectorQuery {
                    top_k: Some(0),
                    ..q.clone()
                },
            )
            .await
            .unwrap_err(),
        index
            .query(
                &[1.0],
                &VectorQuery {
                    top_k: Some(101),
                    ..q.clone()
                },
            )
            .await
            .unwrap_err(),
        index
            .query(
                &[1.0],
                &VectorQuery {
                    top_k: Some(51),
                    return_values: true,
                    ..q.clone()
                },
            )
            .await
            .unwrap_err(),
        index
            .query_by_id(
                "a",
                &VectorQuery {
                    top_k: Some(51),
                    return_metadata: ReturnMetadata::All,
                    ..q.clone()
                },
            )
            .await
            .unwrap_err(),
        index.query_by_id("", &q).await.unwrap_err(),
        index
            .query(
                &[1.0],
                &VectorQuery {
                    namespace: Some(long.clone()),
                    ..q.clone()
                },
            )
            .await
            .unwrap_err(),
    ];
    for (i, e) in invalid.iter().enumerate() {
        assert_eq!(e.kind(), ErrorKind::Invalid, "case {i}: {e}");
    }
    let many = vec![one("a"); 1001];
    assert_eq!(
        index.upsert(&many).await.unwrap_err().kind(),
        ErrorKind::TooLarge
    );
    assert_eq!(
        index.get_by_ids(vec!["a"; 1001]).await.unwrap_err().kind(),
        ErrorKind::TooLarge
    );
    assert!(seen(&log).is_empty());
    index
        .query(
            &[1.0],
            &VectorQuery {
                top_k: Some(51),
                return_metadata: ReturnMetadata::Indexed,
                ..q
            },
        )
        .await
        .unwrap();
}

#[tokio::test]
async fn query() {
    let (url, log) = proxy().await;
    let index = env(&url).vectorize("docs").unwrap();
    let found = index
        .query(
            &[1.0, 0.0, 0.0],
            &VectorQuery {
                top_k: Some(2),
                namespace: Some("n".into()),
                return_values: true,
                return_metadata: ReturnMetadata::All,
                filter: Some(object(json!({"genre": "doc", "year": {"$gte": 2000}}))),
            },
        )
        .await
        .unwrap();
    assert_eq!(found.count, 2);
    let a = &found.matches[0];
    assert_eq!((a.id.as_str(), a.score), ("a", 0.99));
    assert_eq!(a.values.as_deref(), Some(&[1.0, 0.1, 0.0][..]));
    assert_eq!(a.namespace.as_deref(), Some("n"));
    assert_eq!(
        a.metadata,
        Some(object(json!({"genre": "doc", "year": 2001})))
    );
    let b = &found.matches[1];
    assert_eq!(b.id, "b");
    assert!(b.score.is_nan());
    assert!(b.values.is_none() && b.namespace.is_none() && b.metadata.is_none());
    assert_eq!(
        body(&seen(&log)[0]),
        json!({"vector": [1.0, 0.0, 0.0], "topK": 2, "namespace": "n", "returnValues": true,
            "returnMetadata": "all", "filter": {"genre": "doc", "year": {"$gte": 2000}}})
    );
    index
        .query_by_id("a", &VectorQuery::default())
        .await
        .unwrap();
    assert_eq!(body(&seen(&log)[1]), json!({"id": "a"}));
}

#[tokio::test]
async fn get_and_describe() {
    let (url, log) = proxy().await;
    let index = env(&url).vectorize("docs").unwrap();
    let got = index.get_by_ids(["b", "a", "c"]).await.unwrap();
    assert_eq!(
        got,
        vec![
            Vector::new("b", vec![0.0, 1.0, 0.0]),
            Vector::new("a", vec![1.0, 0.0, 0.0])
                .namespace("n")
                .metadata(object(json!({"g": 1}))),
        ]
    );
    assert_eq!(body(&seen(&log)[0]), json!({"ids": ["b", "a", "c"]}));
    assert_eq!(
        index.describe().await.unwrap(),
        VectorIndexInfo {
            dimensions: 3,
            metric: "cosine".into(),
            vector_count: 2,
            processed_up_to_datetime: 1_764_928_800_000,
            processed_up_to_mutation: 8,
        }
    );
    let s = &seen(&log)[1];
    assert_eq!(
        (&s.method, s.path.as_str()),
        (&Method::GET, "/v1/vectorize/docs")
    );
}

#[tokio::test]
async fn errors() {
    let (url, _) = proxy().await;
    let index = env(&url).vectorize("broken").unwrap();
    let e = index
        .query(&[1.0, 2.0], &VectorQuery::default())
        .await
        .unwrap_err();
    assert_eq!(
        (e.kind(), e.status(), e.binding()),
        (ErrorKind::Invalid, 400, Some("broken"))
    );
    assert_eq!(
        index
            .insert(&[Vector::new("a", vec![1.0])])
            .await
            .unwrap_err()
            .kind(),
        ErrorKind::TooLarge
    );
    assert_eq!(
        index.describe().await.unwrap_err().kind(),
        ErrorKind::Unavailable
    );
}
