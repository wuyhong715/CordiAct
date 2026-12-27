//! Port of OpenAI Codex rust-v0.180.0 core/src/config/mod.rs::load_catalog_json.
//! The pinned protocol validates nested fields and normalizes legacy base instructions.
//! Ordering, visibility, default selection and model dispatch belong to TypeScript.
use anyhow::{Context, Result, ensure};
use codex_protocol::openai_models::ModelsResponse;
use serde_json::Value;
use std::io::Read;
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;

pub(super) fn load(base: &Path, configured: &Value) -> Result<Option<ModelsResponse>> {
    if configured.is_null() {
        return Ok(None);
    }
    let name = configured
        .as_str()
        .context("model_catalog_json must be a path")?;
    let path = base.join(name);
    let file = std::fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NONBLOCK)
        .open(&path)
        .with_context(|| {
            format!(
                "failed to open model_catalog_json path `{}`",
                path.display()
            )
        })?;
    ensure!(
        file.metadata()?.is_file(),
        "expected a model_catalog_json file"
    );
    let mut bytes = Vec::new();
    const LIMIT: u64 = 32 * 1024 * 1024;
    file.take(LIMIT + 1).read_to_end(&mut bytes)?;
    ensure!(
        bytes.len() <= LIMIT as usize,
        "model_catalog_json exceeds 32 MiB"
    );
    let result: ModelsResponse = serde_json::from_slice(&bytes).with_context(|| {
        format!(
            "failed to parse model_catalog_json path `{}` as JSON",
            path.display()
        )
    })?;
    ensure!(
        !result.models.is_empty(),
        "model_catalog_json path `{}` must contain at least one model",
        path.display()
    );
    Ok(Some(result))
}
