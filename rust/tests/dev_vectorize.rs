//! The dev runtime's vector indexes (feature `dev`, opngw ADR-0126): scores per metric, metadata
//! filters, query options, limits and persistence, like Go's dev/vectorize_test.go.
#![cfg(feature = "dev")]

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use opngw::dev::{Binding, Clock, Options, Runtime};
use opngw::{
    ErrorKind, ReturnMetadata, Vector, VectorIndexInfo, VectorMatches, VectorQuery, VectorizeIndex,
};
use serde_json::{Map, Value as Json, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

fn temp_dir(name: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    std::env::temp_dir().join(format!("opngw-dev-{name}-{}-{nanos}", std::process::id()))
}

fn clock() -> Clock {
    Clock::new(UNIX_EPOCH + Duration::from_secs(1_796_378_400))
}

fn object(v: Json) -> Map<String, Json> {
    v.as_object().cloned().unwrap()
}

fn fixture() -> Vec<Vector> {
    vec![
        Vector::new("a", vec![1.0, 0.0, 0.0]).namespace("x").metadata(object(
            json!({"genre": "doc", "year": 1999, "tags": ["t1", "t2"], "nested": {"k": "v"}, "flag": true}),
        )),
        Vector::new("b", vec![0.9, 0.1, 0.0])
            .metadata(object(json!({"genre": "news", "year": 2005, "score": null}))),
        Vector::new("c", vec![0.0, 1.0, 0.0])
            .namespace("y")
            .metadata(object(json!({"genre": "Doc", "year": "2001"}))),
        Vector::new("d", vec![0.0, 0.0, 1.0]),
        Vector::new("e", vec![-1.0, 0.0, 0.0])
            .metadata(object(json!({"genre": "doc", "year": 2010.5}))),
    ]
}

async fn index(binding: Binding) -> (Runtime, VectorizeIndex) {
    let runtime = Runtime::start(Options {
        bindings: BTreeMap::from([("vectors".to_string(), binding)]),
        clock: Some(clock()),
        ..Default::default()
    })
    .unwrap();
    let index = runtime.env().unwrap().vectorize("vectors").unwrap();
    index.upsert(&fixture()).await.unwrap();
    (runtime, index)
}

fn vectorize() -> Binding {
    Binding::new("vectorize")
}

fn ids(found: &VectorMatches) -> String {
    found
        .matches
        .iter()
        .map(|m| m.id.as_str())
        .collect::<Vec<_>>()
        .join(",")
}

fn top(k: u32) -> VectorQuery {
    VectorQuery {
        top_k: Some(k),
        ..Default::default()
    }
}

#[tokio::test]
async fn scores_per_metric() {
    let f = |x: f32| f64::from(x);
    let b = f(0.9) / f(0.9).hypot(f(0.1));
    for (metric, scores) in [
        ("cosine", [1.0, b, 0.0, 0.0, -1.0]),
        (
            "euclidean",
            [0.0, f(0.1).hypot(f(0.1)), 2f64.sqrt(), 2f64.sqrt(), 2.0],
        ),
        ("dot-product", [-1.0, -f(0.9), 0.0, 0.0, 1.0]),
    ] {
        let (_runtime, index) = index(Binding {
            metric: Some(metric.into()),
            ..vectorize()
        })
        .await;
        let found = index.query(&[1.0, 0.0, 0.0], &top(10)).await.unwrap();
        assert_eq!(
            (ids(&found).as_str(), found.count),
            ("a,b,c,d,e", 5),
            "{metric}"
        );
        for (m, want) in found.matches.iter().zip(scores) {
            assert!(
                (m.score - want).abs() < 1e-6,
                "{metric} {} {}",
                m.id,
                m.score
            );
            assert!(m.values.is_none() && m.metadata.is_none());
        }
        let info = index.describe().await.unwrap();
        assert_eq!(
            (
                info.metric.as_str(),
                info.dimensions,
                info.vector_count,
                info.processed_up_to_mutation
            ),
            (metric, 3, 5, 1)
        );
    }
}

#[tokio::test]
async fn filters() {
    let (_runtime, index) = index(Binding {
        dimensions: Some(3),
        ..vectorize()
    })
    .await;
    for (filter, want) in [
        (json!({"genre": "doc"}), "a,e"),
        (json!({"genre": {"$eq": "doc"}}), "a,e"),
        (json!({"genre": {"$ne": "doc"}}), "b,c,d"),
        (json!({"genre": {"$in": ["doc", "news"]}}), "a,b,e"),
        (json!({"genre": {"$nin": ["doc", "news"]}}), "c,d"),
        (json!({"genre": {"$in": []}}), ""),
        (json!({"genre": {"$nin": []}}), "a,b,c,d,e"),
        (json!({"genre": {"$in": ["news", null]}}), "b,d"),
        (json!({"genre": {"$nin": ["news", null]}}), "a,c,e"),
        (json!({"genre": null}), "d"),
        (json!({"genre": {"$ne": null}}), "a,b,c,e"),
        (json!({"score": null}), "a,b,c,d,e"),
        (json!({"score": {"$ne": null}}), ""),
        (json!({"year": {"$gte": 2000}}), "b,e"),
        (json!({"year": {"$gte": "2000"}}), "c"),
        (json!({"year": {"$gt": 1999, "$lt": 2010}}), "b"),
        (json!({"year": {"$lte": 1999}}), "a"),
        (json!({"year": 1999.0}), "a"),
        (json!({"year": 1999, "genre": "doc"}), "a"),
        (json!({"nested.k": "v"}), "a"),
        (json!({"nested.k": {"$ne": "v"}}), "b,c,d,e"),
        (json!({"tags.0": "t1"}), "a"),
        (json!({"tags.-1": "t2"}), "a"),
        (json!({"flag": true}), "a"),
        (json!({"flag": 1}), ""),
        (json!({"genre": {"$lt": "doc"}}), "c"),
    ] {
        let q = VectorQuery {
            filter: Some(object(filter.clone())),
            ..top(10)
        };
        let found = index.query(&[1.0, 0.0, 0.0], &q).await.unwrap();
        let mut got: Vec<&str> = found.matches.iter().map(|m| m.id.as_str()).collect();
        got.sort_unstable();
        assert_eq!(got.join(","), want, "{filter}");
    }
    for filter in [
        json!({}),
        json!({"genre": {}}),
        json!({"genre": {"$eq": "a", "$ne": "b"}}),
        json!({"genre": {"$in": ["a"], "$gt": "b"}}),
        json!({"year": {"$gt": 1, "$gte": 2}}),
        json!({"year": {"$lt": 1, "$lte": 2}}),
        json!({"genre": {"$foo": 1}}),
        json!({"genre": {"plain": 1}}),
        json!({"$genre": 1}),
        json!({"a..b": 1}),
        json!({"a|b": 1}),
        json!({"genre": {"$in": "doc"}}),
        json!({"genre": {"$in": [["doc"]]}}),
        json!({"genre": {"$lt": true}}),
        json!({"genre": ["doc"]}),
        json!({"genre": {"$eq": {"a": 1}}}),
        json!({"genre": "x".repeat(2048)}),
    ] {
        let q = VectorQuery {
            filter: Some(object(filter.clone())),
            ..Default::default()
        };
        let e = index.query(&[1.0, 0.0, 0.0], &q).await.unwrap_err();
        assert_eq!(e.kind(), ErrorKind::Invalid, "{filter}");
    }
}

#[tokio::test]
async fn query_options() {
    let long = format!("{}é", "a".repeat(63));
    let (_runtime, index) = index(Binding {
        metadata_indexes: BTreeMap::from([
            ("genre".to_string(), "string".to_string()),
            ("nested.k".to_string(), "string".to_string()),
            ("long".to_string(), "string".to_string()),
            ("missing".to_string(), "number".to_string()),
        ]),
        ..vectorize()
    })
    .await;
    index
        .upsert(&[Vector::new("f", vec![0.0, 1.0, 1.0])
            .metadata(object(json!({"genre": "x", "long": long, "other": 1})))])
        .await
        .unwrap();
    let found = index
        .query(
            &[1.0, 0.0, 0.0],
            &VectorQuery {
                namespace: Some("y".into()),
                return_values: true,
                return_metadata: ReturnMetadata::All,
                ..top(2)
            },
        )
        .await
        .unwrap();
    assert_eq!(ids(&found), "c");
    let c = &found.matches[0];
    assert_eq!(c.namespace.as_deref(), Some("y"));
    assert_eq!(c.values.as_deref(), Some(&[0.0, 1.0, 0.0][..]));
    assert_eq!(
        c.metadata,
        Some(object(json!({"genre": "Doc", "year": "2001"})))
    );
    let indexed = VectorQuery {
        return_metadata: ReturnMetadata::Indexed,
        ..top(1)
    };
    let found = index.query(&[0.0, 1.0, 1.0], &indexed).await.unwrap();
    assert_eq!(
        found.matches[0].metadata,
        Some(object(json!({"genre": "x", "long": "a".repeat(63)})))
    );
    let found = index.query(&[1.0, 0.0, 0.0], &indexed).await.unwrap();
    assert_eq!(
        found.matches[0].metadata,
        Some(object(json!({"genre": "doc", "nested": {"k": "v"}})))
    );
    let all = VectorQuery {
        return_metadata: ReturnMetadata::All,
        ..top(1)
    };
    let found = index.query(&[0.0, 0.0, 1.0], &all).await.unwrap();
    assert_eq!(ids(&found), "d");
    assert!(found.matches[0].metadata.is_none());
    let found = index.query_by_id("c", &top(2)).await.unwrap();
    assert_eq!(ids(&found), "c,f");
    assert!((found.matches[0].score - 1.0).abs() < 1e-6);
    assert_eq!(
        index
            .query_by_id("zz", &VectorQuery::default())
            .await
            .unwrap()
            .count,
        0
    );
    assert_eq!(
        index
            .query(&[1.0, 0.0, 0.0], &VectorQuery::default())
            .await
            .unwrap()
            .count,
        5
    );
    assert_eq!(
        index
            .query(&[1.0, 0.0], &VectorQuery::default())
            .await
            .unwrap_err()
            .kind(),
        ErrorKind::Invalid
    );
}

#[tokio::test]
async fn writes_and_reads() {
    let (runtime, index) = index(vectorize()).await;
    let m = index
        .insert(&[
            Vector::new("a", vec![0.0, 0.0, 1.0]),
            Vector::new("g", vec![1.0, 1.0, 0.0]),
            Vector::new("g", vec![0.0, 1.0, 1.0]),
        ])
        .await
        .unwrap();
    assert_eq!(
        (m.mutation_id.as_str(), m.count, m.ids),
        ("2", 1, vec!["g".to_string()])
    );
    let m = index
        .upsert(&[
            Vector::new("a", vec![0.0, 0.0, 2.0]),
            Vector::new("h", vec![1.0, 1.0, 0.0]),
            Vector::new("h", vec![0.0, 1.0, 2.0]),
        ])
        .await
        .unwrap();
    assert_eq!(
        (m.mutation_id.as_str(), m.ids),
        ("3", vec!["a".to_string(), "h".to_string()])
    );
    assert_eq!(
        index.get_by_ids(["h", "zz", "a", "g", "h"]).await.unwrap(),
        vec![
            Vector::new("h", vec![0.0, 1.0, 2.0]),
            Vector::new("a", vec![0.0, 0.0, 2.0]),
            Vector::new("g", vec![1.0, 1.0, 0.0]),
        ]
    );
    let c = index.get_by_ids(["c"]).await.unwrap();
    assert_eq!(c[0].namespace.as_deref(), Some("y"));
    assert_eq!(
        c[0].metadata,
        Some(object(json!({"genre": "Doc", "year": "2001"})))
    );
    let m = index.delete_by_ids(["zz", "h", "g", "h"]).await.unwrap();
    assert_eq!(
        (m.mutation_id.as_str(), m.count, m.ids),
        ("4", 2, vec!["h".to_string(), "g".to_string()])
    );
    let info = index.describe().await.unwrap();
    let now = runtime
        .clock()
        .now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_millis();
    assert_eq!(
        (
            info.vector_count,
            info.processed_up_to_mutation,
            i128::from(info.processed_up_to_datetime)
        ),
        (5, 4, i128::try_from(now).unwrap())
    );
    for bad in [
        vec![Vector::new("x", vec![1.0, 2.0])],
        vec![
            Vector::new("x", vec![1.0, 2.0, 3.0]),
            Vector::new("y", vec![1.0, 2.0, 3.0, 4.0]),
        ],
    ] {
        assert_eq!(
            index.upsert(&bad).await.unwrap_err().kind(),
            ErrorKind::Invalid
        );
    }
}

#[tokio::test]
async fn dimensions() {
    let runtime = Runtime::start(Options {
        bindings: BTreeMap::from([
            ("open".to_string(), vectorize()),
            (
                "fixed".to_string(),
                Binding {
                    dimensions: Some(4),
                    metric: Some("euclidean".into()),
                    ..vectorize()
                },
            ),
        ]),
        clock: Some(clock()),
        ..Default::default()
    })
    .unwrap();
    let env = runtime.env().unwrap();
    let open = env.vectorize("open").unwrap();
    let q = VectorQuery::default();
    assert_eq!(open.query(&[1.0, 2.0], &q).await.unwrap().count, 0);
    assert!(open.get_by_ids(["a"]).await.unwrap().is_empty());
    assert_eq!(
        open.describe().await.unwrap(),
        VectorIndexInfo {
            metric: "cosine".into(),
            ..Default::default()
        }
    );
    let m = open.delete_by_ids(["a"]).await.unwrap();
    assert_eq!((m.mutation_id.as_str(), m.count), ("1", 0));
    assert_eq!(open.upsert(&[]).await.unwrap().mutation_id, "2");
    open.upsert(&[Vector::new("a", vec![1.0, 2.0])])
        .await
        .unwrap();
    assert_eq!(open.describe().await.unwrap().dimensions, 2);
    let fixed = env.vectorize("fixed").unwrap();
    let info = fixed.describe().await.unwrap();
    assert_eq!((info.dimensions, info.metric.as_str()), (4, "euclidean"));
    assert_eq!(
        fixed.query(&[1.0, 2.0, 3.0], &q).await.unwrap_err().kind(),
        ErrorKind::Invalid
    );
    assert_eq!(
        fixed
            .insert(&[Vector::new("a", vec![1.0, 2.0, 3.0])])
            .await
            .unwrap_err()
            .kind(),
        ErrorKind::Invalid
    );
    for bad in [
        Binding {
            metric: Some("manhattan".into()),
            ..vectorize()
        },
        Binding {
            dimensions: Some(1537),
            ..vectorize()
        },
        Binding {
            metadata_indexes: BTreeMap::from([("genre".to_string(), "date".to_string())]),
            ..vectorize()
        },
    ] {
        let started = Runtime::start(Options {
            bindings: BTreeMap::from([("v".to_string(), bad)]),
            ..Default::default()
        });
        assert!(started.is_err());
    }
}

#[tokio::test]
async fn persists() {
    let dir = temp_dir("vectorize");
    let options = |binding: Binding| Options {
        dir: Some(dir.clone()),
        bindings: BTreeMap::from([("vectors".to_string(), binding)]),
        clock: Some(clock()),
        ..Default::default()
    };
    let dot = Binding {
        metric: Some("dot-product".into()),
        ..vectorize()
    };
    let runtime = Runtime::start(options(dot.clone())).unwrap();
    let index = runtime.env().unwrap().vectorize("vectors").unwrap();
    index.upsert(&fixture()).await.unwrap();
    let listed: Json = serde_json::from_str(&runtime.bindings_json()).unwrap();
    assert_eq!(
        listed["vectors"],
        json!({"kind": "vectorize", "dimensions": null, "metric": "dot-product"})
    );
    runtime.close().unwrap();
    let runtime = Runtime::start(options(dot)).unwrap();
    let index = runtime.env().unwrap().vectorize("vectors").unwrap();
    let info = index.describe().await.unwrap();
    assert_eq!(
        (
            info.vector_count,
            info.dimensions,
            info.processed_up_to_mutation
        ),
        (5, 3, 1)
    );
    let found = index
        .query(
            &[1.0, 0.0, 0.0],
            &VectorQuery {
                return_metadata: ReturnMetadata::All,
                ..top(1)
            },
        )
        .await
        .unwrap();
    assert_eq!(ids(&found), "a");
    assert_eq!(
        found.matches[0].metadata.as_ref().unwrap()["year"],
        json!(1999)
    );
    runtime.close().unwrap();
    // The manifest cannot change the dimensions of an index that has some.
    let runtime = Runtime::start(options(Binding {
        dimensions: Some(5),
        ..vectorize()
    }))
    .unwrap();
    let index = runtime.env().unwrap().vectorize("vectors").unwrap();
    assert_eq!(
        index.describe().await.unwrap_err().kind(),
        ErrorKind::Invalid
    );
    runtime.close().unwrap();
    let _ = std::fs::remove_dir_all(&dir);
}

/// One raw call of the RPC: status, the x-opngw-error code and the body.
async fn call(url: &str, method: &str, path: &str, body: &str) -> (u16, String, Json) {
    let host = url.trim_start_matches("http://");
    let mut stream = tokio::net::TcpStream::connect(host).await.unwrap();
    let request = format!(
        "{method} {path} HTTP/1.1\r\nhost: {host}\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(request.as_bytes()).await.unwrap();
    let mut answer = Vec::new();
    stream.read_to_end(&mut answer).await.unwrap();
    let text = String::from_utf8_lossy(&answer);
    let (head, rest) = text.split_once("\r\n\r\n").unwrap_or((&text, ""));
    let status = head
        .split(' ')
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);
    let header = |name: &str| {
        head.lines()
            .find_map(|l| {
                let (k, v) = l.split_once(':')?;
                k.eq_ignore_ascii_case(name).then(|| v.trim().to_string())
            })
            .unwrap_or_default()
    };
    (
        status,
        header("x-opngw-error"),
        serde_json::from_str(rest).unwrap_or(Json::Null),
    )
}

#[tokio::test]
async fn rpc() {
    let (runtime, _index) = index(vectorize()).await;
    let url = runtime.url();
    let base = "/v1/vectorize/vectors/";
    let many: Vec<Json> = (0..1001)
        .map(|i| json!({"id": format!("v{i}"), "values": [1, 2, 3]}))
        .collect();
    let many = json!({ "vectors": many }).to_string();
    let many_ids = json!({ "ids": vec!["a"; 1001] }).to_string();
    for (name, body, status, code) in [
        ("upsert", many.as_str(), 413, "too_large"),
        ("get_by_ids", many_ids.as_str(), 413, "too_large"),
        ("delete_by_ids", many_ids.as_str(), 413, "too_large"),
        (
            "upsert",
            r#"{"vectors":[{"id":"a","values":[1,2,3],"extra":1}]}"#,
            400,
            "invalid",
        ),
        (
            "upsert",
            r#"{"vectors":[{"id":"a","values":[1,2,3],"metadata":[1]}]}"#,
            400,
            "invalid",
        ),
        (
            "upsert",
            r#"{"vectors":[{"id":"a","values":[1,"2",3]}]}"#,
            400,
            "invalid",
        ),
        (
            "upsert",
            r#"{"vectors":[{"id":"a","values":[1,2,1e39]}]}"#,
            400,
            "invalid",
        ),
        ("upsert", r#"{"vectors":{}}"#, 400, "invalid"),
        ("upsert", "nope", 400, "invalid"),
        (
            "query",
            r#"{"vector":[1,0,0],"topK":51,"returnValues":true}"#,
            400,
            "invalid",
        ),
        (
            "query",
            r#"{"vector":[1,0,0],"topK":51,"returnMetadata":true}"#,
            400,
            "invalid",
        ),
        ("query", r#"{"vector":[1,0,0],"topK":101}"#, 400, "invalid"),
        ("query", r#"{"vector":[1,0,0],"topK":0}"#, 400, "invalid"),
        ("query", r#"{"vector":[1,0,0],"topK":2.0}"#, 400, "invalid"),
        ("query", r#"{"vector":[1,0,0],"id":"a"}"#, 400, "invalid"),
        ("query", "{}", 400, "invalid"),
        ("query", r#"{"vector":[1,0,0],"other":1}"#, 400, "invalid"),
        ("nope", "{}", 404, "unknown_call"),
    ] {
        let (got, got_code, _) = call(url, "POST", &format!("{base}{name}"), body).await;
        assert_eq!(
            (got, got_code.as_str()),
            (status, code),
            "{name} {:.60}",
            body
        );
    }
    let (status, _, out) = call(
        url,
        "POST",
        &format!("{base}query"),
        r#"{"vector":[1,0,0],"topK":51,"returnMetadata":"indexed"}"#,
    )
    .await;
    assert_eq!((status, &out["count"]), (200, &json!(5)));
    let (_, _, out) = call(
        url,
        "POST",
        &format!("{base}query"),
        r#"{"vector":[1,0,0],"topK":1,"returnMetadata":true,"returnValues":true}"#,
    )
    .await;
    let m = &out["matches"][0];
    assert_eq!(
        (
            &m["metadata"]["genre"],
            m["values"].as_array().map(Vec::len),
            &m["namespace"]
        ),
        (&json!("doc"), Some(3), &json!("x"))
    );
    let (status, code, _) = call(url, "GET", &format!("{base}query"), "").await;
    assert_eq!((status, code.as_str()), (405, "method_not_allowed"));
    let (status, code, _) = call(url, "POST", "/v1/vectorize/vectors", "{}").await;
    assert_eq!((status, code.as_str()), (405, "method_not_allowed"));
}
