//! OpenAI Codex rust-v0.181.0-alpha.32 codex-api/endpoint/models.rs and
//! models-manager/src/cache.rs. The caller chooses when to read or refresh.
//! Only explicitly configured, same-origin catalogs use this transport.
use super::{Settings, authorize, transport_provider};
use anyhow::{Context, Result, anyhow, ensure};
use codex_api::{ModelsClient, ReqwestTransport};
use codex_protocol::openai_models::ModelsResponse;
use http::{HeaderMap, HeaderValue, header::AUTHORIZATION};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{io::Read, os::unix::fs::OpenOptionsExt, path::Path, sync::Arc, time::Duration};

// The upstream catalog identity uses the whole client version and strips the
// prerelease suffix from rust-v release builds.
const VERSION: &str = "0.181.0";
const LIMIT: usize = 32 * 1024 * 1024;

#[derive(Serialize, Deserialize)]
struct Snapshot {
    fetched_at: String,
    etag: Option<String>,
    client_version: String,
    identity: String,
    #[serde(flatten)]
    catalog: ModelsResponse,
}

fn cached(path: &Path, identity: &str) -> Result<Snapshot> {
    let file = std::fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    let stat = file.metadata()?;
    ensure!(
        stat.is_file() && stat.len() <= LIMIT as u64,
        "invalid cache"
    );
    let entry: Snapshot = serde_json::from_reader(file.take(LIMIT as u64))?;
    ensure!(
        entry.client_version == VERSION && entry.identity == identity,
        "different provider"
    );
    Ok(entry)
}

fn store(home: &Path, path: &Path, snapshot: &Snapshot) -> Result<()> {
    let mut temp = tempfile::NamedTempFile::new_in(home)?;
    serde_json::to_writer(&mut temp, snapshot)?;
    ensure!(
        temp.as_file().metadata()?.len() <= LIMIT as u64,
        "catalog too large"
    );
    temp.as_file().sync_all()?;
    temp.persist(path)?;
    Ok(())
}

pub async fn read(home: &Path, config: &Settings, params: Value, fetch: bool) -> Result<Value> {
    let catalog = config
        .catalog_url
        .as_deref()
        .context("no explicit model catalog")?;
    let originator = params["originator"].as_str().unwrap_or("cordiact");
    ensure!(originator.len() <= 256, "invalid catalog originator");
    let mut headers = HeaderMap::new();
    headers.insert("originator", HeaderValue::from_str(originator)?);
    let (url, auth) = authorize(home, config).await?;
    let mut provider = transport_provider(config, url);
    provider.retry.max_attempts = 0;
    let request_url =
        ModelsClient::<ReqwestTransport>::catalog_request_url(&provider, catalog, VERSION)
            .map_err(|_| anyhow!("invalid model_catalog_url"))?;
    // Opaque identity also separates key rotations. Never serialize credentials or URLs.
    let mut digest = Sha256::new();
    digest.update(serde_json::to_vec(&(
        &provider.name,
        &provider.base_url,
        &request_url,
        originator,
    ))?);
    if let Some(value) = auth.0.get(AUTHORIZATION) {
        digest.update(value.as_bytes());
    }
    let identity = format!("{:x}", digest.finalize());
    let path = home.join("models_cache.json");
    if !fetch {
        return Ok(match cached(&path, &identity) {
            Ok(entry) => {
                let mut data = serde_json::to_value(entry.catalog)?;
                data["fetched_at"] = json!(entry.fetched_at);
                data
            }
            Err(_) => Value::Null,
        });
    }
    let client = ModelsClient::new(
        ReqwestTransport::new(config.http.clone()),
        provider,
        Arc::new(auth),
    );
    let (models, etag) = tokio::time::timeout(
        Duration::from_secs(5),
        client.list_models(request_url, headers, Some(LIMIT)),
    )
    .await
    .map_err(|_| anyhow!("model catalog request timed out"))?
    .map_err(|_| anyhow!("model catalog request failed"))?;
    let snapshot = Snapshot {
        fetched_at: params["fetched_at"]
            .as_str()
            .context("missing fetch time")?
            .into(),
        etag,
        client_version: VERSION.into(),
        identity,
        catalog: ModelsResponse { models },
    };
    // A read-only home cannot prevent a live model listing.
    let _ = store(home, &path, &snapshot);
    Ok(serde_json::to_value(snapshot.catalog)?)
}
