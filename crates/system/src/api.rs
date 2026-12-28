// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/cli/src/login.rs and
// codex-rs/codex-api/src/endpoint/responses.rs (Apache-2.0).
pub(super) mod catalog;
pub(super) mod usage;
use crate::{Host, Reply, config::Settings, websocket};
use anyhow::{Context, Result, bail, ensure};
use codex_api::{
    ApiError, AuthError, AuthProvider, Compression, Provider, ReqwestTransport, ResponseEvent,
    ResponseStream, ResponsesClient, ResponsesWebsocketClient, RetryConfig,
};
use codex_http_client::{HttpClientFactory, OutboundProxyPolicy, TransportError};
use codex_login::{self as login, AuthCredentialsStoreMode, AuthManager, AuthRouteConfig};
use futures::StreamExt;
use http::{HeaderMap, HeaderValue, header::AUTHORIZATION};
use serde_json::{Value, json};
use std::{env, path::Path, sync::Arc, time::Duration};

const FILE: AuthCredentialsStoreMode = AuthCredentialsStoreMode::File;

fn route() -> AuthRouteConfig {
    AuthRouteConfig::from_http_client_factory(HttpClientFactory::new(
        OutboundProxyPolicy::ReqwestDefault,
    ))
}

async fn manager(home: &Path) -> Arc<AuthManager> {
    AuthManager::shared(
        home.into(),
        true,
        FILE,
        None,
        None,
        Default::default(),
        route(),
    )
    .await
}

// Isolate memory by directory, provider endpoint and ChatGPT account without
// passing any credentials or account identifiers through the stdio protocol.
pub async fn memory_scope(home: &Path, config: &Settings) -> Result<Value> {
    use sha2::{Digest, Sha256};
    let mut account = None;
    if config.endpoint.is_none()
        && login::read_openai_api_key_from_env().is_none()
        && let Some(auth) = manager(home).await.auth().await
        && auth.is_chatgpt_auth()
    {
        let identity = (auth.get_account_id(), auth.get_chatgpt_user_id());
        ensure!(
            identity.0.is_some() || identity.1.is_some(),
            "missing account identity"
        );
        account = Some(identity);
    }
    let key = serde_json::to_vec(&(
        &config.public["root"],
        &config.public["provider"],
        &config.endpoint,
        &config.key_env,
        &account,
    ))?;
    Ok(json!({"scope":format!("{:x}",Sha256::digest(key)), "chatgpt":account.is_some()}))
}

pub async fn status(home: &Path) -> Result<Value> {
    let mode = if login::read_openai_api_key_from_env().is_some() {
        Some("api_key")
    } else {
        manager(home).await.auth().await.map(|a| {
            if a.is_chatgpt_auth() {
                "chatgpt"
            } else {
                "api_key"
            }
        })
    };
    Ok(json!({"mode":mode}))
}

// Only editor-facing account/read receives this metadata. Neither login
// state nor account fields belong in model input, logs, or tool responses.
pub async fn account(home: &Path, params: Value) -> Result<Value> {
    let api_key = json!({"account":{"type":"apiKey"},"userId":null});
    if login::read_openai_api_key_from_env().is_some() {
        return Ok(api_key);
    }
    let manager = manager(home).await;
    if params["refresh"] == true && manager.auth_cached().is_some_and(|a| a.is_chatgpt_auth()) {
        manager
            .refresh_token()
            .await
            .map_err(|_| anyhow::anyhow!("could not refresh account"))?;
    }
    Ok(match manager.auth().await {
        Some(auth) if auth.is_chatgpt_auth() => json!({
            "account": {
                "type":"chatgpt", "email":auth.get_account_email(),
                "planType":auth.account_plan_type().unwrap_or(codex_protocol::account::PlanType::Unknown),
                "workspaceName":null
            },
            "userId":auth.get_chatgpt_user_id(),
        }),
        Some(_) => api_key,
        None => json!({"account":null,"userId":null}),
    })
}

// Dropping the pending RPC alone does not stop the login crate's separate
// listener. Explicitly cancel it on abort, disconnect, and timeout.
struct LoginGuard(login::ShutdownHandle);

impl Drop for LoginGuard {
    fn drop(&mut self) {
        self.0.shutdown();
    }
}

pub async fn login(home: &Path, params: Value, reply: &Reply) -> Result<Value> {
    let mut options = login::ServerOptions::new(
        home.into(),
        login::CLIENT_ID.to_string(),
        None,
        FILE,
        Default::default(),
        route(),
    );
    match params["mode"].as_str() {
        Some("access_token") => {
            let key = params["key"]
                .as_str()
                .context("missing access token")?
                .trim();
            ensure!(
                !key.is_empty() && !key.chars().any(char::is_whitespace),
                "invalid access token"
            );
            login::login_with_access_token(
                home,
                key,
                FILE,
                None,
                None,
                Default::default(),
                &route(),
            )
            .await
            .map_err(|_| anyhow::anyhow!("could not sign in with access token"))?;
        }
        Some("api_key") => {
            let key = params["key"].as_str().context("missing key")?.trim();
            ensure!(
                !key.is_empty() && !key.chars().any(char::is_whitespace),
                "invalid API key"
            );
            login::login_with_api_key(home, key, FILE, Default::default())?;
        }
        Some("browser") => {
            options.open_browser = params["editor"] != true;
            options.codex_streamlined_login = params["streamlined"] == true;
            if params["hosted"] == true {
                options.login_success_page = login::LoginSuccessPage::Hosted {
                    url: login::CODEX_OPEN_APP_URL.parse()?,
                    app_brand: if params["brand"] == "chatgpt" {
                        login::LoginSuccessPageBrand::Chatgpt
                    } else {
                        login::LoginSuccessPageBrand::Codex
                    },
                };
            }
            let server = login::run_login_server(options)?;
            let _guard = LoginGuard(server.cancel_handle());
            reply
                .event(json!({"type":"browser", "url":server.auth_url}))
                .await?;
            let result = server.block_until_done_with_callback_result().await?;
            return Ok(
                json!({"onboardingEntrypoint":result.onboarding_entrypoint.map(|login::LoginOnboardingEntrypoint::LifeSciences| "life_sciences")}),
            );
        }
        Some("device") => {
            let code = login::request_device_code(&options).await?;
            reply
                .event(json!({"type":"device", "url":code.verification_url, "code":code.user_code}))
                .await?;
            login::complete_device_code_login(options, code).await?;
        }
        _ => bail!("invalid login method"),
    }
    Ok(Value::Null)
}

pub async fn logout(home: &Path) -> Result<Value> {
    Ok(json!({"removed":manager(home).await.logout_with_revoke().await?}))
}

struct Headers(HeaderMap);
impl AuthProvider for Headers {
    fn add_auth_headers(&self, headers: &mut HeaderMap) -> std::result::Result<(), AuthError> {
        headers.extend(self.0.clone());
        Ok(())
    }
}

fn bearer(headers: &mut HeaderMap, key: &str) -> Result<()> {
    let mut value =
        HeaderValue::from_str(&format!("Bearer {key}")).context("invalid bearer credential")?;
    value.set_sensitive(true);
    headers.insert(AUTHORIZATION, value);
    Ok(())
}

// Only the built-in routes can resolve login state. Never copy a signed request
// or a ChatGPT account header to a third-party deployment, including redirects.
async fn authorize(home: &Path, config: &Settings) -> Result<(String, Headers)> {
    let mut headers = HeaderMap::new();
    if let Some(url) = &config.endpoint {
        if let Some(key) = &config.key_env {
            let value =
                env::var(key).with_context(|| format!("set {key} for the selected provider"))?;
            ensure!(!value.is_empty(), "provider key is empty");
            bearer(&mut headers, &value)?;
        }
        return Ok((url.clone(), Headers(headers)));
    }
    let mut url = "https://api.openai.com/v1";
    if let Some(key) = login::read_openai_api_key_from_env() {
        bearer(&mut headers, &key)?;
    } else {
        let auth = manager(home)
            .await
            .auth()
            .await
            .context("run cordiact login or set OPENAI_API_KEY")?;
        bearer(&mut headers, &auth.get_token()?)?;
        if auth.is_chatgpt_auth() {
            url = "https://chatgpt.com/backend-api/codex";
            if let Some(id) = auth.get_account_id() {
                headers.insert("chatgpt-account-id", HeaderValue::from_str(&id)?);
            }
        }
    }
    Ok((url.to_owned(), Headers(headers)))
}

// Adapted from core/src/client.rs and core/src/responses_metadata.rs. The
// Responses cache key can differ from the session (for example Guardian).
// Only copy known, bounded compatibility fields into the transport.
fn response_headers(body: &Value) -> Result<HeaderMap> {
    let meta = &body["client_metadata"];
    let mut headers = codex_api::build_session_headers(
        meta["session_id"].as_str().map(str::to_owned),
        meta["thread_id"].as_str().map(str::to_owned),
    );
    headers.insert("originator", HeaderValue::from_static("cordiact"));
    if let Some(thread) = headers.get("thread-id").cloned() {
        headers.insert("x-client-request-id", thread);
    }
    for key in [
        "x-codex-window-id",
        "x-codex-parent-thread-id",
        "x-openai-subagent",
        "x-codex-turn-metadata",
    ] {
        if let Some(value) = meta[key].as_str()
            && value.len() <= 8192
            && value.is_ascii()
        {
            headers.insert(key, HeaderValue::from_str(value)?);
        }
    }
    Ok(headers)
}

// Avoid passing HTTP bodies, request metadata and credentials back to the client.
pub(super) fn translate(err: ApiError) -> anyhow::Error {
    match err {
        ApiError::Transport(TransportError::Http { status, .. }) | ApiError::Api { status, .. } => {
            anyhow::anyhow!("Responses HTTP {status}")
        }
        ApiError::Transport(
            TransportError::Timeout | TransportError::Connection(_) | TransportError::Network(_),
        )
        | ApiError::Stream(_)
        | ApiError::Retryable { .. } => anyhow::anyhow!("Responses stream disconnected"),
        ApiError::Transport(_) => anyhow::anyhow!("Responses transport failed"),
        ApiError::ContextWindowExceeded => anyhow::anyhow!("context window exceeded"),
        e => anyhow::anyhow!("{}", e.to_string().chars().take(768).collect::<String>()),
    }
}

fn transport_provider(config: &Settings, base_url: String) -> Provider {
    Provider {
        name: config.public["provider"]
            .as_str()
            .unwrap_or("openai")
            .into(),
        base_url,
        query_params: None,
        headers: HeaderMap::new(),
        retry: RetryConfig {
            max_attempts: config.retries,
            base_delay: Duration::from_millis(200),
            retry_429: false,
            retry_5xx: true,
            retry_transport: true,
        },
        stream_idle_timeout: Duration::from_millis(config.idle_ms),
    }
}

pub async fn stream(
    host: &Host,
    config: &Settings,
    mut body: Value,
    reply: &Reply,
    websocket: bool,
) -> Result<Value> {
    let continuation = if websocket {
        let frame: websocket::Frame = serde_json::from_value(body)?;
        body = frame.request;
        frame.continuation
    } else {
        None
    };
    ensure!(
        body["stream"] == true && body["store"] == false && body["input"].is_array(),
        "invalid Responses request"
    );
    let (base_url, auth) = authorize(&host.home, config).await?;
    let provider = transport_provider(config, base_url);
    let headers = response_headers(&body)?;
    if websocket {
        ensure!(
            config.public["websockets"] == true,
            "websockets are not enabled"
        );
        let owner = websocket::binding(&provider.base_url, &auth.0);
        let client = ResponsesWebsocketClient::new(provider, Arc::new(auth));
        return host
            .sockets
            .send(client, headers, body, continuation, owner, reply)
            .await;
    }
    let client = ResponsesClient::new(
        ReqwestTransport::new(config.http.clone()),
        provider,
        Arc::new(auth),
    );
    let stream = client
        .stream(body, headers, Compression::None, None)
        .await
        .map_err(translate)?;
    forward(stream, reply).await
}
pub(super) async fn forward(mut stream: ResponseStream, reply: &Reply) -> Result<Value> {
    while let Some(event) = stream.next().await {
        let event = match event.map_err(translate)? {
            ResponseEvent::RateLimits(snapshot) => {
                json!({"type":"limits", "snapshot":snapshot})
            }
            ResponseEvent::Created { response_id, .. } => {
                json!({"type":"created", "id":response_id})
            }
            ResponseEvent::ServerModel(model) => json!({"type":"model", "model":model}),
            ResponseEvent::OutputItemAdded(item) => {
                let item = serde_json::to_value(item)?;
                json!({"type":"added", "kind":item["type"],"id":item["id"],"phase":item["phase"]})
            }
            ResponseEvent::OutputTextDelta(delta) => json!({"type":"delta", "text":delta}),
            ResponseEvent::ReasoningSummaryPartAdded { summary_index } => {
                json!({"type":"summary_part","index":summary_index})
            }
            ResponseEvent::ReasoningSummaryDelta {
                delta,
                summary_index,
            } => {
                json!({"type":"summary_delta","text":delta,"index":summary_index})
            }
            ResponseEvent::OutputItemDone(item) => {
                let mut item = serde_json::to_value(item)?;
                if item["type"] == "reasoning"
                    && let Some(map) = item.as_object_mut()
                {
                    map.remove("content");
                }
                json!({"type":"item","item":item})
            }
            ResponseEvent::Completed {
                response_id,
                token_usage,
                interrupted,
                end_turn,
                ..
            } => {
                ensure!(!interrupted, "Responses interrupted by provider");
                return Ok(json!({"id":response_id, "usage":token_usage, "end_turn":end_turn}));
            }
            // Only public summary events are relayed. The authoritative text
            // is on OutputItemDone. Raw reasoning is never an event.
            _ => continue,
        };
        reply.event(event).await?;
    }
    bail!("Responses stream disconnected")
}
