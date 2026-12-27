//! Adapted from OpenAI Codex rust-v0.180.0 app-server/src/fuzzy_file_search.rs.
//! The official walker owns ignore handling, Unicode matching and ranking.
//! Only user-facing clients call these primitives. They never open file content.
use crate::Reply;
use anyhow::{Context, Result};
use codex_file_search as files;
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    num::NonZeroUsize,
    path::PathBuf,
    sync::{
        Arc, Mutex, Weak,
        atomic::{AtomicBool, Ordering},
    },
};
use tokio::sync::mpsc;

#[derive(Default)]
pub struct Searches(Mutex<HashMap<u64, Weak<files::FileSearchSession>>>);

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Search {
    roots: Vec<PathBuf>,
    #[serde(default)]
    query: String,
}

fn options() -> Result<files::FileSearchOptions> {
    let threads = std::thread::available_parallelism().unwrap_or(NonZeroUsize::MIN);
    Ok(files::FileSearchOptions {
        limit: NonZeroUsize::new(50).context("invalid match limit")?,
        threads: threads.min(NonZeroUsize::new(12).context("invalid thread limit")?),
        index_unit: Some(files::IndexUnit::Grapheme),
        ..Default::default()
    })
}

fn matches(rows: &[files::FileMatch]) -> Vec<Value> {
    let mut rows: Vec<_> = rows.iter().collect();
    rows.sort_by(|a, b| {
        b.score
            .cmp(&a.score)
            .then_with(|| a.path.as_os_str().cmp(b.path.as_os_str()))
    });
    rows.into_iter().map(|m| json!({
        "root":m.root.to_string_lossy(), "path":m.path.to_string_lossy(),
        "match_type":m.match_type, "file_name":m.path.file_name().unwrap_or_default().to_string_lossy(),
        "score":m.score, "indices":m.indices,
    })).collect()
}

#[derive(Default)]
struct Stop(Arc<AtomicBool>);
impl Drop for Stop {
    fn drop(&mut self) {
        self.0.store(true, Ordering::Relaxed);
    }
}

struct Reporter(mpsc::Sender<Value>);
impl files::SessionReporter for Reporter {
    fn on_update(&self, snapshot: &files::FileSearchSnapshot) {
        let files = if snapshot.query.is_empty() {
            Vec::new()
        } else {
            matches(&snapshot.matches)
        };
        let _ = self
            .0
            .blocking_send(json!({"type":"update", "query":snapshot.query,"files":files}));
    }
    fn on_complete(&self) {
        let _ = self.0.blocking_send(json!({"type":"complete"}));
    }
}

pub async fn search(params: Value) -> Result<Value> {
    let Search { query, roots } = serde_json::from_value(params)?;
    if query.is_empty() || roots.is_empty() {
        return Ok(json!({"files":[]}));
    }
    let stop = Stop::default();
    let flag = stop.0.clone();
    let options = options()?;
    let results =
        tokio::task::spawn_blocking(move || files::run(&query, roots, options, Some(flag))).await?;
    let files = results.map(|set| matches(&set.matches)).unwrap_or_default();
    Ok(json!({"files":files}))
}

impl Searches {
    // One long-lived request per index. Cancelling its RPC releases the
    // walker, the matcher and the event receiver, even on client disconnect.
    pub async fn watch(&self, params: Value, reply: &Reply) -> Result<Value> {
        let search: Search = serde_json::from_value(params)?;
        let (tx, mut events) = mpsc::channel(16);
        let stop = Stop::default();
        let session = Arc::new(files::create_session(
            search.roots,
            options()?,
            Arc::new(Reporter(tx)),
            Some(stop.0.clone()),
        )?);
        {
            let mut open = self
                .0
                .lock()
                .map_err(|_| anyhow::anyhow!("search unavailable"))?;
            open.retain(|_, entry| entry.strong_count() > 0);
            open.insert(reply.id, Arc::downgrade(&session));
        }
        reply.event(json!({"type":"ready","id":reply.id})).await?;
        while let Some(event) = events.recv().await {
            reply.event(event).await?;
        }
        drop(session);
        Ok(Value::Null)
    }

    pub fn update(&self, params: Value) -> Result<Value> {
        let id = params["id"].as_u64().context("missing search id")?;
        let query = params["query"].as_str().context("missing query")?;
        let session = self
            .0
            .lock()
            .map_err(|_| anyhow::anyhow!("search unavailable"))?
            .get(&id)
            .and_then(Weak::upgrade)
            .context("search has closed")?;
        session.update_query(query);
        Ok(Value::Null)
    }
}
