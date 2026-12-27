//! Codex rust-v0.180.0 CLI MCP discovery and pasted-callback input.
//! Callback URLs and stored credentials never cross into conversation history.
use super::*;
use codex_rmcp_client::{
    McpOAuthCallbackMode, OAuthDiscoveryTimeout, StreamableHttpRedirectMode,
    discover_streamable_http_oauth, resolve_mcp_oauth_callback_url,
};
use std::sync::Mutex;
use tokio::sync::oneshot;

#[derive(Clone)]
pub(super) struct Options {
    pub store: OAuthCredentialsStoreMode,
    pub callback: Option<String>,
    pub port: Option<u16>,
}
impl Options {
    pub fn parse(config: &Value) -> Result<Self> {
        Ok(Self {
            store: serde_json::from_value::<Option<OAuthCredentialsStoreMode>>(
                config["mcp_oauth_credentials_store"].clone(),
            )?
            .unwrap_or(OAuthCredentialsStoreMode::File),
            callback: serde_json::from_value(config["mcp_oauth_callback_url"].clone())?,
            port: serde_json::from_value(config["mcp_oauth_callback_port"].clone())?,
        })
    }
    pub async fn discover(&self, p: &Value) -> Result<Value> {
        let url = p["url"].as_str().context("missing server URL")?;
        endpoint(url)?;
        let enabled = self.store != OAuthCredentialsStoreMode::Disabled;
        let registered = p["registered"] == true;
        let found = if enabled || registered {
            let factory = HttpClientFactory::new(OutboundProxyPolicy::ReqwestDefault);
            discover_streamable_http_oauth(
                url,
                None,
                None,
                Arc::new(RouteAwareHttpClient::new(factory)),
                OAuthDiscoveryTimeout::LOCAL,
                StreamableHttpRedirectMode::Disabled,
            )
            .await
            .ok()
            .flatten()
        } else {
            None
        };
        let mode = found
            .as_ref()
            .map_or(McpOAuthCallbackMode::CallbackSpecific, |f| f.callback_mode);
        let callback = registered
            .then(|| resolve_mcp_oauth_callback_url(url, self.callback.as_deref(), mode))
            .transpose()?;
        Ok(
            json!({"supported":enabled&&found.is_some(),"callback":callback,"scopes":found.and_then(|d|d.scopes_supported)}),
        )
    }
}

#[derive(Default)]
pub(super) struct Redirects(Mutex<Option<(u64, oneshot::Sender<String>)>>);

impl Redirects {
    pub async fn receive(&self, reply: &Reply, url: String) -> Result<String> {
        let (tx, rx) = oneshot::channel();
        {
            let mut slot = self
                .0
                .lock()
                .map_err(|_| anyhow::anyhow!("callback unavailable"))?;
            ensure!(
                slot.as_ref().is_none_or(|(_, tx)| tx.is_closed()),
                "already awaiting a callback"
            );
            *slot = Some((reply.id, tx));
        }
        reply
            .event(json!({"authorizationUrl":url,"callbackId":reply.id}))
            .await?;
        rx.await.context("callback cancelled")
    }

    pub fn submit(&self, p: Value) -> Result<Value> {
        let id = p["callbackId"].as_u64().context("missing callback id")?;
        let value = p["url"].as_str().context("missing callback")?;
        ensure!(value.len() <= 65536, "callback too large");
        let mut slot = self
            .0
            .lock()
            .map_err(|_| anyhow::anyhow!("callback unavailable"))?;
        ensure!(
            slot.as_ref().is_some_and(|(n, _)| *n == id),
            "no matching callback"
        );
        let (_, tx) = slot.take().context("no matching callback")?;
        tx.send(value.to_owned())
            .map_err(|_| anyhow::anyhow!("callback cancelled"))?;
        Ok(json!({}))
    }
}

impl Server {
    pub(super) fn cli_description(&self, name: &str, get: bool) -> Value {
        let c = &self.config;
        let (transport, status) = match &c.transport {
            McpServerTransportConfig::Stdio {
                command,
                args,
                env,
                env_vars,
                cwd,
            } => {
                let env = env.as_ref().map(|values| {
                    values
                        .keys()
                        .map(|k| (k, json!("<redacted>")))
                        .collect::<BTreeMap<_, _>>()
                });
                (
                    json!({"type":"stdio","command":command,"args":args,"env":env,"env_vars":env_vars,"cwd":cwd}),
                    "unsupported",
                )
            }
            McpServerTransportConfig::StreamableHttp {
                url,
                bearer_token_env_var,
                http_headers,
                env_http_headers,
                http_headers_helper,
                ..
            } => {
                let status = if bearer_token_env_var.is_some() {
                    "bearer_token"
                } else if self.auth.store == OAuthCredentialsStoreMode::Disabled {
                    "unsupported"
                } else if codex_rmcp_client::stored_oauth_credentials(
                    &c.oauth_credential_name(name),
                    url,
                    self.auth.store,
                    Default::default(),
                )
                .ok()
                .flatten()
                .is_some()
                {
                    "o_auth"
                } else {
                    "unknown"
                };
                (
                    json!({"type":"streamable_http","url":url,"bearer_token_env_var":bearer_token_env_var.as_ref().map(|_|"<redacted>"),
                    "http_headers":http_headers.as_ref().map(|_|"<redacted>"),"env_http_headers":env_http_headers.as_ref().map(|_|"<redacted>"),
                    "http_headers_helper_env_vars":null,"http_headers_helper":http_headers_helper.as_ref().map(|_|"<redacted>")}),
                    status,
                )
            }
        };
        let mut output = json!({"name":name,"enabled":c.enabled,"disabled_reason":c.disabled_reason.as_ref().map(ToString::to_string),
            "transport":transport,"startup_timeout_sec":c.startup_timeout_sec.map(|d|d.as_secs_f64()),
            "tool_timeout_sec":c.tool_timeout_sec.map(|d|d.as_secs_f64())});
        if get {
            output["enabled_tools"] = json!(c.enabled_tools);
            output["disabled_tools"] = json!(c.disabled_tools);
        } else {
            output["auth_status"] = json!(status)
        }
        output
    }
}
