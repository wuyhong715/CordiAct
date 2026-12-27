// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/codex-mcp/src/rmcp_client.rs
// and codex-rs/rmcp-client (Apache-2.0). The TS layer owns discovery and routing.
mod inputs;
mod oauth;
use crate::{Reply, config::endpoint};
use anyhow::{Context, Result, bail, ensure};
use codex_config::types::{McpServerConfig, McpServerTransportConfig, OAuthCredentialsStoreMode};
use codex_exec_server::RouteAwareHttpClient;
use codex_http_client::{HttpClientFactory, OutboundProxyPolicy};
use codex_rmcp_client::{LocalStdioServerLauncher, RmcpClient};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::{env, path::Path, sync::Arc, time::Duration};
use tokio::sync::OnceCell;

pub struct Servers(BTreeMap<String, Server>, oauth::Options);
struct Connection {
    client: RmcpClient,
    info: Value,
}
struct Server {
    config: McpServerConfig,
    client: OnceCell<Connection>,
    inputs: Arc<inputs::Inputs>,
    auth: oauth::Options,
    redirects: oauth::Redirects,
}

impl Servers {
    pub fn parse(value: &Value) -> Result<Self> {
        let mut servers = BTreeMap::new();
        let auth = oauth::Options::parse(value)?;
        if let Some(config) = value["mcp_servers"].as_object() {
            for (name, entry) in config {
                ensure!(
                    !name.is_empty()
                        && name.len() <= 64
                        && name
                            .bytes()
                            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_')),
                    "invalid MCP server name"
                );
                let config: McpServerConfig = serde_json::from_value(entry.clone())
                    .map_err(|_| anyhow::anyhow!("invalid mcp_servers.{name} configuration"))?;
                servers.insert(
                    name.clone(),
                    Server {
                        config,
                        client: OnceCell::new(),
                        inputs: Arc::default(),
                        auth: auth.clone(),
                        redirects: Default::default(),
                    },
                );
            }
        }
        Ok(Self(servers, auth))
    }
    pub fn add_plugins(&mut self, entries: Value) -> Result<()> {
        let entries = entries.as_object().context("invalid plugin MCP settings")?;
        for (name, entry) in entries {
            if self.0.contains_key(name) {
                continue;
            }
            let Ok(mut parsed) = Self::parse(&json!({"mcp_servers":{(name):entry}})) else {
                continue;
            };
            if let Some(mut server) = parsed.0.remove(name) {
                server.auth = self.1.clone();
                self.0.insert(name.clone(), server);
            }
        }
        Ok(())
    }
    pub fn describe(&self) -> Value {
        Value::Array(self.0.iter().map(|(name,server)|{
            let c=&server.config;
            let transport=match c.transport{
                McpServerTransportConfig::Stdio{..}=>"stdio",
                McpServerTransportConfig::StreamableHttp{..}=>"streamable_http",
            };
            json!({"name":name,"transport":transport,"enabled":c.enabled,"required":c.required,
                "parallel":c.supports_parallel_tool_calls,"approval":c.default_tools_approval_mode,
                "enabled_tools":c.enabled_tools,"disabled_tools":c.disabled_tools,"tools":c.tools})
        }).collect())
    }
    pub async fn request(
        &self,
        root: &Path,
        method: &str,
        params: Value,
        reply: &Reply,
    ) -> Result<Value> {
        if method == "mcp/discover" {
            return self.1.discover(&params).await;
        }
        if method == "mcp/describe" {
            return Ok(Value::Array(
                self.0
                    .iter()
                    .filter(|(name, _)| params["name"].as_str().is_none_or(|n| n == name.as_str()))
                    .map(|(name, s)| s.cli_description(name, params["name"].is_string()))
                    .collect(),
            ));
        }
        let name = params["server"].as_str().context("missing MCP server")?;

        let entry = self.0.get(name).context("unknown MCP server")?;
        ensure!(entry.config.enabled, "MCP server disabled");
        if matches!(method, "mcp/login" | "mcp/logout" | "mcp/authStatus") {
            return entry.oauth(name, method, &params, reply).await;
        }
        if method == "mcp/redirect" {
            return entry.redirects.submit(params);
        }
        if method == "mcp/answer" {
            return entry.inputs.answer(params);
        }
        let startup = entry
            .config
            .startup_timeout_sec
            .unwrap_or(Duration::from_secs(10));
        let Connection { client, info } = entry
            .client
            .get_or_try_init(|| async {
                tokio::time::timeout(startup, entry.connect(name, root, startup))
                    .await
                    .context("MCP initialization timed out")?
            })
            .await?;
        let timeout = Some(
            entry
                .config
                .tool_timeout_sec
                .unwrap_or(Duration::from_secs(60)),
        );
        let page = if let Some(cursor) = params["cursor"].as_str() {
            Some(serde_json::from_value(json!({"cursor":cursor}))?)
        } else {
            None
        };
        match method {
            "mcp/info" => Ok(info.clone()),
            "mcp/tools" => Ok(serde_json::to_value(
                client.list_tools(page, timeout).await?,
            )?),
            "mcp/resources" => Ok(serde_json::to_value(
                client.list_resources(page, timeout).await?,
            )?),
            "mcp/templates" => Ok(serde_json::to_value(
                client.list_resource_templates(page, timeout).await?,
            )?),
            "mcp/read" => {
                let uri = params["uri"].as_str().context("missing resource URI")?;
                let mut request = json!({"uri":uri});
                if let Some(meta) = params["meta"].as_object() {
                    request["_meta"] = Value::Object(meta.clone());
                }
                let req = serde_json::from_value(request)?;
                Ok(serde_json::to_value(
                    client.read_resource(req, timeout).await?,
                )?)
            }
            "mcp/call" => {
                let tool = params["tool"]
                    .as_str()
                    .context("missing MCP tool")?
                    .to_owned();
                let config = &entry.config;
                ensure!(
                    config
                        .enabled_tools
                        .as_ref()
                        .is_none_or(|list| list.contains(&tool))
                        && !config
                            .disabled_tools
                            .as_ref()
                            .is_some_and(|list| list.contains(&tool)),
                    "MCP tool disabled"
                );
                ensure!(params["arguments"].is_object(), "missing tool arguments");
                let operation = client.call_tool(
                    tool,
                    Some(params["arguments"].clone()),
                    |_| Ok(params.get("meta").filter(|v| v.is_object()).cloned()),
                    timeout,
                );
                let result = entry
                    .inputs
                    .during(reply, params["interactive"] == true, operation)
                    .await?;
                Ok(serde_json::to_value(result)?)
            }
            _ => bail!("unsupported MCP operation"),
        }
    }
    pub async fn close(&self) {
        for entry in self.0.values() {
            if let Some(connection) = entry.client.get() {
                connection.client.shutdown().await
            }
        }
    }
}

impl Server {
    async fn oauth(
        &self,
        name: &str,
        method: &str,
        params: &Value,
        reply: &Reply,
    ) -> Result<Value> {
        use codex_rmcp_client::{
            McpOAuthClientRegistration as Registration, StreamableHttpRedirectMode,
            delete_oauth_tokens, perform_oauth_login_return_url, stored_oauth_credentials,
        };
        let c = &self.config;
        let McpServerTransportConfig::StreamableHttp {
            url,
            bearer_token_env_var,
            http_headers,
            env_http_headers,
            http_headers_helper,
            ..
        } = &c.transport
        else {
            anyhow::bail!("OAuth is only supported for HTTP MCP servers")
        };
        endpoint(url)?;
        let name = c.oauth_credential_name(name);
        let store = self.auth.store;
        ensure!(
            store != OAuthCredentialsStoreMode::Disabled,
            "MCP OAuth credential storage is disabled"
        );
        if method == "mcp/logout" {
            let removed = delete_oauth_tokens(&name, url, store, Default::default()).await?;
            return Ok(json!({"removed":removed}));
        }
        if method == "mcp/authStatus" {
            let status = if bearer_token_env_var.is_some() {
                "bearerToken"
            } else if stored_oauth_credentials(&name, url, store, Default::default())?.is_some() {
                "oAuth"
            } else {
                "notLoggedIn"
            };
            return Ok(json!({"authStatus":status}));
        }
        ensure!(
            bearer_token_env_var.is_none() && http_headers_helper.is_none(),
            "OAuth is not available with an explicit bearer or header helper"
        );
        let registration = match params["registration"].as_str() {
            None | Some("auto") => Registration::Auto,
            Some("cimd") => Registration::Cimd,
            Some("dcr") => Registration::Dcr,
            _ => bail!("invalid MCP client registration"),
        };
        let scopes = serde_json::from_value::<Option<Vec<String>>>(params["scopes"].clone())?
            .or_else(|| c.scopes.clone())
            .unwrap_or_default();
        let timeout = params["timeoutSecs"].as_i64().unwrap_or(300);
        ensure!((1..=3600).contains(&timeout), "invalid OAuth timeout");
        let callback = c.oauth.as_ref().and_then(|o| o.callback_url.as_deref());
        let global = self.auth.callback.as_deref();
        let port = c.oauth_callback_port(self.auth.port);
        let factory = HttpClientFactory::new(OutboundProxyPolicy::ReqwestDefault);
        if params["manual"] == true {
            let result = codex_rmcp_client::perform_oauth_login_with_callback_input(
                &name,
                url,
                store,
                Default::default(),
                http_headers.clone(),
                env_http_headers.clone(),
                &scopes,
                c.oauth.as_ref(),
                registration,
                c.oauth_resource.as_deref(),
                port,
                callback,
                global,
                Arc::new(RouteAwareHttpClient::new(factory)),
                |url| self.redirects.receive(reply, url),
            )
            .await;
            result.map_err(|_| anyhow::anyhow!("MCP authorization did not complete"))?;
            return Ok(json!({}));
        }
        let login = perform_oauth_login_return_url(
            &name,
            url,
            store,
            Default::default(),
            http_headers.clone(),
            env_http_headers.clone(),
            &scopes,
            c.oauth.as_ref(),
            registration,
            c.oauth_resource.as_deref(),
            Some(timeout),
            port,
            callback,
            global,
            Arc::new(RouteAwareHttpClient::new(factory)),
            StreamableHttpRedirectMode::Disabled,
        )
        .await
        .map_err(|_| anyhow::anyhow!("could not initialize OAuth for MCP server"))?;
        reply
            .event(json!({"authorizationUrl":login.authorization_url()}))
            .await?;
        login
            .wait()
            .await
            .map_err(|_| anyhow::anyhow!("MCP authorization did not complete"))?;
        Ok(json!({}))
    }
    async fn connect(&self, name: &str, root: &Path, timeout: Duration) -> Result<Connection> {
        let client = match &self.config.transport {
            McpServerTransportConfig::Stdio {
                command,
                args,
                env,
                env_vars,
                cwd,
            } => {
                let launcher = Arc::new(LocalStdioServerLauncher::new(root.to_owned()));
                RmcpClient::new_stdio_client(
                    command.into(),
                    args.iter().map(Into::into).collect(),
                    env.as_ref()
                        .map(|map| map.iter().map(|(k, v)| (k.into(), v.into())).collect()),
                    env_vars,
                    cwd.clone().map(|p| p.into_string()),
                    launcher,
                )
                .await?
            }
            McpServerTransportConfig::StreamableHttp {
                url,
                bearer_token_env_var,
                http_headers,
                env_http_headers,
                http_headers_helper,
                ..
            } => {
                endpoint(url)?;
                ensure!(
                    http_headers_helper.is_none(),
                    "dynamic MCP header helpers are not supported"
                );
                let bearer = bearer_token_env_var
                    .as_deref()
                    .map(env::var)
                    .transpose()
                    .context("missing MCP bearer token")?;
                let factory = HttpClientFactory::new(OutboundProxyPolicy::ReqwestDefault);
                RmcpClient::new_streamable_http_client(
                    name,
                    url,
                    bearer,
                    http_headers.clone(),
                    env_http_headers.clone(),
                    self.auth.store,
                    Default::default(),
                    Arc::new(RouteAwareHttpClient::new(factory)),
                    None,
                )
                .await?
            }
        };
        let info = serde_json::from_value(json!({
           "protocolVersion":"2025-06-18","capabilities":{"elicitation":{"form":{},"url":{}}},
           "clientInfo":{"name":"cordiact","version":env!("CARGO_PKG_VERSION")}
        }))?;
        let peer = client
            .initialize(info, Some(timeout), self.inputs.handler())
            .await?;
        // Expose the origin only. A configured URL path, header list and
        // environment variable names can contain private routing information.
        let (origin, auth) = match &self.config.transport {
            McpServerTransportConfig::Stdio { .. } => (None, "unsupported"),
            McpServerTransportConfig::StreamableHttp {
                url,
                bearer_token_env_var,
                ..
            } => (
                Some(url::Url::parse(url)?.origin().ascii_serialization()),
                if bearer_token_env_var.is_some() {
                    "bearerToken"
                } else {
                    "unknown"
                },
            ),
        };
        Ok(Connection {
            client,
            info: json!({"serverInfo": peer.server_info,"serverCapabilities":peer.capabilities,
                "httpOrigin":origin,"authStatus":auth}),
        })
    }
}
