//! Analytics Engine datasets of the dev runtime (opngw ADR-0140): `POST
//! /v1/analytics_engine/{name}/write` with the proxy's checks; the rows are kept in the state
//! database, table `data_points` (the agent's schema), so a local query can read them. The SQL
//! API is not served.

use http::Method;
use http::request::Parts;
use rusqlite::params_from_iter;
use serde_json::Value as Json;

use super::runtime::{Binding, Bound, Runtime};
use super::server::{Answer, empty, method_not_allowed, unknown_call};
use super::{Fail, Res, invalid};
use crate::util;

/// The table of the data points, the same as the agent's.
pub(crate) const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS data_points (dataset TEXT NOT NULL, timestamp INTEGER NOT NULL, \
 index1 TEXT NOT NULL DEFAULT '', \
 blob1 TEXT NOT NULL DEFAULT '', blob2 TEXT NOT NULL DEFAULT '', blob3 TEXT NOT NULL DEFAULT '', \
 blob4 TEXT NOT NULL DEFAULT '', blob5 TEXT NOT NULL DEFAULT '', blob6 TEXT NOT NULL DEFAULT '', \
 blob7 TEXT NOT NULL DEFAULT '', blob8 TEXT NOT NULL DEFAULT '', blob9 TEXT NOT NULL DEFAULT '', \
 blob10 TEXT NOT NULL DEFAULT '', blob11 TEXT NOT NULL DEFAULT '', blob12 TEXT NOT NULL DEFAULT '', \
 blob13 TEXT NOT NULL DEFAULT '', blob14 TEXT NOT NULL DEFAULT '', blob15 TEXT NOT NULL DEFAULT '', \
 blob16 TEXT NOT NULL DEFAULT '', blob17 TEXT NOT NULL DEFAULT '', blob18 TEXT NOT NULL DEFAULT '', \
 blob19 TEXT NOT NULL DEFAULT '', blob20 TEXT NOT NULL DEFAULT '', \
 double1 REAL NOT NULL DEFAULT 0, double2 REAL NOT NULL DEFAULT 0, double3 REAL NOT NULL DEFAULT 0, \
 double4 REAL NOT NULL DEFAULT 0, double5 REAL NOT NULL DEFAULT 0, double6 REAL NOT NULL DEFAULT 0, \
 double7 REAL NOT NULL DEFAULT 0, double8 REAL NOT NULL DEFAULT 0, double9 REAL NOT NULL DEFAULT 0, \
 double10 REAL NOT NULL DEFAULT 0, double11 REAL NOT NULL DEFAULT 0, double12 REAL NOT NULL DEFAULT 0, \
 double13 REAL NOT NULL DEFAULT 0, double14 REAL NOT NULL DEFAULT 0, double15 REAL NOT NULL DEFAULT 0, \
 double16 REAL NOT NULL DEFAULT 0, double17 REAL NOT NULL DEFAULT 0, double18 REAL NOT NULL DEFAULT 0, \
 double19 REAL NOT NULL DEFAULT 0, double20 REAL NOT NULL DEFAULT 0);
CREATE INDEX IF NOT EXISTS data_points_time ON data_points (dataset, timestamp);
CREATE INDEX IF NOT EXISTS data_points_index ON data_points (dataset, index1, timestamp);
";

const MAX_BLOBS: usize = 20;
const MAX_DOUBLES: usize = 20;
const MAX_INDEXES: usize = 1;
const MAX_INDEX_BYTES: usize = 96;
const MAX_BLOB_BYTES: usize = 16_000;
const MAX_POINTS: usize = 250;
const MAX_REQUEST: usize = 8 << 20;

/// The dataset of a binding: its `dataset`, else its name.
pub(crate) fn dataset(name: &str, b: &Binding) -> String {
    b.dataset
        .clone()
        .filter(|d| !d.is_empty())
        .unwrap_or_else(|| name.to_owned())
}

/// A checked point: index, blobs and doubles as stored.
struct Point {
    index: String,
    blobs: Vec<String>,
    doubles: Vec<f64>,
}

/// A blob's or index's text and its size as written.
fn text(value: &Json, what: &str) -> Res<(String, usize)> {
    let wrong = || {
        invalid(format!(
            "writeDataPoint(): {what} is a string, {{\"base64\": …}} or null"
        ))
    };
    match value {
        Json::Null => Ok((String::new(), 0)),
        Json::String(s) => Ok((s.clone(), s.len())),
        Json::Object(map) => {
            let bytes = map
                .get("base64")
                .and_then(Json::as_str)
                .and_then(util::base64_decode)
                .ok_or_else(wrong)?;
            Ok((String::from_utf8_lossy(&bytes).into_owned(), bytes.len()))
        }
        _ => Err(wrong()),
    }
}

fn check(point: &Json) -> Res<Point> {
    if !point.is_object() {
        return Err(invalid("writeDataPoint(): a data point is an object"));
    }
    let list = |key: &str| -> Res<Vec<Json>> {
        match &point[key] {
            Json::Null => Ok(Vec::new()),
            Json::Array(a) => Ok(a.clone()),
            _ => Err(invalid(format!("writeDataPoint(): {key} is an array"))),
        }
    };
    let (blobs, doubles, indexes) = (list("blobs")?, list("doubles")?, list("indexes")?);
    if doubles.len() > MAX_DOUBLES {
        return Err(invalid(format!(
            "writeDataPoint(): Maximum of {MAX_DOUBLES} doubles supported."
        )));
    }
    if blobs.len() > MAX_BLOBS {
        return Err(invalid(format!(
            "writeDataPoint(): Maximum of {MAX_BLOBS} blobs supported."
        )));
    }
    if indexes.len() > MAX_INDEXES {
        return Err(invalid(format!(
            "writeDataPoint(): Maximum of {MAX_INDEXES} indexes supported."
        )));
    }
    let mut size = 0;
    let mut texts = Vec::with_capacity(blobs.len());
    for blob in &blobs {
        let (t, n) = text(blob, "a blob")?;
        size += n;
        texts.push(t);
    }
    if size > MAX_BLOB_BYTES {
        return Err(invalid(format!(
            "writeDataPoint(): Cumulative size of blobs exceeds {MAX_BLOB_BYTES} bytes)."
        )));
    }
    let index = match indexes.first() {
        Some(v) => {
            let (t, n) = text(v, "an index")?;
            if n > MAX_INDEX_BYTES {
                return Err(invalid(format!(
                    "writeDataPoint(): Size of indexes[0] exceeds {MAX_INDEX_BYTES} bytes)."
                )));
            }
            t
        }
        None => String::new(),
    };
    let doubles = doubles
        .iter()
        .map(|d| {
            d.as_f64()
                .filter(|f| f.is_finite())
                .ok_or_else(|| invalid("writeDataPoint(): doubles are finite numbers"))
        })
        .collect::<Res<Vec<_>>>()?;
    Ok(Point {
        index,
        blobs: texts,
        doubles,
    })
}

impl Runtime {
    pub(crate) fn serve_analytics_engine(
        &self,
        parts: &Parts,
        b: &Bound,
        tail: Option<&str>,
        body: &[u8],
    ) -> Res<Answer> {
        if tail != Some("write") {
            return Err(unknown_call());
        }
        if parts.method != Method::POST {
            return Err(method_not_allowed("POST"));
        }
        if body.len() > MAX_REQUEST {
            return Err(Fail::new(
                413,
                "too_large",
                "the request is larger than 8 MiB",
            ));
        }
        let shape = || invalid("the body is {\"data_points\": [...]}");
        let body: Json = serde_json::from_slice(body).map_err(|_| shape())?;
        let points = body["data_points"].as_array().ok_or_else(shape)?;
        if points.is_empty() || points.len() > MAX_POINTS {
            return Err(invalid(format!(
                "1 to {MAX_POINTS} data points per request"
            )));
        }
        let checked = points.iter().map(check).collect::<Res<Vec<_>>>()?;
        let dataset = dataset(&b.name, &b.config);
        let state = &self.0.state;
        let now = state.ms();
        let mut conn = state.db.lock()?;
        let tx = conn.transaction()?;
        for p in &checked {
            let mut columns = vec!["dataset".to_owned(), "timestamp".into(), "index1".into()];
            let mut values: Vec<rusqlite::types::Value> =
                vec![dataset.clone().into(), now.into(), p.index.clone().into()];
            for (i, blob) in p.blobs.iter().enumerate() {
                columns.push(format!("blob{}", i + 1));
                values.push(blob.clone().into());
            }
            for (i, double) in p.doubles.iter().enumerate() {
                columns.push(format!("double{}", i + 1));
                values.push((*double).into());
            }
            let marks = vec!["?"; columns.len()].join(", ");
            tx.execute(
                &format!(
                    "INSERT INTO data_points ({}) VALUES ({marks})",
                    columns.join(", ")
                ),
                params_from_iter(values),
            )?;
        }
        tx.commit()?;
        Ok(empty(204, Vec::new()))
    }
}
