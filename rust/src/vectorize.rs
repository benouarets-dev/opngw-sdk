//! Vector indexes (kind `vectorize`) like Cloudflare Vectorize (opngw ADR-0126 §5–§8).
//!
//! Insert, upsert, query by vector or by id with namespaces and metadata filters, get and delete
//! by ids, describe. The bindings proxy keeps the vectors in pgvector in the environment's own
//! PostgreSQL instance; the SDK checks Vectorize's limits before it sends a call.
//!
//! ```no_run
//! # async fn demo(env: opngw::Env, embedding: Vec<f32>) -> opngw::Result<()> {
//! use opngw::vectorize::{ReturnMetadata, Vector, VectorQuery};
//!
//! let index = env.vectorize("docs")?;
//! let mut metadata = serde_json::Map::new();
//! metadata.insert("genre".into(), "doc".into());
//! index.upsert(&[Vector::new("a", embedding.clone()).metadata(metadata)]).await?;
//! let query = VectorQuery {
//!     top_k: Some(3),
//!     filter: Some(serde_json::json!({ "genre": "doc" }).as_object().cloned().unwrap_or_default()),
//!     return_metadata: ReturnMetadata::All,
//!     ..Default::default()
//! };
//! for m in index.query(&embedding, &query).await?.matches {
//!     println!("{} {}", m.id, m.score);
//! }
//! # Ok(()) }
//! ```

use std::fmt;
use std::sync::Arc;

use http::Method;
use serde_json::{Map, Value as Json, json};

use crate::env::{BindingConfig, Env};
use crate::error::{Error, Result};
use crate::rpc::{Call, decode_json, send_ok};
use crate::util;

/// Most vectors per insert or upsert.
const MAX_BATCH: usize = 1000;
/// Most ids per `get_by_ids` or `delete_by_ids`.
const MAX_IDS: usize = 1000;
/// Longest id and namespace, in bytes.
const MAX_ID: usize = 64;
/// Most values of a vector.
const MAX_DIMENSIONS: usize = 1536;
/// Largest metadata of a vector, as compact JSON.
const MAX_METADATA: usize = 10 << 10;
/// Most matches of a query.
const MAX_TOP_K: u32 = 100;
/// Most matches of a query with values or all metadata.
const MAX_TOP_K_WITH_DATA: u32 = 50;

/// A vector of an index: [`VectorizeIndex::insert`] and [`upsert`](VectorizeIndex::upsert) take
/// it, [`get_by_ids`](VectorizeIndex::get_by_ids) returns it.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Vector {
    /// 1–64 bytes.
    pub id: String,
    /// 1–1536 finite numbers, as many as the index's dimensions.
    pub values: Vec<f32>,
    /// At most 64 bytes; partitions the index.
    pub namespace: Option<String>,
    /// A JSON object of at most 10 KiB; queries filter on it.
    pub metadata: Option<Map<String, Json>>,
}

impl Vector {
    /// A vector with that id and those values.
    pub fn new(id: impl Into<String>, values: impl Into<Vec<f32>>) -> Self {
        Self {
            id: id.into(),
            values: values.into(),
            ..Self::default()
        }
    }

    /// The same in that namespace.
    pub fn namespace(mut self, namespace: impl Into<String>) -> Self {
        self.namespace = Some(namespace.into());
        self
    }

    /// The same with that metadata.
    pub fn metadata(mut self, metadata: Map<String, Json>) -> Self {
        self.metadata = Some(metadata);
        self
    }
}

/// What a query returns of each match's metadata.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum ReturnMetadata {
    /// No metadata (the default).
    #[default]
    None,
    /// The properties with a metadata index.
    Indexed,
    /// All metadata.
    All,
}

impl ReturnMetadata {
    fn name(self) -> &'static str {
        match self {
            Self::None => "none",
            Self::Indexed => "indexed",
            Self::All => "all",
        }
    }
}

/// The options of [`VectorizeIndex::query`] and [`query_by_id`](VectorizeIndex::query_by_id);
/// the default asks for the 5 best matches with ids and scores.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct VectorQuery {
    /// 1–100 (at most 50 with values or all metadata); `None` means 5.
    pub top_k: Option<u32>,
    /// Searches only that namespace.
    pub namespace: Option<String>,
    /// Returns each match's values.
    pub return_values: bool,
    /// Returns each match's metadata.
    pub return_metadata: ReturnMetadata,
    /// A Vectorize metadata filter: `{"genre": "doc"}`, `{"year": {"$gte": 2000}}`, `$eq`,
    /// `$ne`, `$in`, `$nin`, `$lt`, `$lte`, `$gt`, `$gte`; keys are dot paths and combine with
    /// AND.
    pub filter: Option<Map<String, Json>>,
}

/// One match of a query.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct VectorMatch {
    /// The vector's id.
    pub id: String,
    /// Vectorize's score: cosine similarity (higher is closer), Euclidean distance or the
    /// negative dot product (lower is closer); NaN where it is no number.
    pub score: f64,
    /// With `return_values`.
    pub values: Option<Vec<f32>>,
    /// The vector's namespace.
    pub namespace: Option<String>,
    /// With `return_metadata`, when the vector has metadata.
    pub metadata: Option<Map<String, Json>>,
}

/// What a query found, best first.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct VectorMatches {
    /// How many matches.
    pub count: usize,
    /// The matches, best first.
    pub matches: Vec<VectorMatch>,
}

/// What insert, upsert and `delete_by_ids` did.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct VectorMutation {
    /// The index's mutation counter after the call, as a decimal string.
    pub mutation_id: String,
    /// How many vectors were written or deleted (insert leaves existing ids out).
    pub count: usize,
    /// Their ids.
    pub ids: Vec<String>,
}

/// What [`VectorizeIndex::describe`] returns.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct VectorIndexInfo {
    /// 0 while neither the manifest nor a first write fixed them.
    pub dimensions: usize,
    /// `cosine`, `euclidean` or `dot-product`.
    pub metric: String,
    /// How many vectors the index holds.
    pub vector_count: u64,
    /// The time of the last mutation in Unix milliseconds (0 before any).
    pub processed_up_to_datetime: i64,
    /// The index's mutation counter.
    pub processed_up_to_mutation: i64,
}

/// A vector index binding (like a Cloudflare Vectorize binding). Its dimensions, metric and
/// metadata indexes are the manifest's; mutations are visible to the next query. Cheap to clone.
#[derive(Clone)]
pub struct VectorizeIndex {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for VectorizeIndex {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "VectorizeIndex({:?})", self.name)
    }
}

fn text(v: &Json, key: &str) -> Option<String> {
    v.get(key).and_then(Json::as_str).map(str::to_string)
}

#[allow(clippy::cast_possible_truncation)] // the index keeps 32-bit floats
fn floats(v: Option<&Json>) -> Option<Vec<f32>> {
    v.and_then(Json::as_array).map(|list| {
        list.iter()
            .filter_map(Json::as_f64)
            .map(|f| f as f32)
            .collect()
    })
}

/// Values as JSON numbers in their shortest 32-bit form (`0.1`, not `0.10000000149011612`).
fn wire_values(values: &[f32]) -> Json {
    Json::Array(
        values
            .iter()
            .map(|v| json!(v.to_string().parse::<f64>().unwrap_or(f64::from(*v))))
            .collect(),
    )
}

fn object(v: Option<&Json>) -> Option<Map<String, Json>> {
    v.and_then(Json::as_object).cloned()
}

fn mutation(v: &Json) -> VectorMutation {
    VectorMutation {
        mutation_id: text(v, "mutationId").unwrap_or_default(),
        count: v
            .get("count")
            .and_then(Json::as_u64)
            .and_then(|n| usize::try_from(n).ok())
            .unwrap_or_default(),
        ids: v
            .get("ids")
            .and_then(Json::as_array)
            .map(|l| {
                l.iter()
                    .filter_map(Json::as_str)
                    .map(str::to_string)
                    .collect()
            })
            .unwrap_or_default(),
    }
}

impl VectorizeIndex {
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

    fn b(&self) -> Option<&str> {
        Some(&self.name)
    }

    async fn call(&self, rest: &str, body: Option<Json>) -> Result<Json> {
        let url = format!(
            "{}/v1/vectorize/{}{rest}",
            self.env.base_url(self.b(), Some(&self.config))?,
            util::percent_encode(&self.name, &[])
        );
        let call = match &body {
            Some(body) => Call::new(Method::POST, url, self.b()).json(body),
            None => Call::new(Method::GET, url, self.b()),
        };
        let response = send_ok(self.env.transport(), call).await?;
        let answer: Json = decode_json(response, self.b()).await?;
        if !answer.is_object() {
            return Err(Error::unavailable(
                self.b(),
                "the answer is not the expected JSON object",
            ));
        }
        Ok(answer)
    }

    fn check_id(&self, id: &str, what: &str) -> Result<()> {
        if id.is_empty() || id.len() > MAX_ID {
            return Err(Error::invalid(
                self.b(),
                format!("{what} is 1–64 bytes of text"),
            ));
        }
        Ok(())
    }

    fn check_values(&self, values: &[f32], what: &str) -> Result<()> {
        if values.is_empty() || values.len() > MAX_DIMENSIONS {
            return Err(Error::invalid(
                self.b(),
                format!("{what}: 1–{MAX_DIMENSIONS} values"),
            ));
        }
        if values.iter().any(|v| !v.is_finite()) {
            return Err(Error::invalid(
                self.b(),
                format!("{what}: values are finite numbers"),
            ));
        }
        Ok(())
    }

    fn check_namespace(&self, namespace: Option<&str>, what: &str) -> Result<()> {
        if namespace.is_some_and(|n| n.len() > MAX_ID) {
            return Err(Error::invalid(
                self.b(),
                format!("{what} is text of at most 64 bytes"),
            ));
        }
        Ok(())
    }

    fn ids<I, S>(&self, ids: I) -> Result<Vec<String>>
    where
        I: IntoIterator<Item = S>,
        S: AsRef<str>,
    {
        let ids: Vec<String> = ids.into_iter().map(|s| s.as_ref().to_string()).collect();
        if ids.len() > MAX_IDS {
            return Err(Error::too_large(
                self.b(),
                format!("at most {MAX_IDS} ids per call"),
            ));
        }
        for id in &ids {
            self.check_id(id, "an id")?;
        }
        Ok(ids)
    }

    async fn write(&self, call: &str, vectors: &[Vector]) -> Result<VectorMutation> {
        if vectors.len() > MAX_BATCH {
            return Err(Error::too_large(
                self.b(),
                format!("at most {MAX_BATCH} vectors per call"),
            ));
        }
        let mut wire = Vec::with_capacity(vectors.len());
        for (i, v) in vectors.iter().enumerate() {
            let what = format!("vectors[{i}]");
            self.check_id(&v.id, &format!("{what}: id"))?;
            self.check_values(&v.values, &what)?;
            self.check_namespace(v.namespace.as_deref(), &format!("{what}: namespace"))?;
            let mut out = Map::new();
            out.insert("id".into(), json!(v.id));
            out.insert("values".into(), wire_values(&v.values));
            if let Some(n) = &v.namespace {
                out.insert("namespace".into(), json!(n));
            }
            if let Some(m) = &v.metadata {
                let metadata = Json::Object(m.clone());
                if metadata.to_string().len() > MAX_METADATA {
                    return Err(Error::invalid(
                        self.b(),
                        format!("{what}: metadata is at most 10 KiB"),
                    ));
                }
                out.insert("metadata".into(), metadata);
            }
            wire.push(Json::Object(out));
        }
        let answer = self
            .call(&format!("/{call}"), Some(json!({ "vectors": wire })))
            .await?;
        Ok(mutation(&answer))
    }

    /// Adds vectors; an id the index has already stays unchanged and is not in the answer's
    /// ids. `Invalid` for the limits or dimensions other than the index's, `TooLarge` for more
    /// than 1000 vectors.
    pub async fn insert(&self, vectors: &[Vector]) -> Result<VectorMutation> {
        self.write("insert", vectors).await
    }

    /// Adds vectors and replaces those with the same id in full (values, namespace and
    /// metadata).
    pub async fn upsert(&self, vectors: &[Vector]) -> Result<VectorMutation> {
        self.write("upsert", vectors).await
    }

    fn query_body(&self, q: &VectorQuery) -> Result<Map<String, Json>> {
        let with_data = q.return_values || q.return_metadata == ReturnMetadata::All;
        let most = if with_data {
            MAX_TOP_K_WITH_DATA
        } else {
            MAX_TOP_K
        };
        let mut body = Map::new();
        if let Some(k) = q.top_k {
            if !(1..=most).contains(&k) {
                let suffix = if with_data {
                    " with return_values or return_metadata All"
                } else {
                    ""
                };
                return Err(Error::invalid(
                    self.b(),
                    format!("top_k is 1–{most}{suffix}"),
                ));
            }
            body.insert("topK".into(), json!(k));
        }
        if let Some(n) = &q.namespace {
            self.check_namespace(Some(n), "namespace")?;
            body.insert("namespace".into(), json!(n));
        }
        if q.return_values {
            body.insert("returnValues".into(), json!(true));
        }
        if q.return_metadata != ReturnMetadata::None {
            body.insert("returnMetadata".into(), json!(q.return_metadata.name()));
        }
        if let Some(f) = &q.filter {
            body.insert("filter".into(), Json::Object(f.clone()));
        }
        Ok(body)
    }

    async fn run_query(&self, body: Map<String, Json>) -> Result<VectorMatches> {
        let answer = self.call("/query", Some(Json::Object(body))).await?;
        let matches: Vec<VectorMatch> = answer
            .get("matches")
            .and_then(Json::as_array)
            .map(|list| {
                list.iter()
                    .map(|m| VectorMatch {
                        id: text(m, "id").unwrap_or_default(),
                        score: m.get("score").and_then(Json::as_f64).unwrap_or(f64::NAN),
                        values: floats(m.get("values")),
                        namespace: text(m, "namespace"),
                        metadata: object(m.get("metadata")),
                    })
                    .collect()
            })
            .unwrap_or_default();
        Ok(VectorMatches {
            count: answer
                .get("count")
                .and_then(Json::as_u64)
                .and_then(|n| usize::try_from(n).ok())
                .unwrap_or(matches.len()),
            matches,
        })
    }

    /// The vectors closest to `vector`, best first: in `q.namespace` if set, among those whose
    /// metadata matches `q.filter`. `Invalid` for a vector of other dimensions than the index's
    /// or an invalid filter.
    pub async fn query(&self, vector: &[f32], q: &VectorQuery) -> Result<VectorMatches> {
        self.check_values(vector, "vector")?;
        let mut body = self.query_body(q)?;
        body.insert("vector".into(), wire_values(vector));
        self.run_query(body).await
    }

    /// Queries with the values of the vector with that id (Vectorize's `queryById`); an
    /// unknown id finds nothing.
    pub async fn query_by_id(&self, id: &str, q: &VectorQuery) -> Result<VectorMatches> {
        self.check_id(id, "id")?;
        let mut body = self.query_body(q)?;
        body.insert("id".into(), json!(id));
        self.run_query(body).await
    }

    /// The vectors with those ids (values, namespace and all metadata) in the order asked for;
    /// unknown ids are left out.
    pub async fn get_by_ids<I, S>(&self, ids: I) -> Result<Vec<Vector>>
    where
        I: IntoIterator<Item = S>,
        S: AsRef<str>,
    {
        let ids = self.ids(ids)?;
        let answer = self
            .call("/get_by_ids", Some(json!({ "ids": ids })))
            .await?;
        Ok(answer
            .get("vectors")
            .and_then(Json::as_array)
            .map(|list| {
                list.iter()
                    .map(|v| Vector {
                        id: text(v, "id").unwrap_or_default(),
                        values: floats(v.get("values")).unwrap_or_default(),
                        namespace: text(v, "namespace"),
                        metadata: object(v.get("metadata")),
                    })
                    .collect()
            })
            .unwrap_or_default())
    }

    /// Deletes the vectors with those ids; the answer names those that were there.
    pub async fn delete_by_ids<I, S>(&self, ids: I) -> Result<VectorMutation>
    where
        I: IntoIterator<Item = S>,
        S: AsRef<str>,
    {
        let ids = self.ids(ids)?;
        let answer = self
            .call("/delete_by_ids", Some(json!({ "ids": ids })))
            .await?;
        Ok(mutation(&answer))
    }

    /// The index's dimensions, metric, vector count and last mutation.
    pub async fn describe(&self) -> Result<VectorIndexInfo> {
        let answer = self.call("", None).await?;
        let int = |key: &str| answer.get(key).and_then(Json::as_i64).unwrap_or_default();
        Ok(VectorIndexInfo {
            dimensions: answer
                .get("dimensions")
                .and_then(Json::as_u64)
                .and_then(|n| usize::try_from(n).ok())
                .unwrap_or_default(),
            metric: text(&answer, "metric").unwrap_or_default(),
            vector_count: answer
                .get("vectorCount")
                .and_then(Json::as_u64)
                .unwrap_or_default(),
            processed_up_to_datetime: int("processedUpToDatetime"),
            processed_up_to_mutation: int("processedUpToMutation"),
        })
    }
}
