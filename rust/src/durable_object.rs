//! Durable Object namespaces (kind `durable_object`, opngw ADR-0091).
//!
//! The objects live in the environment's isolates; containers have no client for them yet. The
//! API is shaped like the TypeScript SDK's (and workerd's) namespace binding, so a real client can
//! take its place without changes to code that uses it:
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! let rooms = env.durable_object("rooms")?;          // the binding: name, class, component
//! let id = rooms.id_from_name("lobby")?;             // today: unsupported_in_containers
//! let stub = rooms.get(&id);
//! let response = stub.fetch(http::Request::get("http://room/messages").body(()).unwrap()).await?;
//! # Ok(()) }
//! ```
//!
//! Like the TypeScript SDK's placeholder in containers, [`Env::durable_object`] hands out the
//! namespace (its name, class and component are readable) and every use that needs the object
//! fails with [`ErrorKind::Unsupported`] and the code `unsupported_in_containers`. Go and Python
//! fail already when the namespace is asked for. Until a client exists, reach the objects
//! through an isolate component of the environment, over its route or a service binding.
//!
//! [`Env::durable_object`]: crate::Env::durable_object

use std::fmt;
use std::sync::Arc;

use http::{Request, Response};

use crate::body::{Body, RequestBody};
use crate::env::BindingConfig;
use crate::error::{Error, ErrorKind, Result};

/// A Durable Object namespace binding. Cheap to clone.
#[derive(Clone)]
pub struct DurableObjectNamespace {
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for DurableObjectNamespace {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("DurableObjectNamespace")
            .field("name", &self.name)
            .field("class_name", &self.config.class_name)
            .field("component", &self.config.component)
            .finish()
    }
}

/// The id of one object of a namespace.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct DurableObjectId {
    id: String,
    name: Option<String>,
}

impl DurableObjectId {
    /// The name the id was derived from ([`DurableObjectNamespace::id_from_name`]), if any.
    pub fn name(&self) -> Option<&str> {
        self.name.as_deref()
    }
}

impl fmt::Display for DurableObjectId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.id)
    }
}

/// A handle to one object: its requests go to the single instance of that id.
#[derive(Clone)]
pub struct DurableObjectStub {
    namespace: DurableObjectNamespace,
    id: DurableObjectId,
}

impl fmt::Debug for DurableObjectStub {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("DurableObjectStub")
            .field("namespace", &self.namespace.name)
            .field("id", &self.id)
            .finish()
    }
}

impl DurableObjectNamespace {
    pub(crate) fn new(name: &str, config: BindingConfig) -> Self {
        Self {
            name: name.into(),
            config: Arc::new(config),
        }
    }

    /// The binding's name.
    pub fn name(&self) -> &str {
        &self.name
    }

    /// The class of the objects.
    pub fn class_name(&self) -> Option<&str> {
        self.config.class_name.as_deref()
    }

    /// The isolate component that exports the class.
    pub fn component(&self) -> Option<&str> {
        self.config.component.as_deref()
    }

    fn unsupported(&self) -> Error {
        let via = self.config.component.as_deref().map_or_else(
            || "an isolate component of the environment".to_string(),
            |c| format!("the isolate component {c}"),
        );
        Error::new(
            ErrorKind::Unsupported,
            "unsupported_in_containers",
            format!(
                "Durable Objects are reached through the environment's isolates (opngw ADR-0091), \
                 not from containers yet; call {via} over its route or a service binding"
            ),
        )
        .with_binding(Some(&self.name))
    }

    /// The id of the object of that name (the same name always gives the same object).
    pub fn id_from_name(&self, name: &str) -> Result<DurableObjectId> {
        let _ = name;
        Err(self.unsupported())
    }

    /// An id from its string form ([`DurableObjectId`]'s `Display`).
    pub fn id_from_string(&self, id: &str) -> Result<DurableObjectId> {
        let _ = id;
        Err(self.unsupported())
    }

    /// The id of a new object.
    pub fn new_unique_id(&self) -> Result<DurableObjectId> {
        Err(self.unsupported())
    }

    /// The stub of the object of that id.
    pub fn get(&self, id: &DurableObjectId) -> DurableObjectStub {
        DurableObjectStub {
            namespace: self.clone(),
            id: id.clone(),
        }
    }

    /// The stub of the object of that name (`get(id_from_name(name))`).
    pub fn get_by_name(&self, name: &str) -> Result<DurableObjectStub> {
        Ok(self.get(&self.id_from_name(name)?))
    }
}

impl DurableObjectStub {
    /// The object's id.
    pub fn id(&self) -> &DurableObjectId {
        &self.id
    }

    /// Sends an HTTP request to the object (its `fetch` handler) and returns its answer.
    pub async fn fetch<B: Into<RequestBody>>(&self, request: Request<B>) -> Result<Response<Body>> {
        drop(request);
        Err(self.namespace.unsupported())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn unsupported_in_containers() {
        let ns = DurableObjectNamespace::new(
            "rooms",
            BindingConfig {
                class_name: Some("ChatRoom".into()),
                component: Some("chat".into()),
                ..BindingConfig::new("durable_object")
            },
        );
        assert_eq!(
            (ns.name(), ns.class_name(), ns.component()),
            ("rooms", Some("ChatRoom"), Some("chat"))
        );
        for e in [
            ns.id_from_name("lobby").unwrap_err(),
            ns.id_from_string("x").unwrap_err(),
            ns.new_unique_id().unwrap_err(),
            ns.get_by_name("lobby").unwrap_err(),
        ] {
            assert_eq!(
                (e.kind(), e.code()),
                (ErrorKind::Unsupported, "unsupported_in_containers")
            );
            assert!(e.message().contains("the isolate component chat"));
        }
        let stub = ns.get(&DurableObjectId {
            id: "abc".into(),
            name: None,
        });
        assert_eq!(stub.id().to_string(), "abc");
        let e = stub
            .fetch(Request::get("http://room/").body(()).unwrap())
            .await
            .unwrap_err();
        assert_eq!(e.code(), "unsupported_in_containers");
    }
}
