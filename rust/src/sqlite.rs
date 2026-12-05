//! SQLite bindings (kind `sqlite`), shaped like Cloudflare D1 (opngw ADR-0083, ADR-0064).
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! #[derive(serde::Deserialize)]
//! struct Cart { id: i64, owner: String }
//!
//! let cache = env.sqlite("cache")?;
//! let carts: Vec<Cart> = cache.prepare("select id, owner from carts where id = ?").bind(7).all_as().await?;
//! cache.batch([cache.prepare("insert into carts (owner) values (?)").bind("ada"),
//!              cache.prepare("delete from carts where owner = ?").bind("bob")]).await?;
//! # Ok(()) }
//! ```
//!
//! A [`Session`] (opngw ADR-0125, D1's `withSession`) may read from read replicas and still sees
//! at least every state it has seen before:
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! use opngw::sqlite::SessionConstraint;
//!
//! let cache = env.sqlite("cache")?;
//! let session = cache.with_session(SessionConstraint::FirstUnconstrained);
//! session.prepare("select count(*) from carts").all().await?;
//! let bookmark = session.bookmark(); // continue elsewhere with cache.with_session(bookmark)
//! # Ok(()) }
//! ```

use std::fmt;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::SystemTime;

use http::Method;
use serde::de::value::{MapDeserializer, SeqDeserializer};
use serde::de::{self, DeserializeOwned, IntoDeserializer, Visitor};
use serde_json::{Value as Json, json};

use crate::env::{BindingConfig, Env};
use crate::error::{Error, ErrorKind, Result};
use crate::rpc::{Call, decode_json, send_ok};
use crate::util;

/// A value of a statement's parameters or results.
///
/// Integers outside ±(2^53 − 1) arrive as decimal strings (ADR-0083), so they are
/// [`Value::Text`] in results; [`Value::as_i64`], [`Row::get`] and the serde mapping of rows read
/// them exactly into integers.
#[derive(Debug, Clone, PartialEq)]
pub enum Value {
    /// `NULL`.
    Null,
    /// An integer (64 bits).
    Integer(i64),
    /// A float, stored as REAL.
    Real(f64),
    /// Text.
    Text(String),
    /// A blob.
    Blob(Vec<u8>),
}

impl Value {
    /// The value as an integer: integers, decimal strings (big integers) and whole floats.
    pub fn as_i64(&self) -> Option<i64> {
        match self {
            Value::Integer(i) => Some(*i),
            Value::Text(t) => t.trim().parse().ok(),
            Value::Real(f) if f.fract() == 0.0 && f.abs() < 9.2e18 => Some(*f as i64),
            _ => None,
        }
    }

    /// The value as a float.
    pub fn as_f64(&self) -> Option<f64> {
        match self {
            Value::Integer(i) => Some(*i as f64),
            Value::Real(f) => Some(*f),
            Value::Text(t) => t.trim().parse().ok(),
            _ => None,
        }
    }

    /// The text of a text value.
    pub fn as_str(&self) -> Option<&str> {
        match self {
            Value::Text(t) => Some(t),
            _ => None,
        }
    }

    /// The bytes of a blob.
    pub fn as_bytes(&self) -> Option<&[u8]> {
        match self {
            Value::Blob(b) => Some(b),
            _ => None,
        }
    }

    /// Whether the value is `NULL`.
    pub fn is_null(&self) -> bool {
        matches!(self, Value::Null)
    }

    fn wire(&self) -> std::result::Result<Json, String> {
        Ok(match self {
            Value::Null => Json::Null,
            Value::Integer(i) => json!(i),
            Value::Real(f) if f.is_finite() => json!(f),
            Value::Real(f) => return Err(format!("cannot bind {f}")),
            Value::Text(t) => Json::String(t.clone()),
            Value::Blob(b) => json!({ "blob": util::base64_encode(b) }),
        })
    }

    fn from_wire(v: &Json) -> Option<Value> {
        Some(match v {
            Json::Null => Value::Null,
            Json::Bool(b) => Value::Integer(i64::from(*b)),
            Json::Number(n) => match n.as_i64() {
                Some(i) => Value::Integer(i),
                None if n.is_u64() => Value::Text(n.to_string()),
                None => Value::Real(n.as_f64()?),
            },
            Json::String(s) => Value::Text(s.clone()),
            Json::Object(o) if o.len() == 1 => {
                Value::Blob(util::base64_decode(o.get("blob")?.as_str()?)?)
            }
            _ => return None,
        })
    }
}

macro_rules! from_int {
    ($($t:ty),*) => {$(
        impl From<$t> for Value {
            fn from(v: $t) -> Self { Value::Integer(i64::from(v)) }
        }
    )*};
}
from_int!(i8, i16, i32, i64, u8, u16, u32, bool);

impl From<f64> for Value {
    fn from(v: f64) -> Self {
        Value::Real(v)
    }
}
impl From<f32> for Value {
    fn from(v: f32) -> Self {
        Value::Real(f64::from(v))
    }
}
impl From<&str> for Value {
    fn from(v: &str) -> Self {
        Value::Text(v.to_string())
    }
}
impl From<String> for Value {
    fn from(v: String) -> Self {
        Value::Text(v)
    }
}
impl From<&String> for Value {
    fn from(v: &String) -> Self {
        Value::Text(v.clone())
    }
}
impl From<Vec<u8>> for Value {
    fn from(v: Vec<u8>) -> Self {
        Value::Blob(v)
    }
}
impl From<&[u8]> for Value {
    fn from(v: &[u8]) -> Self {
        Value::Blob(v.to_vec())
    }
}
/// ISO 8601 in UTC with milliseconds (`2026-12-04T10:00:00.000Z`), as JavaScript stores dates.
impl From<SystemTime> for Value {
    fn from(v: SystemTime) -> Self {
        Value::Text(util::iso_millis(v))
    }
}
impl<T: Into<Value>> From<Option<T>> for Value {
    fn from(v: Option<T>) -> Self {
        v.map_or(Value::Null, Into::into)
    }
}

/// A statement's parameters: `()`, a tuple of values (`(7, "ada", None::<i64>)`), a `Vec` or an
/// array of values, or [`params!`](crate::params).
pub trait Params {
    /// The values in order.
    fn into_values(self) -> Vec<Value>;
}

impl Params for () {
    fn into_values(self) -> Vec<Value> {
        Vec::new()
    }
}
impl<T: Into<Value>> Params for Vec<T> {
    fn into_values(self) -> Vec<Value> {
        self.into_iter().map(Into::into).collect()
    }
}
impl<T: Into<Value>, const N: usize> Params for [T; N] {
    fn into_values(self) -> Vec<Value> {
        self.into_iter().map(Into::into).collect()
    }
}
macro_rules! tuple_params {
    ($($n:ident),+) => {
        impl<$($n: Into<Value>),+> Params for ($($n,)+) {
            #[allow(non_snake_case)]
            fn into_values(self) -> Vec<Value> {
                let ($($n,)+) = self;
                vec![$($n.into()),+]
            }
        }
    };
}
tuple_params!(A);
tuple_params!(A, B);
tuple_params!(A, B, C);
tuple_params!(A, B, C, D);
tuple_params!(A, B, C, D, E);
tuple_params!(A, B, C, D, E, F);
tuple_params!(A, B, C, D, E, F, G);
tuple_params!(A, B, C, D, E, F, G, H);
tuple_params!(A, B, C, D, E, F, G, H, I);
tuple_params!(A, B, C, D, E, F, G, H, I, J);
tuple_params!(A, B, C, D, E, F, G, H, I, J, K);
tuple_params!(A, B, C, D, E, F, G, H, I, J, K, L);

/// Parameters of mixed types: `stmt.bind(params![7, "ada", blob])`.
#[macro_export]
macro_rules! params {
    () => { ::std::vec::Vec::<$crate::sqlite::Value>::new() };
    ($($v:expr),+ $(,)?) => { ::std::vec![$($crate::sqlite::Value::from($v)),+] };
}

/// What a statement reports besides its rows (D1's `meta`).
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct Meta {
    /// Rows the statement inserted, updated or deleted.
    pub changes: i64,
    /// The rowid of the last inserted row (read exactly, also beyond 2^53).
    pub last_row_id: i64,
    /// How long the database took, in milliseconds.
    pub duration_ms: f64,
    /// Whether the primary answered (`Some(false)`: a read replica); `None` from servers before
    /// read replicas (opngw ADR-0125).
    pub served_by_primary: Option<bool>,
}

/// One row: values by column name or position.
#[derive(Clone, PartialEq)]
pub struct Row {
    columns: Arc<[String]>,
    values: Vec<Value>,
}

impl Row {
    #[cfg(feature = "objects")]
    pub(crate) fn new(columns: Arc<[String]>, values: Vec<Value>) -> Self {
        Self { columns, values }
    }

    /// The column names.
    pub fn columns(&self) -> &[String] {
        &self.columns
    }

    /// The values in column order.
    pub fn values(&self) -> &[Value] {
        &self.values
    }

    /// A column's value (the last column of that name).
    pub fn value(&self, column: &str) -> Option<&Value> {
        self.columns
            .iter()
            .rposition(|c| c == column)
            .map(|i| &self.values[i])
    }

    /// A column's value converted with serde: integers also from big-integer strings, `bool`
    /// from 0/1, `Option` for `NULL`, `Vec<u8>` from blobs.
    pub fn get<T: DeserializeOwned>(&self, column: &str) -> Result<T> {
        let v = self
            .value(column)
            .ok_or_else(|| Error::invalid(None, format!("the result has no column {column}")))?;
        T::deserialize(v).map_err(|e| Error::invalid(None, format!("column {column}: {e}")))
    }

    /// The row as a struct (by column names), a map, or a tuple (by position).
    pub fn deserialize<T: DeserializeOwned>(&self) -> Result<T> {
        T::deserialize(self).map_err(|e| Error::invalid(None, format!("cannot read the row: {e}")))
    }
}

impl fmt::Debug for Row {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_map()
            .entries(self.columns.iter().zip(&self.values))
            .finish()
    }
}

/// The result of one statement.
#[derive(Debug, Clone, PartialEq)]
pub struct QueryResult {
    /// The column names.
    pub columns: Vec<String>,
    /// The rows as values in the order of `columns`.
    pub rows: Vec<Vec<Value>>,
    /// Changes, last rowid, duration.
    pub meta: Meta,
}

impl QueryResult {
    /// The rows with their column names (D1's `results`).
    pub fn results(&self) -> Vec<Row> {
        let columns: Arc<[String]> = self.columns.clone().into();
        self.rows
            .iter()
            .map(|r| Row {
                columns: columns.clone(),
                values: r.clone(),
            })
            .collect()
    }

    /// The rows as `T` (structs by column names, tuples by position).
    pub fn deserialize<T: DeserializeOwned>(&self) -> Result<Vec<T>> {
        self.results().iter().map(Row::deserialize).collect()
    }

    fn into_first(self) -> Option<Row> {
        let columns: Arc<[String]> = self.columns.into();
        self.rows
            .into_iter()
            .next()
            .map(|values| Row { columns, values })
    }
}

/// What [`Sqlite::exec`] reports.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ExecResult {
    /// The statements it ran.
    pub count: usize,
    /// Their duration together, in milliseconds.
    pub duration_ms: f64,
}

/// A SQLite binding, like D1. Cheap to clone.
#[derive(Clone)]
pub struct Sqlite {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for Sqlite {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Sqlite({:?})", self.name)
    }
}

/// A prepared statement; [`bind`](Statement::bind) returns it with parameters.
#[derive(Clone)]
pub struct Statement {
    db: Sqlite,
    session: Option<Session>,
    sql: String,
    params: Vec<Value>,
}

impl fmt::Debug for Statement {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Statement")
            .field("sql", &self.sql)
            .field("params", &self.params)
            .finish()
    }
}

impl Statement {
    /// The statement with these parameters (replacing earlier ones): one value, a tuple, a
    /// `Vec`, an array or [`params!`](crate::params).
    pub fn bind<P: Bindable>(mut self, params: P) -> Self {
        self.params = params.into_params();
        self
    }

    /// The SQL text.
    pub fn sql(&self) -> &str {
        &self.sql
    }

    /// The bound parameters.
    pub fn params(&self) -> &[Value] {
        &self.params
    }

    /// Runs the statement and returns all rows.
    pub async fn all(&self) -> Result<QueryResult> {
        let mut results = self
            .db
            .query(std::slice::from_ref(self), self.session.as_ref())
            .await?;
        Ok(results.remove(0))
    }

    /// Runs the statement and returns the rows as `T` (structs by column names).
    pub async fn all_as<T: DeserializeOwned>(&self) -> Result<Vec<T>> {
        self.all().await?.deserialize()
    }

    /// The first row; `Ok(None)` without rows (as D1 and the TypeScript and Python SDKs; Go
    /// returns `ErrNoRows`).
    pub async fn first(&self) -> Result<Option<Row>> {
        Ok(self.all().await?.into_first())
    }

    /// The first row as `T`; `Ok(None)` without rows.
    pub async fn first_as<T: DeserializeOwned>(&self) -> Result<Option<T>> {
        self.first().await?.map(|r| r.deserialize()).transpose()
    }

    /// One column of the first row (D1's `first(column)`); `Ok(None)` without rows, an
    /// [`ErrorKind::Invalid`] error when the column does not exist.
    pub async fn first_value<T: DeserializeOwned>(&self, column: &str) -> Result<Option<T>> {
        let name = self.db.name.clone();
        match self.first().await? {
            None => Ok(None),
            Some(row) => row.get(column).map(Some).map_err(|e| {
                Error::new(ErrorKind::Invalid, "invalid", e.message().to_string())
                    .with_binding(Some(&name))
            }),
        }
    }

    /// Runs the statement for its effect; `meta` has the changes and the last rowid.
    pub async fn run(&self) -> Result<QueryResult> {
        self.all().await
    }

    /// Runs the statement and returns the rows as values (D1's `raw`).
    pub async fn raw(&self) -> Result<Vec<Vec<Value>>> {
        Ok(self.all().await?.rows)
    }

    fn wire(&self) -> Result<Json> {
        let mut params = Vec::with_capacity(self.params.len());
        for (i, p) in self.params.iter().enumerate() {
            params.push(p.wire().map_err(|e| {
                Error::invalid(Some(&self.db.name), format!("parameter {}: {e}", i + 1))
            })?);
        }
        Ok(json!({ "sql": self.sql, "params": params }))
    }
}

/// What [`Statement::bind`] takes: a single value or [`Params`].
pub trait Bindable {
    /// The values in order.
    fn into_params(self) -> Vec<Value>;
}

impl<P: Params> Bindable for P {
    fn into_params(self) -> Vec<Value> {
        self.into_values()
    }
}

macro_rules! bindable_one {
    ($($t:ty),*) => {$(
        impl Bindable for $t {
            fn into_params(self) -> Vec<Value> { vec![Value::from(self)] }
        }
    )*};
}
bindable_one!(
    i8, i16, i32, i64, u8, u16, u32, bool, f32, f64, &str, String, &String, Value, SystemTime
);

impl Sqlite {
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

    /// A statement for `sql`; bind its parameters with [`Statement::bind`].
    pub fn prepare(&self, sql: impl Into<String>) -> Statement {
        Statement {
            db: self.clone(),
            session: None,
            sql: sql.into(),
            params: Vec::new(),
        }
    }

    /// Runs the statements in one transaction: all of them or none.
    pub async fn batch(
        &self,
        statements: impl IntoIterator<Item = Statement>,
    ) -> Result<Vec<QueryResult>> {
        self.batch_in(statements, None).await
    }

    /// Starts a session (D1's `withSession`, opngw ADR-0125): its queries see at least the state
    /// of the session's earlier queries, while reads may be answered by a read replica. Start
    /// with [`SessionConstraint::FirstUnconstrained`] (any copy), `FirstPrimary`, or a bookmark
    /// of an earlier session's [`Session::bookmark`] to continue at least from there; a `&str`
    /// or `String` converts (`""` is first-unconstrained). Queries outside a session always reach
    /// the primary.
    pub fn with_session(&self, constraint: impl Into<SessionConstraint>) -> Session {
        Session {
            db: self.clone(),
            state: Arc::new(SessionState {
                initial: constraint.into(),
                bookmark: Mutex::new(None),
            }),
        }
    }

    async fn batch_in(
        &self,
        statements: impl IntoIterator<Item = Statement>,
        session: Option<&Session>,
    ) -> Result<Vec<QueryResult>> {
        let statements: Vec<Statement> = statements.into_iter().collect();
        if statements.is_empty() {
            return Ok(Vec::new());
        }
        for (i, s) in statements.iter().enumerate() {
            if !Arc::ptr_eq(&s.db.config, &self.config) && s.db.name != self.name {
                return Err(Error::invalid(
                    Some(&self.name),
                    format!("statement {i} belongs to binding {}", s.db.name),
                ));
            }
        }
        self.query(&statements, session).await
    }

    /// Runs SQL text without parameters, split at top-level semicolons, as one transaction.
    ///
    /// Trigger bodies with inner semicolons are not split correctly: send those with `prepare`.
    pub async fn exec(&self, sql: &str) -> Result<ExecResult> {
        let parts = util::split_statements(sql);
        if parts.is_empty() {
            return Ok(ExecResult {
                count: 0,
                duration_ms: 0.0,
            });
        }
        let statements: Vec<Statement> = parts.into_iter().map(|p| self.prepare(p)).collect();
        let results = self.query(&statements, None).await?;
        Ok(ExecResult {
            count: results.len(),
            duration_ms: results.iter().map(|r| r.meta.duration_ms).sum(),
        })
    }

    async fn query(
        &self,
        statements: &[Statement],
        session: Option<&Session>,
    ) -> Result<Vec<QueryResult>> {
        let mut wire = statements
            .iter()
            .map(Statement::wire)
            .collect::<Result<Vec<_>>>()?;
        let body = if wire.len() == 1 {
            wire.remove(0)
        } else {
            json!({ "batch": wire })
        };
        let name = Some(&*self.name);
        let url = match &self.config.query_url {
            Some(url) => url.clone(),
            None => format!(
                "{}/v1/sqlite/{}/query",
                self.env.base_url(name, Some(&self.config))?,
                util::percent_encode(&self.name, &[])
            ),
        };
        let mut call = Call::new(Method::POST, url, name).json(&body);
        call.sqlite = true;
        if let (Some(_), Some(token)) = (&self.config.query_url, &self.config.token) {
            call = call.header("authorization", &format!("Bearer {token}"))?;
        }
        if let Some(session) = session {
            call = call.header(SESSION_HEADER, &session.header())?;
        }
        let response = send_ok(self.env.transport(), call).await?;
        let answer: Json = decode_json(response, name).await?;
        let raw = answer.get("results").and_then(Json::as_array);
        let count = raw.map_or(0, Vec::len);
        let Some(raw) = raw.filter(|r| r.len() == statements.len()) else {
            return Err(Error::unavailable(
                name,
                format!(
                    "the SQLite query API returned {count} results for {} statements",
                    statements.len()
                ),
            ));
        };
        let results = raw
            .iter()
            .map(|r| result(name, r))
            .collect::<Result<Vec<_>>>()?;
        if let (Some(session), Some(bookmark)) =
            (session, answer.get("bookmark").and_then(Json::as_str))
        {
            session.saw(bookmark);
        }
        Ok(results)
    }
}

/// The header of a query's session: a constraint or a bookmark (opngw ADR-0125).
pub(crate) const SESSION_HEADER: &str = "x-opngw-session";

/// Whether `value` is what `x-opngw-session` takes: `first-primary`, `first-unconstrained` or a
/// bookmark (`<16 lowercase hex>-<16 lowercase hex>`).
#[cfg_attr(not(feature = "dev"), allow(dead_code))]
pub(crate) fn valid_session(value: &str) -> bool {
    let hex = |s: &str| s.len() == 16 && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'));
    value == FIRST_PRIMARY
        || value == FIRST_UNCONSTRAINED
        || value.split_once('-').is_some_and(|(g, s)| hex(g) && hex(s))
}

const FIRST_PRIMARY: &str = "first-primary";
const FIRST_UNCONSTRAINED: &str = "first-unconstrained";

/// How a [`Session`] starts (D1's `D1SessionConstraint`) or where it continues (a bookmark,
/// D1's `D1SessionBookmark`).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub enum SessionConstraint {
    /// The first query goes to the primary.
    FirstPrimary,
    /// The first query may read from any copy.
    #[default]
    FirstUnconstrained,
    /// At least the state of this bookmark (opaque; a larger string is a later state).
    Bookmark(String),
}

impl SessionConstraint {
    fn as_str(&self) -> &str {
        match self {
            SessionConstraint::FirstPrimary => FIRST_PRIMARY,
            SessionConstraint::FirstUnconstrained => FIRST_UNCONSTRAINED,
            SessionConstraint::Bookmark(b) => b,
        }
    }
}

impl From<&str> for SessionConstraint {
    fn from(value: &str) -> Self {
        match value {
            FIRST_PRIMARY => SessionConstraint::FirstPrimary,
            "" | FIRST_UNCONSTRAINED => SessionConstraint::FirstUnconstrained,
            bookmark => SessionConstraint::Bookmark(bookmark.to_string()),
        }
    }
}

impl From<String> for SessionConstraint {
    fn from(value: String) -> Self {
        SessionConstraint::from(value.as_str())
    }
}

impl From<&String> for SessionConstraint {
    fn from(value: &String) -> Self {
        SessionConstraint::from(value.as_str())
    }
}

impl From<Option<String>> for SessionConstraint {
    fn from(value: Option<String>) -> Self {
        value.map_or_else(SessionConstraint::default, SessionConstraint::from)
    }
}

struct SessionState {
    initial: SessionConstraint,
    bookmark: Mutex<Option<String>>,
}

/// A session of a SQLite binding (D1's `D1DatabaseSession`, opngw ADR-0125): a sequence of
/// queries with sequential consistency over read replicas. It sends the largest bookmark it has
/// seen with every query. Cheap to clone (clones share the session) and safe for concurrent use.
#[derive(Clone)]
pub struct Session {
    db: Sqlite,
    state: Arc<SessionState>,
}

impl fmt::Debug for Session {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Session")
            .field("db", &self.db.name)
            .field("bookmark", &self.bookmark())
            .finish()
    }
}

impl Session {
    /// A statement that runs in this session.
    pub fn prepare(&self, sql: impl Into<String>) -> Statement {
        Statement {
            db: self.db.clone(),
            session: Some(self.clone()),
            sql: sql.into(),
            params: Vec::new(),
        }
    }

    /// Runs the statements in one transaction in this session.
    pub async fn batch(
        &self,
        statements: impl IntoIterator<Item = Statement>,
    ) -> Result<Vec<QueryResult>> {
        self.db.batch_in(statements, Some(self)).await
    }

    /// The latest state the session has seen, for [`Sqlite::with_session`]; `None` before the
    /// first query (and from servers before read replicas).
    pub fn bookmark(&self) -> Option<String> {
        self.state
            .bookmark
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    /// The `x-opngw-session` of the next query: the largest bookmark seen, before that the
    /// constraint or the initial bookmark.
    fn header(&self) -> String {
        let initial = self.state.initial.as_str();
        match self.bookmark() {
            None => initial.to_string(),
            Some(b) => match &self.state.initial {
                SessionConstraint::Bookmark(i) if i.as_str() > b.as_str() => i.clone(),
                _ => b,
            },
        }
    }

    fn saw(&self, bookmark: &str) {
        let mut current = self
            .state
            .bookmark
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        if current.as_deref().is_none_or(|c| bookmark > c) {
            *current = Some(bookmark.to_string());
        }
    }
}

fn result(binding: Option<&str>, raw: &Json) -> Result<QueryResult> {
    let bad = || Error::unavailable(binding, "the SQLite result is not valid");
    let columns = match raw.get("columns") {
        None | Some(Json::Null) => Vec::new(),
        Some(c) => c
            .as_array()
            .ok_or_else(bad)?
            .iter()
            .map(|c| c.as_str().map(str::to_string).ok_or_else(bad))
            .collect::<Result<_>>()?,
    };
    let mut rows = Vec::new();
    if let Some(r) = raw.get("rows").and_then(Json::as_array) {
        for row in r {
            let values = row.as_array().ok_or_else(bad)?;
            rows.push(
                values
                    .iter()
                    .map(|v| Value::from_wire(v).ok_or_else(bad))
                    .collect::<Result<_>>()?,
            );
        }
    }
    let meta = raw.get("meta");
    let int = |key: &str| {
        meta.and_then(|m| m.get(key))
            .and_then(Value::from_wire)
            .and_then(|v| v.as_i64())
            .unwrap_or(0)
    };
    Ok(QueryResult {
        columns,
        rows,
        meta: Meta {
            changes: int("changes"),
            last_row_id: int("last_row_id"),
            duration_ms: meta
                .and_then(|m| m.get("duration_ms"))
                .and_then(Json::as_f64)
                .unwrap_or(0.0),
            served_by_primary: meta
                .and_then(|m| m.get("served_by_primary"))
                .and_then(Json::as_bool),
        },
    })
}

// --- serde: rows into structs, values into Rust types -------------------------------------------

type DeError = de::value::Error;

impl<'de> de::Deserializer<'de> for &'de Value {
    type Error = DeError;

    fn deserialize_any<V: Visitor<'de>>(self, visitor: V) -> Result<V::Value, DeError> {
        match self {
            Value::Null => visitor.visit_unit(),
            Value::Integer(i) => visitor.visit_i64(*i),
            Value::Real(f) => visitor.visit_f64(*f),
            Value::Text(t) => visitor.visit_borrowed_str(t),
            // A blob is a sequence of bytes for self-describing targets (`serde_json::Value`,
            // `Vec<u8>`); `deserialize_bytes` hands it over as bytes (`serde_bytes`).
            Value::Blob(b) => visitor.visit_seq(SeqDeserializer::new(b.iter().copied())),
        }
    }

    fn deserialize_bool<V: Visitor<'de>>(self, visitor: V) -> Result<V::Value, DeError> {
        match self.as_i64() {
            Some(0) => visitor.visit_bool(false),
            Some(1) => visitor.visit_bool(true),
            _ => match self {
                Value::Text(t) if t == "true" || t == "false" => visitor.visit_bool(t == "true"),
                _ => self.deserialize_any(visitor),
            },
        }
    }

    fn deserialize_i64<V: Visitor<'de>>(self, visitor: V) -> Result<V::Value, DeError> {
        match self {
            Value::Integer(_) | Value::Null | Value::Blob(_) => self.deserialize_any(visitor),
            _ => match self.as_i64() {
                Some(i) => visitor.visit_i64(i),
                None => match self {
                    // Beyond i64 (an unsigned column): u64 still reads it.
                    Value::Text(t) => match t.trim().parse::<u64>() {
                        Ok(u) => visitor.visit_u64(u),
                        Err(_) => self.deserialize_any(visitor),
                    },
                    _ => self.deserialize_any(visitor),
                },
            },
        }
    }

    fn deserialize_f64<V: Visitor<'de>>(self, visitor: V) -> Result<V::Value, DeError> {
        match (self, self.as_f64()) {
            (Value::Integer(_) | Value::Real(_) | Value::Text(_), Some(f)) => visitor.visit_f64(f),
            _ => self.deserialize_any(visitor),
        }
    }

    fn deserialize_option<V: Visitor<'de>>(self, visitor: V) -> Result<V::Value, DeError> {
        match self {
            Value::Null => visitor.visit_none(),
            _ => visitor.visit_some(self),
        }
    }

    fn deserialize_seq<V: Visitor<'de>>(self, visitor: V) -> Result<V::Value, DeError> {
        match self {
            Value::Blob(b) => visitor.visit_seq(SeqDeserializer::new(b.iter().copied())),
            _ => self.deserialize_any(visitor),
        }
    }

    fn deserialize_string<V: Visitor<'de>>(self, visitor: V) -> Result<V::Value, DeError> {
        match self {
            Value::Integer(i) => visitor.visit_string(i.to_string()),
            Value::Real(f) => visitor.visit_string(f.to_string()),
            _ => self.deserialize_any(visitor),
        }
    }

    fn deserialize_str<V: Visitor<'de>>(self, visitor: V) -> Result<V::Value, DeError> {
        self.deserialize_string(visitor)
    }

    fn deserialize_newtype_struct<V: Visitor<'de>>(
        self,
        _name: &'static str,
        visitor: V,
    ) -> Result<V::Value, DeError> {
        visitor.visit_newtype_struct(self)
    }

    fn deserialize_enum<V: Visitor<'de>>(
        self,
        _name: &'static str,
        _variants: &'static [&'static str],
        visitor: V,
    ) -> Result<V::Value, DeError> {
        match self {
            Value::Text(t) => visitor.visit_enum(t.as_str().into_deserializer()),
            _ => self.deserialize_any(visitor),
        }
    }

    fn deserialize_i8<V: Visitor<'de>>(self, v: V) -> Result<V::Value, DeError> {
        self.deserialize_i64(v)
    }
    fn deserialize_i16<V: Visitor<'de>>(self, v: V) -> Result<V::Value, DeError> {
        self.deserialize_i64(v)
    }
    fn deserialize_i32<V: Visitor<'de>>(self, v: V) -> Result<V::Value, DeError> {
        self.deserialize_i64(v)
    }
    fn deserialize_i128<V: Visitor<'de>>(self, v: V) -> Result<V::Value, DeError> {
        self.deserialize_i64(v)
    }
    fn deserialize_u8<V: Visitor<'de>>(self, v: V) -> Result<V::Value, DeError> {
        self.deserialize_i64(v)
    }
    fn deserialize_u16<V: Visitor<'de>>(self, v: V) -> Result<V::Value, DeError> {
        self.deserialize_i64(v)
    }
    fn deserialize_u32<V: Visitor<'de>>(self, v: V) -> Result<V::Value, DeError> {
        self.deserialize_i64(v)
    }
    fn deserialize_u64<V: Visitor<'de>>(self, v: V) -> Result<V::Value, DeError> {
        self.deserialize_i64(v)
    }
    fn deserialize_u128<V: Visitor<'de>>(self, v: V) -> Result<V::Value, DeError> {
        self.deserialize_i64(v)
    }
    fn deserialize_f32<V: Visitor<'de>>(self, v: V) -> Result<V::Value, DeError> {
        self.deserialize_f64(v)
    }
    fn deserialize_bytes<V: Visitor<'de>>(self, v: V) -> Result<V::Value, DeError> {
        match self {
            Value::Blob(b) => v.visit_borrowed_bytes(b),
            _ => self.deserialize_any(v),
        }
    }
    fn deserialize_byte_buf<V: Visitor<'de>>(self, v: V) -> Result<V::Value, DeError> {
        self.deserialize_bytes(v)
    }

    serde::forward_to_deserialize_any! {
        char unit unit_struct tuple tuple_struct map struct identifier ignored_any
    }
}

impl<'de> IntoDeserializer<'de, DeError> for &'de Value {
    type Deserializer = Self;
    fn into_deserializer(self) -> Self {
        self
    }
}

impl<'de> de::Deserializer<'de> for &'de Row {
    type Error = DeError;

    fn deserialize_any<V: Visitor<'de>>(self, visitor: V) -> Result<V::Value, DeError> {
        let pairs = self
            .columns
            .iter()
            .map(String::as_str)
            .zip(self.values.iter());
        visitor.visit_map(MapDeserializer::new(pairs))
    }

    fn deserialize_seq<V: Visitor<'de>>(self, visitor: V) -> Result<V::Value, DeError> {
        visitor.visit_seq(SeqDeserializer::new(self.values.iter()))
    }

    fn deserialize_tuple<V: Visitor<'de>>(
        self,
        _len: usize,
        visitor: V,
    ) -> Result<V::Value, DeError> {
        self.deserialize_seq(visitor)
    }

    fn deserialize_tuple_struct<V: Visitor<'de>>(
        self,
        _name: &'static str,
        _len: usize,
        visitor: V,
    ) -> Result<V::Value, DeError> {
        self.deserialize_seq(visitor)
    }

    fn deserialize_newtype_struct<V: Visitor<'de>>(
        self,
        _name: &'static str,
        visitor: V,
    ) -> Result<V::Value, DeError> {
        visitor.visit_newtype_struct(self)
    }

    serde::forward_to_deserialize_any! {
        bool i8 i16 i32 i64 i128 u8 u16 u32 u64 u128 f32 f64 char str string bytes byte_buf
        option unit unit_struct map struct enum identifier ignored_any
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde::Deserialize;

    fn row() -> Row {
        let raw = json!({
            "columns": ["id", "big", "flag", "data", "r", "t", "none"],
            "rows": [[1, "9223372036854775807", 1, {"blob": "AP8="}, 3.0, "zwölf", null]],
            "meta": {"changes": 1, "last_row_id": "9223372036854775807", "duration_ms": 0.5}
        });
        let r = result(None, &raw).unwrap();
        assert_eq!(
            r.meta,
            Meta {
                changes: 1,
                last_row_id: i64::MAX,
                duration_ms: 0.5,
                served_by_primary: None,
            }
        );
        r.into_first().unwrap()
    }

    #[test]
    fn values_and_typed_rows() {
        let row = row();
        assert_eq!(
            row.value("big"),
            Some(&Value::Text("9223372036854775807".into()))
        );
        assert_eq!(row.get::<i64>("big").unwrap(), i64::MAX);
        assert_eq!(row.get::<u64>("big").unwrap(), i64::MAX as u64);
        assert_eq!(row.get::<String>("big").unwrap(), "9223372036854775807");
        assert!(row.get::<bool>("flag").unwrap());
        assert_eq!(row.get::<Vec<u8>>("data").unwrap(), vec![0, 255]);
        assert_eq!(row.get::<Option<i64>>("none").unwrap(), None);
        assert_eq!(row.get::<f64>("r").unwrap(), 3.0);
        assert!(row.get::<i64>("t").is_err());
        assert!(row.get::<i64>("missing").is_err());

        #[derive(Deserialize, Debug, PartialEq)]
        struct R {
            id: i64,
            big: i64,
            flag: bool,
            data: Vec<u8>,
            r: f64,
            t: String,
            none: Option<String>,
        }
        assert_eq!(
            row.deserialize::<R>().unwrap(),
            R {
                id: 1,
                big: i64::MAX,
                flag: true,
                data: vec![0, 255],
                r: 3.0,
                t: "zwölf".into(),
                none: None,
            }
        );
        let (id, big): (i64, i64) = Row {
            columns: vec!["a".to_string(), "b".to_string()].into(),
            values: vec![
                Value::Integer(1),
                Value::Text("-9223372036854775808".into()),
            ],
        }
        .deserialize()
        .unwrap();
        assert_eq!((id, big), (1, i64::MIN));
        let map: std::collections::BTreeMap<String, Json> = row.deserialize().unwrap();
        assert_eq!(map["t"], json!("zwölf"));
        assert_eq!(map["data"], json!([0, 255]));
    }

    #[test]
    fn session_constraints_and_headers() {
        assert_eq!(
            SessionConstraint::from(""),
            SessionConstraint::FirstUnconstrained
        );
        assert_eq!(
            SessionConstraint::from("first-primary"),
            SessionConstraint::FirstPrimary
        );
        assert!(valid_session("first-unconstrained"));
        assert!(valid_session("00000000000000aa-0000000000000001"));
        assert!(!valid_session("00000000000000AA-0000000000000001"));
        assert!(!valid_session("first-replica"));
        assert!(!valid_session("1-2"));
        let env = Env::builder().vars([("X", "y")]).build().unwrap();
        let db = Sqlite::new(env, "cache", BindingConfig::new("sqlite"));
        let s = db.with_session("0000000000000002-0000000000000000");
        assert_eq!(s.header(), "0000000000000002-0000000000000000");
        s.saw("0000000000000001-0000000000000009");
        assert_eq!(s.header(), "0000000000000002-0000000000000000");
        s.saw("0000000000000002-0000000000000001");
        s.saw("0000000000000002-0000000000000000");
        assert_eq!(s.bookmark().unwrap(), "0000000000000002-0000000000000001");
        assert_eq!(s.header(), "0000000000000002-0000000000000001");
        let meta = result(
            None,
            &json!({"columns": [], "rows": [], "meta": {"served_by_primary": false}}),
        )
        .unwrap()
        .meta;
        assert_eq!(meta.served_by_primary, Some(false));
    }

    #[test]
    fn params_on_the_wire() {
        let env = Env::builder().vars([("X", "y")]).build().unwrap();
        let db = Sqlite::new(env, "cache", BindingConfig::new("sqlite"));
        let s = db
            .prepare("x")
            .bind((i64::MAX, true, 3.0, "a", vec![0u8, 255], None::<i64>));
        assert_eq!(
            s.wire().unwrap(),
            json!({"sql": "x", "params": [i64::MAX, 1, 3.0, "a", {"blob": "AP8="}, null]})
        );
        assert_eq!(
            serde_json::to_string(&s.wire().unwrap()["params"][2]).unwrap(),
            "3.0"
        );
        assert_eq!(db.prepare("x").bind(7).params(), &[Value::Integer(7)]);
        assert_eq!(
            db.prepare("x").bind(crate::params![1, "b"]).params().len(),
            2
        );
        assert!(db.prepare("x").bind(f64::NAN).wire().is_err());
        let t = util::from_unix_millis(1_764_842_400_123);
        assert_eq!(
            Value::from(t),
            Value::Text("2025-12-04T10:00:00.123Z".into())
        );
    }
}
