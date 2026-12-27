//! System primitives used by exec/src/worktree.rs and tui/src/worktree_browser.rs
//! in OpenAI Codex rust-v0.180.0. Conversation selection lives in TypeScript.
use anyhow::{Context, Result, bail, ensure};
use codex_exec_server::LOCAL_FS;
use codex_utils_absolute_path::AbsolutePathBuf;
use codex_worktree::{CreateWorktree, WorktreeManager, WorktreeSettings};
use serde_json::{Value, json};
use std::path::{Path, PathBuf};

/// A .git file by itself is never evidence of a trusted parent. The upstream
/// resolver checks the common directory and the checkout's reverse pointer.
pub async fn main_checkout(root: &Path) -> Option<PathBuf> {
    let repo = super::config::repository(root)?;
    if !repo.join(".git").symlink_metadata().ok()?.is_file() {
        return None;
    }
    let cwd = AbsolutePathBuf::from_absolute_path(root).ok()?;
    let checkout = codex_git_utils::discover_git_checkout(LOCAL_FS.as_ref(), &cwd).await?;
    if checkout.root.as_path() != repo {
        return None;
    }
    Some(checkout.trust_root?.into_path_buf())
}

fn manager(home: &Path) -> Result<WorktreeManager> {
    // Desktop owns the allocation root. Project, profile and CLI layers must
    // never redirect the checkout or its metadata to another directory.
    let table: toml::Table = toml::from_str(&crate::storage::read_user(home)?)
        .map_err(|_| anyhow::anyhow!("invalid config.toml"))?;
    let desktop = table
        .get("desktop")
        .map(|v| serde_json::from_value(serde_json::to_value(v)?))
        .transpose()?;
    Ok(WorktreeManager::new(WorktreeSettings::for_cli(
        home,
        desktop.as_ref(),
    )?))
}

/// A private-state exclusion must only make an exception for a checkout
/// registered by Git in this host's configured pool. Match the root as well
/// as the registered repository, even when the active cwd is a subdirectory.
pub fn private_checkout(
    home: &Path,
    root: &Path,
    main: Option<&Path>,
) -> Option<(PathBuf, PathBuf)> {
    if !root.starts_with(home) {
        return None;
    }
    let main = main?;
    let repo = crate::config::repository(root)?;
    let registered = manager(home).ok()?.list(main).ok()?;
    let tree = registered.into_iter().find(|tree| tree.root == repo)?;
    Some((tree.root, main.to_owned()))
}

pub fn request(
    home: &Path,
    cwd: PathBuf,
    method: &str,
    params: Value,
    denied: bool,
) -> Result<Value> {
    let manager = manager(home)?;
    let root = || -> Result<&Path> {
        Ok(Path::new(
            params["root"].as_str().context("expected checkout root")?,
        ))
    };
    match method {
        "worktree/create" => {
            ensure!(
                !denied,
                "--worktree requires a source that is not explicitly untrusted"
            );
            let base: Option<String> = serde_json::from_value(params["base"].clone())?;
            Ok(serde_json::to_value(manager.create(&CreateWorktree {
                source_cwd: cwd,
                base,
            })?)?)
        }
        "worktree/list" => {
            let mut result = Vec::new();
            for checkout in manager.list(&cwd)? {
                let owner = manager.owner(&checkout.root);
                result.push(json!({"checkout":checkout, "invalidOwner":owner.is_err(), "owner":owner.ok().flatten()}));
            }
            Ok(Value::Array(result))
        }
        "worktree/bind" => {
            let root = root()?;
            ensure!(
                cwd.starts_with(root) && manager.list(&cwd)?.iter().any(|tree| tree.root == root),
                "not running in the requested managed checkout"
            );
            let thread = params["threadId"].as_str().context("missing thread id")?;
            manager.bind_thread(root, thread)?;
            Ok(Value::Null)
        }
        "worktree/remove" => {
            ensure!(!denied, "worktree source is explicitly untrusted");
            let root = root()?;
            let expected: Option<String> = serde_json::from_value(params["owner"].clone())?;
            ensure!(
                manager.list(&cwd)?.iter().any(|tree| tree.root == root)
                    && manager.owner(root)? == expected,
                "worktree changed, refresh the list"
            );
            manager.remove(&cwd, root)?;
            Ok(Value::Null)
        }
        _ => bail!("unknown worktree operation"),
    }
}
