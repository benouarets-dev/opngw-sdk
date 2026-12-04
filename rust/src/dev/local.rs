//! Bindings configured with `file` or `memory`, served on runtimes of their own.

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::sync::Mutex;

use super::runtime::{Binding, Options, Runtime};
use crate::env::BindingConfig;

/// The runtimes of local targets: they live as long as the process.
static LOCAL: Mutex<Vec<Runtime>> = Mutex::new(Vec::new());

/// Serves one binding configured with `file` (SQLite) or `memory` (bucket, KV, queue) on a
/// runtime of its own, for the life of the process, and returns the runtime's URL.
pub(crate) fn serve_local(name: &str, config: &BindingConfig) -> Result<String, String> {
    let mut binding = Binding::new(config.kind.clone());
    match (config.kind.as_str(), &config.file) {
        ("sqlite", Some(file)) => binding.file = Some(PathBuf::from(file)),
        ("bucket" | "kv" | "queue", _) if config.memory => {}
        _ => {
            return Err(format!(
                "a {} binding has no local target (file is for sqlite, memory for bucket, kv and queue)",
                config.kind
            ));
        }
    }
    let runtime = Runtime::start(Options {
        bindings: BTreeMap::from([(name.to_string(), binding)]),
        ..Options::default()
    })
    .map_err(|e| e.to_string())?;
    let url = runtime.url().to_string();
    LOCAL
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .push(runtime);
    Ok(url)
}
