//! Read-only usage transport, adapted from OpenAI Codex rust-v0.180.0
//! account_processor.rs and usage_endpoint.rs. Keep account credentials and
//! provider URLs in the system process. No reserve opt-in or credit redemption.
use super::{Settings, authorize, manager, transport_provider};
use anyhow::{Result, anyhow, ensure};
use codex_api::ReqwestTransport;
use codex_backend_client::Client;
use http::HeaderMap;
use serde_json::{Value, json};
use std::{path::Path, sync::Arc, time::Duration};

pub async fn read(home: &Path, config: &Settings) -> Result<Value> {
    let request = async {
        if config.endpoint.is_some() {
            provider(home, config).await
        } else {
            chatgpt(home).await
        }
    };
    tokio::time::timeout(Duration::from_secs(5), request)
        .await
        .map_err(|_| anyhow!("usage request timed out"))?
}

async fn provider(home: &Path, config: &Settings) -> Result<Value> {
    let Some((usage_url, name)) = &config.usage else {
        return Ok(json!({"status":"unavailable"}));
    };
    // Only the explicitly selected provider's env_key is resolved here. The
    // config layer checks the origin, and the client refuses redirects.
    let (url, auth) = authorize(home, config)
        .await
        .map_err(|_| anyhow!("provider authentication required for usage"))?;
    let mut provider = transport_provider(config, url);
    provider.retry.max_attempts = 0;
    let spend = codex_api::get_current_user_usage(
        ReqwestTransport::new(config.http.clone()),
        provider,
        Arc::new(auth),
        usage_url.clone(),
    )
    .await
    .map_err(|_| anyhow!("provider usage request failed"))?;
    Ok(json!({
        "status":"ok",
        "snapshots":[{
            "limit_id":config.public["provider"],"limit_name":name,
            "individual_limit":{
                "unit":"usd","limit":spend.limit_usd.as_deref().unwrap_or("unlimited"),
                "used":spend.used_usd,"remaining_percent":100-spend.used_percent.unwrap_or(0),
                "resets_at":spend.resets_at
            },
            "spend_control_reached":spend.reached
        }]
    }))
}

async fn chatgpt(home: &Path) -> Result<Value> {
    if codex_login::read_openai_api_key_from_env().is_some() {
        return Ok(json!({"status":"apiKey"}));
    }
    let owner = manager(home).await;
    let Some((auth, factory)) = owner.auth_with_http_client_factory().await else {
        return Ok(json!({"status":"noAccount"}));
    };
    if !auth.is_chatgpt_auth() {
        return Ok(json!({"status":"apiKey"}));
    }
    // Only use the fixed public backend. Never send another deployment's
    // credentials to this endpoint.
    ensure!(
        !auth.is_fedramp_account(),
        "usage unavailable for this account"
    );
    let client = Client::from_auth_with_runtime_without_redirects(
        "https://chatgpt.com/backend-api",
        &auth,
        factory,
        None,
        &HeaderMap::new(),
    )
    .await
    .map_err(|_| anyhow!("could not initialize usage client"))?;
    let result = client
        .get_rate_limits_with_reset_credits()
        .await
        .map_err(|_| anyhow!("account usage request failed"))?;
    let current = manager(home).await.auth().await;
    let Some(active) = current.filter(|a| a.is_chatgpt_auth()) else {
        return Ok(json!({"status":"noAccount"}));
    };
    let account = auth.get_account_id();
    let user = auth.get_chatgpt_user_id();
    ensure!(
        (account.is_some() || user.is_some())
            && active.get_account_id() == account
            && active.get_chatgpt_user_id() == user
            && (result.account_id.is_none() || result.account_id == account)
            && (result.user_id.is_none() || result.user_id == user),
        "account changed during usage read"
    );
    let matched = result.account_id.is_some() && result.user_id.is_some();
    Ok(json!({
        "status":"ok",
        "snapshots":result.rate_limits,
        "ordinary_usage_allowed":result.ordinary_usage_allowed.filter(|_| matched),
        "available_count":result.rate_limit_reset_credits.map(|v| v.available_count),
        "account_id":result.account_id
    }))
}
