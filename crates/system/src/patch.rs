//! Adapted from codex-rs/arg0/src/lib.rs and core/src/turn_diff_tracker.rs
//! in OpenAI Codex rust-v0.180.0 (Apache-2.0).
//! Return the committed delta from the sandbox. Never re-open edited paths
//! outside the sandbox to reconstruct an editor preview.
use anyhow::{Context, Result, ensure};
use codex_apply_patch::{AppliedPatchDelta, AppliedPatchFileChange};
use serde_json::{Value, json};
use std::io::{Read, Write};
use std::time::Duration;

pub const ARG: &str = "--cordiact-apply-patch";
pub const REPORT_LIMIT: usize = 8 * 1024 * 1024;

fn changes(delta: &AppliedPatchDelta) -> Option<Vec<Value>> {
    if !delta.is_exact() {
        return None;
    }
    let mut budget = REPORT_LIMIT;
    let mut result = Vec::new();
    for change in delta.changes() {
        let path = change.path.inferred_native_path_string();
        let (kind, target, before, overwritten, after) = match &change.change {
            AppliedPatchFileChange::Add {
                content,
                overwritten_content,
            } => (
                "add",
                None,
                overwritten_content.as_ref(),
                None,
                Some(content),
            ),
            AppliedPatchFileChange::Delete { content } => {
                ("delete", None, Some(content), None, None)
            }
            AppliedPatchFileChange::Update {
                move_path,
                old_content,
                overwritten_move_content,
                new_content,
            } => (
                "update",
                move_path.as_ref().map(|p| p.inferred_native_path_string()),
                Some(old_content),
                overwritten_move_content.as_ref(),
                Some(new_content),
            ),
        };
        for text in [Some(&path), target.as_ref(), before, overwritten, after]
            .into_iter()
            .flatten()
        {
            budget = budget.checked_sub(text.len())?;
        }
        budget = budget.checked_sub(100)?;
        result.push(json!({
            "path":path, "kind":kind, "target":target, "before":before,
            "overwritten":overwritten, "after":after
        }));
    }
    Some(result)
}

// This entry point runs inside the same sandbox as the upstream patch helper.
// Pipe the patch instead of putting the whole edit in argv (Linux MAX_ARG_STRLEN).
pub fn child(report: bool) -> Result<()> {
    let mut patch = String::new();
    std::io::stdin().read_to_string(&mut patch)?;
    let cwd = crate::permissions::uri(&std::env::current_dir()?)?;
    let mut stdout = Vec::new();
    let mut stderr = Vec::new();
    let applied = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?
        .block_on(codex_apply_patch::apply_patch(
            &patch,
            &cwd,
            &mut stdout,
            &mut stderr,
            codex_exec_server::LOCAL_FS.as_ref(),
            None,
        ));
    let ok = applied.is_ok();
    let delta = applied.unwrap_or_else(|e| e.into_parts().1);
    stdout.append(&mut stderr);
    stdout.truncate(1024 * 1024);
    let output = String::from_utf8_lossy(&stdout);
    let edits = report.then(|| changes(&delta)).flatten();
    let mut encoded = serde_json::to_vec(&json!({"ok":ok,"output":output,"delta":edits}))?;
    if encoded.len() > REPORT_LIMIT {
        encoded = serde_json::to_vec(&json!({"ok":ok,"output":output,"delta":null}))?;
    }
    std::io::stdout().lock().write_all(&encoded)?;
    Ok(())
}

// A system primitive for the same bounded, line-oriented diff used by Codex.
// Ordering, rename tracking, presentation and turn lifetime are owned by TS.
pub async fn lines(params: Value) -> Result<Value> {
    tokio::task::spawn_blocking(move || {
        let old = params["old"].as_str().context("missing old text")?;
        let new = params["new"].as_str().context("missing new text")?;
        ensure!(old.len() + new.len() <= REPORT_LIMIT * 2, "diff too large");
        let mut config = similar::TextDiff::configure();
        config.timeout(Duration::from_millis(100));
        let diff = config.diff_lines(old, new);
        let mut rendered = diff.unified_diff();
        if let (Some(left), Some(right)) = (params["left"].as_str(), params["right"].as_str()) {
            rendered.context_radius(3).header(left, right);
        } else {
            rendered.context_radius(1);
        }
        Ok(Value::String(rendered.to_string()))
    })
    .await?
}
