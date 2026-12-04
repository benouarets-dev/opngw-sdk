//! Buckets: every version of every object, conditions, ranges and metadata.

use std::collections::BTreeMap;

use http::HeaderMap;
use rusqlite::{OptionalExtension, Row, params};
use serde_json::{Value as Json, json};

use super::state::State;
use super::{Fail, Res, etag_of, invalid, random_id};
use crate::util;

/// The object headers stored with an object and returned as they were.
pub(crate) const HTTP_METADATA_HEADERS: [&str; 5] = [
    "content-type",
    "content-language",
    "content-disposition",
    "content-encoding",
    "cache-control",
];

/// One version of an object (or a delete marker).
pub(crate) struct Obj {
    pub key: String,
    pub version: Option<String>,
    pub latest: bool,
    pub marker: bool,
    pub body: Vec<u8>,
    pub size: i64,
    pub etag: String,
    pub uploaded: i64,
    pub http: BTreeMap<String, String>,
    pub custom: BTreeMap<String, String>,
}

impl Obj {
    pub fn version_id(&self) -> &str {
        self.version.as_deref().unwrap_or("null")
    }

    fn of(row: &Row<'_>) -> rusqlite::Result<Self> {
        let http: String = row.get(9)?;
        let custom: String = row.get(10)?;
        Ok(Self {
            key: row.get(1)?,
            version: row.get(2)?,
            latest: row.get::<_, i64>(3)? == 1,
            marker: row.get::<_, i64>(4)? == 1,
            body: row.get::<_, Option<Vec<u8>>>(5)?.unwrap_or_default(),
            size: row.get(6)?,
            etag: row.get(7)?,
            uploaded: row.get(8)?,
            http: serde_json::from_str(&http).unwrap_or_default(),
            custom: serde_json::from_str(&custom).unwrap_or_default(),
        })
    }
}

const COLUMNS: &str = "seq, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata, custom_metadata";

/// The conditional headers of a call.
#[derive(Default)]
pub(crate) struct Conditions {
    if_match: String,
    if_none_match: String,
    if_unmodified_since: String,
    if_modified_since: String,
}

impl Conditions {
    pub fn of(headers: &HeaderMap) -> Self {
        let h = |n: &str| {
            headers
                .get(n)
                .and_then(|v| v.to_str().ok())
                .unwrap_or_default()
                .to_string()
        };
        Self {
            if_match: h("if-match"),
            if_none_match: h("if-none-match"),
            if_unmodified_since: h("if-unmodified-since"),
            if_modified_since: h("if-modified-since"),
        }
    }

    fn is_empty(&self) -> bool {
        self.if_match.is_empty()
            && self.if_none_match.is_empty()
            && self.if_unmodified_since.is_empty()
            && self.if_modified_since.is_empty()
    }

    /// Checks the conditions like the bindings proxy (RFC 9110's order; dates to the second, a
    /// date condition needs an object): 0 when they hold, else 412, or 304 on a read.
    fn evaluate(&self, current: Option<&Obj>, write: bool) -> Res<u16> {
        let unmodified = http_seconds(&self.if_unmodified_since, "if-unmodified-since")?;
        let modified = http_seconds(&self.if_modified_since, "if-modified-since")?;
        let uploaded = current.map_or(0, |o| o.uploaded.div_euclid(1000));
        if !self.if_match.is_empty() {
            if !current.is_some_and(|o| etag_listed(&self.if_match, &o.etag)) {
                return Ok(412);
            }
        } else if let Some(u) = unmodified {
            if current.is_none() || uploaded > u {
                return Ok(412);
            }
        }
        let not_modified = if write { 412 } else { 304 };
        if !self.if_none_match.is_empty() {
            if current.is_some_and(|o| etag_listed(&self.if_none_match, &o.etag)) {
                return Ok(not_modified);
            }
        } else if let Some(m) = modified {
            if current.is_none() || uploaded <= m {
                return Ok(not_modified);
            }
        }
        Ok(0)
    }
}

fn etag_listed(list: &str, etag: &str) -> bool {
    list.split(',')
        .map(str::trim)
        .any(|t| t == "*" || t.strip_prefix("W/").unwrap_or(t).trim_matches('"') == etag)
}

fn http_seconds(value: &str, name: &str) -> Res<Option<i64>> {
    if value.is_empty() {
        return Ok(None);
    }
    match util::parse_http_date(value) {
        Some(t) if value.trim().ends_with("GMT") => Ok(Some(util::unix_secs(t))),
        _ => Err(invalid(format!(
            "{name} is an HTTP date (Sun, 06 Nov 1994 08:49:37 GMT)"
        ))),
    }
}

/// Reads `bytes=a-b`, `bytes=a-` or `bytes=-n` against a size; `None` when it cannot be
/// satisfied.
fn parse_range(header: &str, size: i64) -> Option<(i64, i64)> {
    let spec = header.trim().strip_prefix("bytes=")?;
    let (a, b) = spec.split_once('-')?;
    let digits = |s: &str| s.bytes().all(|c| c.is_ascii_digit());
    if !digits(a) || !digits(b) || (a.is_empty() && b.is_empty()) {
        return None;
    }
    let num = |s: &str| s.parse::<i64>().unwrap_or(i64::MAX);
    let (start, end) = if a.is_empty() {
        ((size - num(b)).max(0), size - 1)
    } else {
        let end = if b.is_empty() {
            size - 1
        } else {
            num(b).min(size - 1)
        };
        (num(a), end)
    };
    if start >= size || end < start {
        return None;
    }
    Some((start, end))
}

pub(crate) fn http_date(ms: i64) -> String {
    util::http_date(util::from_unix_millis(ms))
}

fn iso_date(ms: i64) -> String {
    util::iso_millis(util::from_unix_millis(ms))
}

/// What a GET or HEAD answers.
pub(crate) struct GetResult {
    pub object: Obj,
    pub range: Option<(i64, i64)>,
    pub versioned: bool,
}

/// The newest remaining version becomes current.
const RELATEST: &str = "UPDATE objects SET latest = (seq = (SELECT max(seq) FROM objects WHERE bucket = ?1 AND key = ?2)) WHERE bucket = ?1 AND key = ?2";

impl State {
    /// The object's latest version; `None` when there is none or it is a delete marker.
    fn current(conn: &rusqlite::Connection, bucket: &str, key: &str) -> Res<Option<Obj>> {
        let o = conn
            .query_row(
                &format!(
                    "SELECT {COLUMNS} FROM objects WHERE bucket = ? AND key = ? AND latest = 1"
                ),
                params![bucket, key],
                Obj::of,
            )
            .optional()?;
        Ok(o.filter(|o| !o.marker))
    }

    /// One version by its id (`null` is the version of an unversioned write).
    fn version(conn: &rusqlite::Connection, bucket: &str, key: &str, id: &str) -> Res<Option<Obj>> {
        let o = if id == "null" {
            conn.query_row(
                &format!("SELECT {COLUMNS} FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL"),
                params![bucket, key],
                Obj::of,
            )
        } else {
            conn.query_row(
                &format!(
                    "SELECT {COLUMNS} FROM objects WHERE bucket = ? AND key = ? AND version_id = ?"
                ),
                params![bucket, key, id],
                Obj::of,
            )
        };
        Ok(o.optional()?)
    }

    pub fn bucket_get(
        &self,
        bucket: &str,
        key: &str,
        version_id: Option<&str>,
        range: Option<&str>,
        conditions: &Conditions,
        versioned: bool,
    ) -> Res<GetResult> {
        let conn = self.db.lock()?;
        let o = match version_id {
            Some(id) => {
                let o = Self::version(&conn, bucket, key, id)?;
                if o.as_ref().is_some_and(|o| o.marker) {
                    return Err(Fail::new(
                        404,
                        "object_not_found",
                        format!("version {id} of {key} is a delete marker"),
                    )
                    .header("x-opngw-delete-marker", "true")
                    .header("x-opngw-version-id", id));
                }
                o
            }
            None => Self::current(&conn, bucket, key)?,
        };
        drop(conn);
        let Some(o) = o else {
            return Err(Fail::new(
                404,
                "object_not_found",
                format!("no object {key}"),
            ));
        };
        match conditions.evaluate(Some(&o), false)? {
            412 => {
                return Err(Fail::new(
                    412,
                    "precondition_failed",
                    format!("{key}: a condition does not hold"),
                ));
            }
            304 => {
                return Err(Fail::new(304, "not_modified", "")
                    .header("etag", format!("\"{}\"", o.etag))
                    .header("last-modified", http_date(o.uploaded)));
            }
            _ => {}
        }
        let mut got = GetResult {
            versioned: versioned || o.version.is_some(),
            range: None,
            object: o,
        };
        if let Some(header) = range.filter(|r| !r.is_empty()) {
            let size = got.object.size;
            let Some(r) = parse_range(header, size) else {
                return Err(Fail::new(
                    416,
                    "range_not_satisfiable",
                    format!("{key}: range {header} is not satisfiable"),
                )
                .header("content-range", format!("bytes */{size}")));
            };
            got.range = Some(r);
        }
        Ok(got)
    }

    /// Stores an object; the answer is the JSON of a PUT.
    #[allow(clippy::too_many_arguments)]
    pub fn bucket_put(
        &self,
        bucket: &str,
        key: &str,
        body: &[u8],
        http: &BTreeMap<String, String>,
        custom: &BTreeMap<String, String>,
        conditions: &Conditions,
        versioned: bool,
    ) -> Res<Json> {
        let mut conn = self.db.lock()?;
        if !conditions.is_empty() {
            let current = Self::current(&conn, bucket, key)?;
            if conditions.evaluate(current.as_ref(), true)? != 0 {
                return Err(Fail::new(
                    412,
                    "precondition_failed",
                    format!("{key}: a condition of the upload does not hold"),
                ));
            }
        }
        let etag = etag_of(body);
        let now = self.ms();
        let tx = conn.transaction()?;
        let version = if versioned {
            Some(random_id())
        } else {
            tx.execute(
                "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL",
                params![bucket, key],
            )?;
            None
        };
        tx.execute(
            "UPDATE objects SET latest = 0 WHERE bucket = ? AND key = ?",
            params![bucket, key],
        )?;
        tx.execute(
            "INSERT INTO objects (bucket, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata, custom_metadata) VALUES (?, ?, ?, 1, 0, ?, ?, ?, ?, ?, ?)",
            params![
                bucket,
                key,
                version,
                body,
                body.len() as i64,
                etag,
                now,
                serde_json::to_string(http).unwrap_or_default(),
                serde_json::to_string(custom).unwrap_or_default()
            ],
        )?;
        tx.commit()?;
        Ok(json!({ "key": key, "size": body.len(), "etag": etag, "version_id": version }))
    }

    /// Removes an object: for good with a version id; with versioning, a plain delete adds a
    /// delete marker. It returns the version id it removed or added and whether that is a
    /// marker.
    pub fn bucket_delete(
        &self,
        bucket: &str,
        key: &str,
        version_id: Option<&str>,
        versioned: bool,
    ) -> Res<(Option<String>, bool)> {
        let mut conn = self.db.lock()?;
        let now = self.ms();
        let tx = conn.transaction()?;
        let mut id = None;
        let mut marker = false;
        if let Some(v) = version_id {
            let removed = if v == "null" {
                tx.execute(
                    "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL",
                    params![bucket, key],
                )?
            } else {
                let was: Option<i64> = tx
                    .query_row(
                        "SELECT delete_marker FROM objects WHERE bucket = ? AND key = ? AND version_id = ?",
                        params![bucket, key, v],
                        |r| r.get(0),
                    )
                    .optional()?;
                marker = was == Some(1);
                tx.execute(
                    "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id = ?",
                    params![bucket, key, v],
                )?
            };
            if removed == 0 {
                marker = false;
            }
            id = Some(v.to_string());
            tx.execute(RELATEST, params![bucket, key])?;
        } else if versioned {
            let new = random_id();
            marker = true;
            tx.execute(
                "UPDATE objects SET latest = 0 WHERE bucket = ? AND key = ?",
                params![bucket, key],
            )?;
            tx.execute(
                "INSERT INTO objects (bucket, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata, custom_metadata) VALUES (?, ?, ?, 1, 1, NULL, 0, '', ?, '{}', '{}')",
                params![bucket, key, new, now],
            )?;
            id = Some(new);
        } else {
            tx.execute(
                "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL",
                params![bucket, key],
            )?;
            tx.execute(RELATEST, params![bucket, key])?;
        }
        tx.commit()?;
        Ok((id, marker))
    }

    pub fn bucket_list(
        &self,
        bucket: &str,
        prefix: &str,
        delimiter: &str,
        cursor: &str,
        limit: usize,
    ) -> Res<Json> {
        let conn = self.db.lock()?;
        let mut stmt = conn.prepare(&format!(
            "SELECT {COLUMNS} FROM objects WHERE bucket = ? AND latest = 1 AND delete_marker = 0 AND substr(key, 1, length(?)) = ? AND key > ? ORDER BY key"
        ))?;
        let mut rows = stmt.query(params![bucket, prefix, prefix, cursor])?;
        let (mut objects, mut prefixes) = (Vec::new(), Vec::<String>::new());
        let mut truncated = false;
        let mut last = String::new();
        while let Some(row) = rows.next()? {
            let o = Obj::of(row)?;
            let mut entry = None;
            if !delimiter.is_empty() {
                if let Some(at) = o.key.get(prefix.len()..).and_then(|r| r.find(delimiter)) {
                    entry = Some(o.key[..prefix.len() + at + delimiter.len()].to_string());
                }
            }
            if let Some(p) = &entry {
                if prefixes.contains(p) {
                    last = o.key;
                    continue;
                }
            }
            if objects.len() + prefixes.len() >= limit {
                truncated = true;
                break;
            }
            match entry {
                Some(p) => prefixes.push(p),
                None => objects.push(json!({
                    "key": o.key, "size": o.size, "etag": o.etag, "uploaded": iso_date(o.uploaded),
                })),
            }
            last = o.key;
        }
        Ok(json!({
            "objects": objects,
            "prefixes": prefixes,
            "truncated": truncated,
            "cursor": if truncated { Some(last) } else { None },
        }))
    }

    /// Every version by key, newest first within a key; `limit` counts keys and a page ends at
    /// a key (the cursor is the last key), as the storage node's ListObjectVersions.
    pub fn bucket_versions(
        &self,
        bucket: &str,
        prefix: &str,
        cursor: &str,
        limit: usize,
    ) -> Res<Json> {
        let conn = self.db.lock()?;
        let mut stmt = conn.prepare(&format!(
            "SELECT {COLUMNS} FROM objects WHERE bucket = ? AND substr(key, 1, length(?)) = ? AND key > ? ORDER BY key, seq DESC"
        ))?;
        let mut rows = stmt.query(params![bucket, prefix, prefix, cursor])?;
        let mut versions = Vec::new();
        let mut keys = 0usize;
        let mut current_key: Option<String> = None;
        let mut truncated = false;
        let mut last = String::new();
        while let Some(row) = rows.next()? {
            let o = Obj::of(row)?;
            if current_key.as_deref() != Some(o.key.as_str()) {
                if keys >= limit {
                    truncated = true;
                    break;
                }
                keys += 1;
                current_key = Some(o.key.clone());
            }
            versions.push(json!({
                "key": o.key,
                "version_id": o.version_id(),
                "latest": o.latest,
                "delete_marker": o.marker,
                "size": o.size,
                "etag": if o.marker { None } else { Some(&o.etag) },
                "uploaded": iso_date(o.uploaded),
            }));
            last = o.key;
        }
        Ok(json!({
            "versions": versions,
            "truncated": truncated,
            "cursor": if truncated { Some(last) } else { None },
        }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ranges() {
        assert_eq!(parse_range("bytes=6-10", 11), Some((6, 10)));
        assert_eq!(parse_range("bytes=6-", 11), Some((6, 10)));
        assert_eq!(parse_range("bytes=-4", 11), Some((7, 10)));
        assert_eq!(parse_range("bytes=-40", 11), Some((0, 10)));
        assert_eq!(parse_range("bytes=50-", 11), None);
        assert_eq!(parse_range("bytes=-", 11), None);
        assert_eq!(parse_range("items=1-2", 11), None);
        assert!(etag_listed("\"a\", W/\"b\"", "b") && !etag_listed("\"a\"", "b"));
    }
}
