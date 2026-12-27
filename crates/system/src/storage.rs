//! Atomic configuration edits and process-scoped advisory locks for rollout writers.
//! Config editing adapted from OpenAI Codex rust-v0.180.0, core/src/config/edit.rs
//! (Apache-2.0). The JSONL representation and replay logic live in TypeScript.
pub(crate) mod migrate;
use crate::config::endpoint;
use crate::mcp::Servers;
use anyhow::{Context, Result, bail, ensure};
use codex_protocol::ThreadId;
use codex_rollout::{WriterLockCoordinator, WriterLockGuard};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::fs::{File, OpenOptions};
use std::io::{Read, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock};
use tempfile::NamedTempFile;
use toml_edit::{ArrayOfTables, DocumentMut, Item, Table, value};

#[derive(Default)]
struct Leases {
    files: HashMap<PathBuf, File>,
    threads: HashMap<PathBuf, WriterLockGuard>,
}
#[derive(Default)]
pub struct Writers {
    leases: Mutex<Leases>,
    coordinator: OnceLock<Arc<WriterLockCoordinator>>,
}

fn open_private(path: &Path) -> std::io::Result<File> {
    OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
}
impl Writers {
    pub fn request(&self, home: &Path, method: &str, args: Value) -> Result<Value> {
        let path = Path::new(args["path"].as_str().context("missing session path")?);
        let mut leases = self
            .leases
            .lock()
            .map_err(|_| anyhow::anyhow!("session lock unavailable"))?;
        let Leases {
            files: writers,
            threads,
        } = &mut *leases;
        if method.starts_with("daemon/") {
            ensure!(
                path == home.join("app-server-daemon"),
                "invalid daemon root"
            );
            if method == "daemon/release" {
                writers.remove(path);
                return Ok(Value::Null);
            }
            let dir = open_private(path)?;
            ensure!(dir.metadata()?.is_dir(), "invalid daemon directory");
            if let Err(error) = dir.try_lock() {
                return match error {
                    std::fs::TryLockError::WouldBlock => Ok(Value::Bool(false)),
                    std::fs::TryLockError::Error(e) => Err(e.into()),
                };
            }
            writers.insert(path.to_owned(), dir);
            return Ok(Value::Bool(true));
        }
        if method.starts_with("plugins/") {
            ensure!(path == home.join("plugins"), "invalid plugin root");
            if method == "plugins/release" {
                writers.remove(path);
                return Ok(Value::Null);
            }
            let dir = open_private(path)?;
            ensure!(dir.metadata()?.is_dir(), "invalid plugin directory");
            dir.try_lock()
                .context("another plugin edit is in progress")?;
            writers.insert(path.to_owned(), dir);
            return Ok(Value::Bool(true));
        }
        if method.starts_with("memory/") {
            let rel = path.strip_prefix(home)?;
            let scope = path
                .file_name()
                .and_then(|name| name.to_str())
                .context("missing scope")?;
            ensure!(
                matches!(
                    rel.parent().and_then(Path::to_str),
                    Some("memories" | "memories_v2")
                ) && scope.len() == 64
                    && scope.bytes().all(|b| b.is_ascii_hexdigit()),
                "invalid memory scope"
            );
            if method == "memory/release" {
                writers.remove(path);
                return Ok(Value::Null);
            }
            ensure!(path.canonicalize()? == path, "invalid memory root");
            let dir = open_private(path)?;
            ensure!(dir.metadata()?.is_dir(), "invalid memory directory");
            match dir.try_lock() {
                Ok(()) => {
                    writers.insert(path.to_owned(), dir);
                    return Ok(Value::Bool(true));
                }
                Err(std::fs::TryLockError::WouldBlock) => return Ok(Value::Bool(false)),
                Err(e) => return Err(e.into()),
            }
        }
        if method == "session/release" {
            if let Some(new_path) = args["transfer_to"].as_str().map(Path::new) {
                ensure!(
                    writers.contains_key(new_path) && !threads.contains_key(new_path),
                    "invalid writer lock transfer"
                );
                // The replacement inode is already locked and published.
                // Transfer the stable thread lock without a release window.
                if let Some(guard) = threads.remove(path) {
                    threads.insert(new_path.to_owned(), guard);
                }
            } else {
                threads.remove(path);
            }
            writers.remove(path);
            return Ok(Value::Null);
        }
        ensure!(
            path.extension().is_some_and(|x| x == "jsonl")
                && path.canonicalize()?.starts_with(home.join("sessions")),
            "session outside private storage"
        );
        let file = open_private(path)?;
        ensure!(file.metadata()?.is_file(), "invalid session file");
        const BUSY: &str = "session already in use, fork it to continue separately";
        file.try_lock().context(BUSY)?;
        if let Some(stem) = path.file_stem().and_then(|s| s.to_str())
            && stem.starts_with("rollout-")
        {
            let suffix = stem
                .get(stem.len().saturating_sub(36)..)
                .context("invalid rollout file name")?;
            let id = ThreadId::from_string(suffix)?;
            let locks = self
                .coordinator
                .get_or_init(|| Arc::new(WriterLockCoordinator::new(home)));
            threads.insert(path.to_owned(), locks.acquire(id).context(BUSY)?);
        }
        writers.insert(path.to_owned(), file);
        Ok(Value::Null)
    }
}

// As in core/src/config/edit.rs, enabled is the absence of a disable
// override for this selector. Leave unrelated skills and comments in place.
fn skill_edit(doc: &mut DocumentMut, args: &Value) -> Result<()> {
    let enabled = args["enabled"].as_bool().context("expected enabled")?;
    let (key, selector) = match (&args["name"], &args["path"]) {
        (Value::String(name), Value::Null) if !name.trim().is_empty() => {
            ("name", name.trim().to_owned())
        }
        (Value::Null, Value::String(path)) if Path::new(path).is_absolute() => {
            let path = PathBuf::from(path);
            (
                "path",
                path.canonicalize()
                    .unwrap_or(path)
                    .to_string_lossy()
                    .into_owned(),
            )
        }
        _ => bail!("skills/config/write requires exactly one of path or name"),
    };
    if enabled && !doc.contains_key("skills") {
        return Ok(());
    }
    let skills = doc
        .entry("skills")
        .or_insert_with(|| {
            let mut table = Table::new();
            table.set_implicit(true);
            Item::Table(table)
        })
        .as_table_mut()
        .context("expected [skills]")?;
    if enabled && !skills.contains_key("config") {
        return Ok(());
    }
    let entries = skills
        .entry("config")
        .or_insert(Item::ArrayOfTables(ArrayOfTables::new()));
    if !entries.is_array_of_tables() {
        *entries = entries
            .clone()
            .into_array_of_tables()
            .map(Item::ArrayOfTables)
            .map_err(|_| anyhow::anyhow!("expected [[skills.config]]"))?;
    }
    let entries = entries
        .as_array_of_tables_mut()
        .context("invalid skills.config")?;
    let existing = entries
        .iter()
        .position(|row| row.get(key).and_then(Item::as_str) == Some(selector.as_str()));
    if enabled {
        if let Some(at) = existing {
            entries.remove(at);
            if entries.is_empty() {
                skills.remove("config");
            }
            if skills.is_empty() {
                doc.remove("skills");
            }
        }
    } else if let Some(at) = existing {
        entries
            .get_mut(at)
            .context("invalid skill override")?
            .insert("enabled", value(false));
    } else {
        let mut row = Table::new();
        row.insert(key, value(selector));
        row.insert("enabled", value(false));
        entries.push(row);
    }
    Ok(())
}

pub(super) fn read_user(home: &Path) -> Result<String> {
    Ok(read_layer(&home.join("config.toml"))?.unwrap_or_default())
}

pub(super) fn read_layer(path: &Path) -> Result<Option<String>> {
    let mut text = String::new();
    match open_private(path) {
        Ok(mut file) => {
            ensure!(file.metadata()?.is_file(), "invalid configuration path");
            file.read_to_string(&mut text)?;
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e.into()),
    }
    Ok(Some(text))
}

pub fn edit(
    home: &Path,
    root: &Path,
    main: Option<&Path>,
    method: &str,
    args: Value,
) -> Result<Value> {
    // The directory remains stable while the config inode changes at commit.
    let dir = File::open(home)?;
    dir.try_lock().context("configuration is being edited")?;
    let path = home.join("config.toml");
    let text = read_user(home)?;
    let mut doc = text
        .parse::<DocumentMut>()
        .map_err(|_| anyhow::anyhow!("invalid config.toml"))?;
    let mut result = Value::Null;
    match method {
        "config/batch" => {
            result = crate::config::document::batch(home, root, main, &mut doc, &args)?;
            if result.get("failure").is_some() {
                return Ok(result);
            }
        }
        "config/mcp" => {
            let name = args["name"].as_str().context("expected MCP name")?;
            let servers = doc
                .entry("mcp_servers")
                .or_insert(Item::Table(Table::new()))
                .as_table_mut()
                .context("expected [mcp_servers]")?;
            if args["entry"].is_null() {
                ensure!(servers.remove(name).is_some(), "unknown MCP server");
            } else {
                ensure!(!servers.contains_key(name), "MCP server already exists");
                let entry = &args["entry"];
                Servers::parse(&json!({"mcp_servers":{(name):entry}}))?;
                if let Some(url) = entry["url"].as_str() {
                    endpoint(url)?;
                }
                let rendered = toml::to_string(entry)?
                    .parse::<DocumentMut>()
                    .map_err(|_| anyhow::anyhow!("invalid MCP config"))?;
                servers.insert(name, Item::Table(rendered.into_table()));
            }
        }
        "config/skill" => skill_edit(&mut doc, &args)?,
        "config/trust" => {
            // --trust never replaces an explicit refusal. Check again inside
            // the writer lock, including the nearest repository's decision.
            if args["only_if_unset"] == true {
                let table: toml::Table = toml::from_str(&text)?;
                let config = serde_json::to_value(table)?;
                let cwd = args["cwd"].as_str().map(Path::new).unwrap_or(root);
                match crate::config::trust(&config, cwd, main)? {
                    Some(false) => bail!("project is marked as untrusted"),
                    Some(true) => return Ok(Value::Null),
                    None => {}
                }
            }
            let projects = doc
                .entry("projects")
                .or_insert(Item::Table(Table::new()))
                .as_table_mut()
                .context("expected [projects]")?;
            let current = projects
                .entry(root.to_str().context("invalid project path")?)
                .or_insert(Item::Table(Table::new()))
                .as_table_mut()
                .context("invalid project configuration")?;
            let level = if args["trusted"]
                .as_bool()
                .context("expected trust decision")?
            {
                "trusted"
            } else {
                "untrusted"
            };
            current.insert("trust_level", value(level));
        }
        _ => bail!("unknown configuration edit"),
    }
    let updated = doc.to_string();
    if method == "config/skill" {
        let cfg = toml::from_str::<toml::Table>(&updated)?;
        let skills: Option<codex_config::types::SkillsConfig> = cfg
            .get("skills")
            .cloned()
            .map(toml::Value::try_into)
            .transpose()?;
        result = json!(skills);
    }
    if updated == text {
        return Ok(result);
    }
    let mut tmp = NamedTempFile::new_in(home)?;
    tmp.write_all(updated.as_bytes())?;
    tmp.as_file().sync_all()?;
    tmp.persist(&path)?;
    dir.sync_all()?;
    Ok(result)
}
