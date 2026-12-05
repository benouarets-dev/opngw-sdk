//! The dev runtime's vector indexes (opngw ADR-0126 §5–§8), like Cloudflare Vectorize: the calls,
//! limits, scores and metadata filters of opngw's bindings proxy, with an exhaustive search over
//! the vectors kept in the state database (tables `vector_indexes` and `vectors`, the same in
//! every SDK's dev runtime).

use std::cmp::Ordering;
use std::collections::{BTreeMap, HashSet};

use http::Method;
use http::request::Parts;
use rusqlite::{OptionalExtension, params};
use serde_json::{Map, Number, Value as Json, json};

use super::runtime::{Binding, Bound, Runtime};
use super::server::{Answer, json_answer, method_not_allowed, unknown_call};
use super::state::State;
use super::{Fail, Res, invalid};

const MAX_DIMENSIONS: usize = 1536;
const MAX_BATCH: usize = 1000;
const MAX_IDS: usize = 1000;
const MAX_ID: usize = 64;
const MAX_METADATA: usize = 10 << 10;
const MAX_TOP_K: u64 = 100;
const MAX_TOP_K_WITH_DATA: u64 = 50;
const DEFAULT_TOP_K: u64 = 5;
const MAX_FILTER: usize = 2048;
const MAX_KEY: usize = 512;
const INDEXED_STRING: usize = 64;
const MAX_INDEXES: usize = 10;
const MAX_REQUEST: usize = 24 << 20;

/// Checks a vectorize binding's settings when the runtime starts.
pub(crate) fn check_binding(name: &str, b: &Binding) -> std::result::Result<(), String> {
    let metric = b.metric.as_deref().unwrap_or("cosine");
    if !matches!(metric, "cosine" | "euclidean" | "dot-product") {
        return Err(format!(
            "dev: binding {name}: metric is cosine, euclidean or dot-product, not {metric:?}"
        ));
    }
    if b.dimensions
        .is_some_and(|d| !(1..=MAX_DIMENSIONS).contains(&d))
    {
        return Err(format!(
            "dev: binding {name}: dimensions are 1–{MAX_DIMENSIONS}"
        ));
    }
    if b.metadata_indexes.len() > MAX_INDEXES {
        return Err(format!(
            "dev: binding {name}: at most {MAX_INDEXES} metadata indexes"
        ));
    }
    for (property, kind) in &b.metadata_indexes {
        if !valid_key(property) {
            return Err(format!(
                "dev: binding {name}: metadata index {property:?} is no valid property"
            ));
        }
        if !matches!(kind.as_str(), "string" | "number" | "boolean") {
            return Err(format!(
                "dev: binding {name}: metadata index {property} is string, number or boolean, not {kind:?}"
            ));
        }
    }
    Ok(())
}

fn metric_of(b: &Binding) -> &str {
    b.metric.as_deref().unwrap_or("cosine")
}

fn encode(values: &[f32]) -> Vec<u8> {
    values.iter().flat_map(|v| v.to_le_bytes()).collect()
}

fn decode(data: &[u8]) -> Vec<f32> {
    data.chunks_exact(4)
        .map(|c| f32::from_le_bytes([c[0], c[1], c[2], c[3]]))
        .collect()
}

/// A vector's values as the proxy answers them (32-bit floats as JSON numbers).
fn wide(values: &[f32]) -> Json {
    Json::Array(values.iter().map(|v| json!(f64::from(*v))).collect())
}

fn valid_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= MAX_ID
}

/// 1–1536 finite numbers, as 32-bit floats.
#[allow(clippy::cast_possible_truncation)] // the index keeps 32-bit floats
fn values(value: &Json) -> std::result::Result<Vec<f32>, String> {
    let list = value.as_array().ok_or("values are a list of numbers")?;
    if list.is_empty() || list.len() > MAX_DIMENSIONS {
        return Err(format!("1–{MAX_DIMENSIONS} values"));
    }
    list.iter()
        .map(|v| {
            v.as_f64()
                .map(|f| f as f32)
                .filter(|f| f.is_finite())
                .ok_or_else(|| "values are finite numbers".to_string())
        })
        .collect()
}

/// A vector to write.
struct Entry {
    id: String,
    namespace: Option<String>,
    values: Vec<f32>,
    metadata: Option<String>,
}

fn parse_vector(value: &Json) -> std::result::Result<Entry, String> {
    let object = value.as_object().ok_or("a vector is an object")?;
    for key in object.keys() {
        if !matches!(key.as_str(), "id" | "values" | "namespace" | "metadata") {
            return Err(format!("unknown field {key}"));
        }
    }
    let id = object
        .get("id")
        .and_then(Json::as_str)
        .filter(|id| valid_id(id))
        .ok_or("id is 1–64 bytes of text")?
        .to_string();
    let values = values(object.get("values").ok_or("values are missing")?)?;
    let namespace = match object.get("namespace") {
        None | Some(Json::Null) => None,
        Some(Json::String(n)) if n.len() <= MAX_ID => Some(n.clone()),
        Some(_) => return Err("namespace is text of at most 64 bytes".into()),
    };
    let metadata = match object.get("metadata") {
        None | Some(Json::Null) => None,
        Some(m @ Json::Object(_)) => {
            let text = m.to_string();
            if text.len() > MAX_METADATA {
                return Err("metadata is at most 10 KiB".into());
            }
            Some(text)
        }
        Some(_) => return Err("metadata is an object".into()),
    };
    Ok(Entry {
        id,
        namespace,
        values,
        metadata,
    })
}

fn ids(input: &Json) -> Res<Vec<String>> {
    let list = input
        .get("ids")
        .and_then(Json::as_array)
        .ok_or_else(|| invalid("ids is a list of ids"))?;
    if list.len() > MAX_IDS {
        return Err(Fail::new(
            413,
            "too_large",
            format!("at most {MAX_IDS} ids per call"),
        ));
    }
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for id in list {
        let id = id
            .as_str()
            .filter(|id| valid_id(id))
            .ok_or_else(|| invalid("an id is 1–64 bytes of text"))?;
        if seen.insert(id) {
            out.push(id.to_string());
        }
    }
    Ok(out)
}

// --- metadata filters (ADR-0126 §6, the proxy's filter_sql) ----------------------------------

fn valid_key(key: &str) -> bool {
    !key.is_empty()
        && key.len() <= MAX_KEY
        && !key.starts_with('$')
        && !key.contains(['"', '|'])
        && key.split('.').all(|part| !part.is_empty())
}

/// `metadata #> path`: object keys, and array positions (negative from the end).
fn lookup<'a>(metadata: Option<&'a Json>, path: &[String]) -> Option<&'a Json> {
    let mut v = metadata?;
    for part in path {
        v = match v {
            Json::Object(o) => o.get(part)?,
            Json::Array(a) => {
                let i: i64 = part.parse().ok()?;
                let len = i64::try_from(a.len()).ok()?;
                a.get(usize::try_from(if i < 0 { i + len } else { i }).ok()?)?
            }
            _ => return None,
        };
    }
    Some(v)
}

fn number_cmp(a: &Number, b: &Number) -> Option<Ordering> {
    if let (Some(x), Some(y)) = (a.as_i64(), b.as_i64()) {
        return Some(x.cmp(&y));
    }
    if let (Some(x), Some(y)) = (a.as_u64(), b.as_u64()) {
        return Some(x.cmp(&y));
    }
    a.as_f64()?.partial_cmp(&b.as_f64()?)
}

/// jsonb equality of a stored value and a filter's scalar (numbers by value).
fn json_eq(stored: &Json, want: &Json) -> bool {
    match (stored, want) {
        (Json::Number(s), Json::Number(w)) => number_cmp(s, w) == Some(Ordering::Equal),
        (Json::String(s), Json::String(w)) => s == w,
        (Json::Bool(s), Json::Bool(w)) => s == w,
        _ => false,
    }
}

fn scalar(v: &Json) -> bool {
    matches!(
        v,
        Json::String(_) | Json::Number(_) | Json::Bool(_) | Json::Null
    )
}

type Condition = Box<dyn Fn(Option<&Json>) -> bool>;

/// The conditions of a Vectorize filter, all of which must hold, or `400 invalid` as the proxy
/// answers it.
fn compile_filter(filter: &Map<String, Json>) -> Res<Vec<Condition>> {
    let mut out: Vec<Condition> = Vec::new();
    for (key, condition) in filter {
        if !valid_key(key) {
            return Err(invalid(format!(
                "filter key {key:?}: 1–512 characters, without \" or |, not starting with $"
            )));
        }
        let path: Vec<String> = key.split('.').map(str::to_string).collect();
        let ops: Vec<(String, Json)> = match condition {
            Json::Object(ops) => ops.iter().map(|(k, v)| (k.clone(), v.clone())).collect(),
            other => vec![("$eq".to_string(), other.clone())],
        };
        if ops.is_empty() {
            return Err(invalid(format!("filter key {key}: no operator")));
        }
        let count = |names: &[&str]| {
            ops.iter()
                .filter(|(k, _)| names.contains(&k.as_str()))
                .count()
        };
        let equality = count(&["$eq", "$ne", "$in", "$nin"]);
        let lower = count(&["$gt", "$gte"]);
        let upper = count(&["$lt", "$lte"]);
        if equality + lower + upper != ops.len() {
            return Err(invalid(format!(
                "filter key {key}: operators are $eq, $ne, $in, $nin, $lt, $lte, $gt and $gte"
            )));
        }
        if (equality > 0 && ops.len() > 1) || lower > 1 || upper > 1 {
            return Err(invalid(format!(
                "filter key {key}: one of $eq, $ne, $in, $nin, or a lower and/or an upper bound"
            )));
        }
        for (op, value) in ops {
            out.push(condition_of(key, path.clone(), &op, value)?);
        }
    }
    Ok(out)
}

fn condition_of(key: &str, path: Vec<String>, op: &str, value: Json) -> Res<Condition> {
    match op {
        "$eq" | "$ne" => {
            if !scalar(&value) {
                return Err(invalid(format!(
                    "filter key {key}: {op} takes a string, number, boolean or null"
                )));
            }
            let negate = op == "$ne";
            Ok(Box::new(move |m: Option<&Json>| {
                let v = lookup(m, &path);
                let eq = if value.is_null() {
                    v.is_none_or(Json::is_null)
                } else {
                    v.is_some_and(|v| json_eq(v, &value))
                };
                eq != negate
            }))
        }
        "$in" | "$nin" => {
            let list = value
                .as_array()
                .filter(|l| l.iter().all(scalar))
                .ok_or_else(|| {
                    invalid(format!(
                        "filter key {key}: {op} takes a list of strings, numbers, booleans or null"
                    ))
                })?;
            let nulls = list.iter().any(Json::is_null);
            let listed: Vec<Json> = list.iter().filter(|x| !x.is_null()).cloned().collect();
            let negate = op == "$nin";
            Ok(Box::new(move |m: Option<&Json>| {
                let v = lookup(m, &path);
                let contained = (nulls && v.is_none_or(Json::is_null))
                    || v.is_some_and(|v| listed.iter().any(|x| json_eq(v, x)));
                contained != negate
            }))
        }
        _ => {
            let holds: fn(Ordering) -> bool = match op {
                "$lt" => Ordering::is_lt,
                "$lte" => Ordering::is_le,
                "$gt" => Ordering::is_gt,
                _ => Ordering::is_ge,
            };
            match value {
                Json::Number(bound) => Ok(Box::new(move |m: Option<&Json>| {
                    matches!(lookup(m, &path), Some(Json::Number(n))
                        if number_cmp(n, &bound).is_some_and(holds))
                })),
                // Rust compares strings by bytes, as COLLATE "C".
                Json::String(bound) => Ok(Box::new(
                    move |m: Option<&Json>| matches!(lookup(m, &path), Some(Json::String(s)) if holds(s.as_str().cmp(bound.as_str()))),
                )),
                _ => Err(invalid(format!(
                    "filter key {key}: {op} takes a string or a number"
                ))),
            }
        }
    }
}

/// The indexed properties of `metadata`, strings cut to their first 64 bytes on a character
/// boundary (`returnMetadata: "indexed"`).
fn indexed(metadata: &Json, indexes: &BTreeMap<String, String>) -> Json {
    let mut out = Json::Object(Map::new());
    for property in indexes.keys() {
        let path: Vec<&str> = property.split('.').collect();
        let mut found = Some(metadata);
        for part in &path {
            found = found.and_then(|v| v.get(part));
        }
        let Some(value) = found else { continue };
        let value = match value {
            Json::String(s) if s.len() > INDEXED_STRING => {
                let mut end = INDEXED_STRING;
                while !s.is_char_boundary(end) {
                    end -= 1;
                }
                Json::from(&s[..end])
            }
            other => other.clone(),
        };
        let mut target = &mut out;
        for (i, part) in path.iter().enumerate() {
            let Some(object) = target.as_object_mut() else {
                break;
            };
            if i + 1 == path.len() {
                object.insert((*part).to_string(), value.clone());
                break;
            }
            target = object
                .entry((*part).to_string())
                .or_insert_with(|| Json::Object(Map::new()));
        }
    }
    out
}

// --- scores ------------------------------------------------------------------------------------

/// pgvector's operator for the metric: cosine distance, L2 distance, negative inner product
/// (lower is closer); NaN for a cosine with a zero vector.
fn distance(metric: &str, a: &[f32], b: &[f32]) -> f64 {
    let (mut dot, mut na, mut nb, mut l2) = (0.0_f64, 0.0_f64, 0.0_f64, 0.0_f64);
    for (x, y) in a.iter().zip(b) {
        let (x, y) = (f64::from(*x), f64::from(*y));
        dot += x * y;
        na += x * x;
        nb += y * y;
        l2 += (x - y) * (x - y);
    }
    match metric {
        "euclidean" => l2.sqrt(),
        "dot-product" => -dot,
        _ => 1.0 - (dot / (na * nb).sqrt()).clamp(-1.0, 1.0),
    }
}

/// Vectorize's score of a distance; null when it is no number.
fn score(metric: &str, distance: f64) -> Json {
    let score = if metric == "cosine" {
        1.0 - distance
    } else {
        distance
    };
    if score.is_finite() {
        json!(score)
    } else {
        Json::Null
    }
}

// --- the calls ---------------------------------------------------------------------------------

struct QueryOptions {
    top_k: usize,
    namespace: Option<String>,
    values: bool,
    /// none, indexed or all
    metadata: &'static str,
    filter: Option<Map<String, Json>>,
}

fn query_options(object: &Map<String, Json>) -> Res<QueryOptions> {
    for key in object.keys() {
        if !matches!(
            key.as_str(),
            "vector" | "id" | "topK" | "namespace" | "returnValues" | "returnMetadata" | "filter"
        ) {
            return Err(invalid(format!("unknown field {key}")));
        }
    }
    let values = match object.get("returnValues") {
        None | Some(Json::Null) => false,
        Some(Json::Bool(b)) => *b,
        Some(_) => return Err(invalid("returnValues is true or false")),
    };
    let metadata = match object.get("returnMetadata") {
        None | Some(Json::Null | Json::Bool(false)) => "none",
        Some(Json::Bool(true)) => "all",
        Some(Json::String(s)) => match s.as_str() {
            "none" => "none",
            "indexed" => "indexed",
            "all" => "all",
            _ => return Err(invalid("returnMetadata is none, indexed or all")),
        },
        Some(_) => return Err(invalid("returnMetadata is none, indexed or all")),
    };
    let with_data = values || metadata == "all";
    let most = if with_data {
        MAX_TOP_K_WITH_DATA
    } else {
        MAX_TOP_K
    };
    let top_k = match object.get("topK") {
        None | Some(Json::Null) => DEFAULT_TOP_K,
        Some(v) => v
            .as_u64()
            .filter(|k| (1..=most).contains(k))
            .ok_or_else(|| {
                invalid(format!(
                    "topK is 1–{most}{}",
                    if with_data {
                        " with returnValues or returnMetadata: all"
                    } else {
                        ""
                    }
                ))
            })?,
    };
    let namespace = match object.get("namespace") {
        None | Some(Json::Null) => None,
        Some(Json::String(n)) if n.len() <= MAX_ID => Some(n.clone()),
        Some(_) => return Err(invalid("namespace is text of at most 64 bytes")),
    };
    let filter = match object.get("filter") {
        None | Some(Json::Null) => None,
        Some(Json::Object(f)) => {
            if f.is_empty() || Json::Object(f.clone()).to_string().len() >= MAX_FILTER {
                return Err(invalid("a filter is non-empty and under 2048 bytes"));
            }
            Some(f.clone())
        }
        Some(_) => return Err(invalid("filter is an object")),
    };
    Ok(QueryOptions {
        top_k: usize::try_from(top_k).unwrap_or(usize::MAX),
        namespace,
        values,
        metadata,
        filter,
    })
}

impl State {
    /// The index's dimensions (`None` while none are fixed), fixing them to `first` when
    /// neither the state nor the binding has any.
    fn vector_ensure(
        conn: &rusqlite::Connection,
        name: &str,
        b: &Binding,
        first: Option<usize>,
    ) -> Res<Option<usize>> {
        let stored: Option<i64> = conn
            .query_row(
                "SELECT dimensions FROM vector_indexes WHERE name = ?",
                [name],
                |r| r.get(0),
            )
            .optional()?
            .flatten();
        let stored = stored.and_then(|d| usize::try_from(d).ok());
        let dimensions = match (stored, b.dimensions) {
            (Some(s), Some(w)) if s != w => {
                return Err(invalid(format!(
                    "the index {name} stores {s} dimensions, its manifest asks for {w}; an index's dimensions do not change"
                )));
            }
            (Some(d), _) | (None, Some(d)) => Some(d),
            (None, None) => first,
        };
        conn.execute(
            "INSERT INTO vector_indexes (name, dimensions) VALUES (?, ?) ON CONFLICT (name) \
             DO UPDATE SET dimensions = coalesce(vector_indexes.dimensions, excluded.dimensions)",
            params![name, dimensions.and_then(|d| i64::try_from(d).ok())],
        )?;
        Ok(dimensions)
    }

    fn vector_mutation(&self, conn: &rusqlite::Connection, name: &str) -> Res<i64> {
        conn.execute(
            "UPDATE vector_indexes SET mutation = mutation + 1, processed_at = ? WHERE name = ?",
            params![self.ms(), name],
        )?;
        Ok(conn.query_row(
            "SELECT mutation FROM vector_indexes WHERE name = ?",
            [name],
            |r| r.get(0),
        )?)
    }

    pub(crate) fn vector_write(
        &self,
        name: &str,
        b: &Binding,
        input: &Json,
        upsert: bool,
    ) -> Res<Json> {
        let list = input
            .get("vectors")
            .and_then(Json::as_array)
            .ok_or_else(|| invalid("vectors is a list of vectors"))?;
        if list.len() > MAX_BATCH {
            return Err(Fail::new(
                413,
                "too_large",
                format!("at most {MAX_BATCH} vectors per call"),
            ));
        }
        let mut parsed = Vec::with_capacity(list.len());
        for (i, v) in list.iter().enumerate() {
            parsed.push(parse_vector(v).map_err(|e| invalid(format!("vectors[{i}]: {e}")))?);
        }
        // One per id: an insert keeps the first, an upsert the last (at the place of the last).
        let mut seen = HashSet::new();
        if upsert {
            parsed.reverse();
        }
        parsed.retain(|v| seen.insert(v.id.clone()));
        if upsert {
            parsed.reverse();
        }
        let first = parsed.first().map(|v| v.values.len());
        if let Some(other) = first.and_then(|f| parsed.iter().find(|v| v.values.len() != f)) {
            return Err(invalid(format!(
                "vector {} has {} dimensions, the others {}",
                other.id,
                other.values.len(),
                first.unwrap_or_default()
            )));
        }
        let mut conn = self.db.lock()?;
        let tx = conn.transaction()?;
        let dimensions = Self::vector_ensure(&tx, name, b, first)?;
        if let (Some(d), Some(first)) = (dimensions, first) {
            if d != first {
                return Err(invalid(format!(
                    "the index has {d} dimensions, the vectors {first}"
                )));
            }
        }
        let conflict = if upsert {
            "DO UPDATE SET namespace = excluded.namespace, vector = excluded.vector, \
             metadata = excluded.metadata"
        } else {
            "DO NOTHING"
        };
        let mut written = Vec::new();
        for v in &parsed {
            let n = tx.execute(
                &format!(
                    "INSERT INTO vectors (vector_index, id, namespace, vector, metadata) \
                     VALUES (?, ?, ?, ?, ?) ON CONFLICT (vector_index, id) {conflict}"
                ),
                params![name, v.id, v.namespace, encode(&v.values), v.metadata],
            )?;
            if n > 0 {
                written.push(v.id.clone());
            }
        }
        let mutation = self.vector_mutation(&tx, name)?;
        tx.commit()?;
        Ok(json!({ "mutationId": mutation.to_string(), "count": written.len(), "ids": written }))
    }

    pub(crate) fn vector_query(&self, name: &str, b: &Binding, input: &Json) -> Res<Json> {
        let object = input
            .as_object()
            .ok_or_else(|| invalid("the query is an object"))?;
        let options = query_options(object)?;
        let vector = match (object.get("vector"), object.get("id")) {
            (Some(v), None) => Some(values(v).map_err(|e| invalid(format!("vector: {e}")))?),
            (None, Some(id)) => {
                id.as_str()
                    .filter(|id| valid_id(id))
                    .ok_or_else(|| invalid("id is 1–64 bytes of text"))?;
                None
            }
            _ => return Err(invalid("give vector or id")),
        };
        let empty = json!({ "count": 0, "matches": [] });
        let conn = self.db.lock()?;
        let Some(dimensions) = Self::vector_ensure(&conn, name, b, None)? else {
            return Ok(empty);
        };
        let vector = match vector {
            Some(v) => {
                if v.len() != dimensions {
                    return Err(invalid(format!(
                        "the index has {dimensions} dimensions, the query vector {}",
                        v.len()
                    )));
                }
                v
            }
            None => {
                let id = object.get("id").and_then(Json::as_str).unwrap_or_default();
                let found: Option<Vec<u8>> = conn
                    .query_row(
                        "SELECT vector FROM vectors WHERE vector_index = ? AND id = ?",
                        params![name, id],
                        |r| r.get(0),
                    )
                    .optional()?;
                let Some(found) = found else {
                    return Ok(empty);
                };
                decode(&found)
            }
        };
        let conditions = match &options.filter {
            Some(f) => compile_filter(f)?,
            None => Vec::new(),
        };
        let metric = metric_of(b);
        let mut statement = conn.prepare(
            "SELECT id, namespace, vector, metadata FROM vectors WHERE vector_index = ?1 \
             AND (?2 IS NULL OR namespace = ?2)",
        )?;
        let rows = statement.query_map(params![name, options.namespace], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, Option<String>>(1)?,
                r.get::<_, Vec<u8>>(2)?,
                r.get::<_, Option<String>>(3)?,
            ))
        })?;
        let mut found = Vec::new();
        for row in rows {
            let (id, namespace, data, text) = row?;
            let metadata: Option<Json> = text.and_then(|t| serde_json::from_str(&t).ok());
            if !conditions.iter().all(|c| c(metadata.as_ref())) {
                continue;
            }
            let stored = decode(&data);
            if stored.len() != vector.len() {
                continue;
            }
            let d = distance(metric, &stored, &vector);
            found.push((d, id, namespace, stored, metadata));
        }
        found.sort_by(|a, b| match (a.0.is_nan(), b.0.is_nan()) {
            (false, false) => a.0.total_cmp(&b.0).then_with(|| a.1.cmp(&b.1)),
            (x, y) => x.cmp(&y).then_with(|| a.1.cmp(&b.1)),
        });
        found.truncate(options.top_k);
        let matches: Vec<Json> = found
            .into_iter()
            .map(|(d, id, namespace, stored, metadata)| {
                let mut m = Map::new();
                m.insert("id".into(), json!(id));
                m.insert("score".into(), score(metric, d));
                if options.values {
                    m.insert("values".into(), wide(&stored));
                }
                if let Some(n) = namespace {
                    m.insert("namespace".into(), json!(n));
                }
                if let Some(metadata) = metadata.filter(|_| options.metadata != "none") {
                    let metadata = if options.metadata == "indexed" {
                        indexed(&metadata, &b.metadata_indexes)
                    } else {
                        metadata
                    };
                    m.insert("metadata".into(), metadata);
                }
                Json::Object(m)
            })
            .collect();
        Ok(json!({ "count": matches.len(), "matches": matches }))
    }

    pub(crate) fn vector_get(&self, name: &str, b: &Binding, input: &Json) -> Res<Json> {
        let ids = ids(input)?;
        let conn = self.db.lock()?;
        if Self::vector_ensure(&conn, name, b, None)?.is_none() {
            return Ok(json!({ "vectors": [] }));
        }
        let mut vectors = Vec::new();
        for id in ids {
            let row: Option<(Option<String>, Vec<u8>, Option<String>)> = conn
                .query_row(
                    "SELECT namespace, vector, metadata FROM vectors WHERE vector_index = ? AND id = ?",
                    params![name, id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                )
                .optional()?;
            let Some((namespace, data, metadata)) = row else {
                continue;
            };
            let mut v = Map::new();
            v.insert("id".into(), json!(id));
            v.insert("values".into(), wide(&decode(&data)));
            if let Some(n) = namespace {
                v.insert("namespace".into(), json!(n));
            }
            if let Some(m) = metadata.and_then(|t| serde_json::from_str::<Json>(&t).ok()) {
                v.insert("metadata".into(), m);
            }
            vectors.push(Json::Object(v));
        }
        Ok(json!({ "vectors": vectors }))
    }

    pub(crate) fn vector_delete(&self, name: &str, b: &Binding, input: &Json) -> Res<Json> {
        let ids = ids(input)?;
        let mut conn = self.db.lock()?;
        let tx = conn.transaction()?;
        Self::vector_ensure(&tx, name, b, None)?;
        let mut deleted = Vec::new();
        for id in ids {
            if tx.execute(
                "DELETE FROM vectors WHERE vector_index = ? AND id = ?",
                params![name, id],
            )? > 0
            {
                deleted.push(id);
            }
        }
        let mutation = self.vector_mutation(&tx, name)?;
        tx.commit()?;
        Ok(json!({ "mutationId": mutation.to_string(), "count": deleted.len(), "ids": deleted }))
    }

    pub(crate) fn vector_describe(&self, name: &str, b: &Binding) -> Res<Json> {
        let conn = self.db.lock()?;
        let dimensions = Self::vector_ensure(&conn, name, b, None)?;
        let (mutation, at): (i64, Option<i64>) = conn.query_row(
            "SELECT mutation, processed_at FROM vector_indexes WHERE name = ?",
            [name],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        let count: i64 = conn.query_row(
            "SELECT count(*) FROM vectors WHERE vector_index = ?",
            [name],
            |r| r.get(0),
        )?;
        Ok(json!({
            "dimensions": dimensions.unwrap_or(0),
            "metric": metric_of(b),
            "vectorCount": count,
            "processedUpToDatetime": at.unwrap_or(0),
            "processedUpToMutation": mutation,
        }))
    }
}

impl Runtime {
    pub(crate) fn serve_vectorize(
        &self,
        parts: &Parts,
        b: &Bound,
        tail: Option<&str>,
        body: &[u8],
    ) -> Res<Answer> {
        let call = tail.unwrap_or_default();
        match call {
            "" => {
                if parts.method != Method::GET {
                    return Err(method_not_allowed("GET"));
                }
            }
            "insert" | "upsert" | "query" | "get_by_ids" | "delete_by_ids" => {
                if parts.method != Method::POST {
                    return Err(method_not_allowed("POST"));
                }
            }
            _ => return Err(unknown_call()),
        }
        let input = if call.is_empty() {
            Json::Null
        } else {
            if body.len() > MAX_REQUEST {
                return Err(Fail::new(413, "too_large", "the request is too large"));
            }
            serde_json::from_slice::<Json>(body)
                .map_err(|e| invalid(format!("the body is no JSON: {e}")))?
        };
        let state = &self.0.state;
        let answer = match call {
            "" => state.vector_describe(&b.name, &b.config)?,
            "insert" => state.vector_write(&b.name, &b.config, &input, false)?,
            "upsert" => state.vector_write(&b.name, &b.config, &input, true)?,
            "query" => state.vector_query(&b.name, &b.config, &input)?,
            "get_by_ids" => state.vector_get(&b.name, &b.config, &input)?,
            _ => state.vector_delete(&b.name, &b.config, &input)?,
        };
        Ok(json_answer(200, &answer))
    }
}
