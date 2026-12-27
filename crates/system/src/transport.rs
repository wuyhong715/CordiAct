//! Adapted from Codex rust-v0.180.0 exec-server-cli/src/command.rs.
//! The TS client selects the operation. Only the standalone executor and
//! incoming WebSocket authorization are hosted here.
use anyhow::{Context, Result, bail, ensure};
use codex_arg0::Arg0DispatchPaths;
use codex_exec_server::{self as executor, ExecServerRuntimeOptions};
use codex_http_client::{HttpClientFactory, OutboundProxyPolicy};
use codex_websocket_auth::{
    self as auth, WebsocketAuthArgs, WebsocketAuthCliMode, WebsocketAuthPolicy,
    WebsocketAuthSettings,
};
use http::{HeaderMap, HeaderValue, header::AUTHORIZATION};
use serde::Deserialize;
use serde_json::Value;
use std::path::PathBuf;

#[derive(Deserialize)]
#[serde(rename_all = "kebab-case", deny_unknown_fields)]
struct Auth {
    ws_auth: Option<String>,
    ws_token_file: Option<PathBuf>,
    ws_token_sha256: Option<String>,
    ws_shared_secret_file: Option<PathBuf>,
    ws_issuer: Option<String>,
    ws_audience: Option<String>,
    ws_max_clock_skew_seconds: Option<String>,
}

fn settings(params: Value) -> Result<WebsocketAuthSettings> {
    let options: Auth = serde_json::from_value(params)?;
    WebsocketAuthArgs {
        ws_auth: match options.ws_auth.as_deref() {
            Some("capability-token") => Some(WebsocketAuthCliMode::CapabilityToken),
            Some("signed-bearer-token") => Some(WebsocketAuthCliMode::SignedBearerToken),
            None => None,
            _ => bail!("invalid --ws-auth"),
        },
        ws_token_file: options.ws_token_file,
        ws_token_sha256: options.ws_token_sha256,
        ws_shared_secret_file: options.ws_shared_secret_file,
        ws_issuer: options.ws_issuer,
        ws_audience: options.ws_audience,
        ws_max_clock_skew_seconds: options
            .ws_max_clock_skew_seconds
            .map(|v| v.parse())
            .transpose()?,
    }
    .try_into_settings()
}

pub fn policy(params: Value) -> Result<WebsocketAuthPolicy> {
    Ok(auth::policy_from_settings(&settings(params)?)?)
}

pub fn authorized(policy: &WebsocketAuthPolicy, params: Value) -> Value {
    let mut headers = HeaderMap::new();
    if let Some(Ok(value)) = params["authorization"].as_str().map(HeaderValue::from_str) {
        headers.insert(AUTHORIZATION, value);
    }
    Value::Bool(auth::authorize_upgrade(&headers, policy).is_ok())
}

#[derive(Deserialize)]
#[serde(rename_all = "kebab-case", deny_unknown_fields)]
struct Local {
    listen: Option<String>,
    auth: Value,
    concurrent_requests: Option<String>,
    linux_sandbox_pid_namespace: Option<String>,
    linux_sandbox_transparent_tcp: Option<bool>,
    proxy_private_ips_via_upstream: Option<bool>,
    tcp_upstream_proxy: Option<String>,
    prefer_mxc: Option<bool>,
}

pub async fn serve(paths: Arg0DispatchPaths, arg: &str) -> Result<()> {
    let options: Local = serde_json::from_str(arg)?;
    let listen = options
        .listen
        .as_deref()
        .unwrap_or(executor::DEFAULT_LISTEN_URL);
    let auth = settings(options.auth)?;
    if let Some(address) = listen.strip_prefix("ws://") {
        let socket: std::net::SocketAddr = address.parse().context("expected ws://IP:PORT")?;
        ensure!(
            socket.ip().is_loopback() || auth.config.is_some(),
            "--ws-auth is required outside loopback"
        );
    } else {
        ensure!(
            auth.config.is_none(),
            "--ws-auth requires a WebSocket listener"
        );
    }
    let mode = options
        .concurrent_requests
        .as_deref()
        .unwrap_or("32")
        .parse()?;
    let mut runtime = ExecServerRuntimeOptions::from_optional_paths(
        paths.codex_self_exe,
        paths.codex_linux_sandbox_exe,
    )?;
    runtime.linux_sandbox_pid_namespace = options
        .linux_sandbox_pid_namespace
        .as_deref()
        .unwrap_or("isolate")
        .parse()
        .map_err(anyhow::Error::msg)?;
    runtime.linux_sandbox_transparent_tcp = options.linux_sandbox_transparent_tcp.unwrap_or(false);
    runtime.proxy_private_ips_via_upstream =
        options.proxy_private_ips_via_upstream.unwrap_or(false);
    runtime.tcp_upstream_proxy = options.tcp_upstream_proxy.map(|s| s.parse()).transpose()?;
    runtime.prefer_mxc = options.prefer_mxc;
    executor::run_main_with_telemetry(
        listen,
        runtime,
        Default::default(),
        HttpClientFactory::new(OutboundProxyPolicy::ReqwestDefault),
        mode,
        auth,
    )
    .await
    .map_err(anyhow::Error::from_boxed)
}
