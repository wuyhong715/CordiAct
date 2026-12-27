//! Streaming process adapter for the local Linux sandbox. Adapted from
//! OpenAI Codex rust-v0.180.0 app-server/src/command_exec.rs (Apache-2.0).
//! A client allocates a dedicated pipe per command, including its PTY controls.
use crate::{Host, Reply, config::Settings, permissions, process};
use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use codex_utils_pty::{ProcessHandle, TerminalSize};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    sync::{Arc, Weak},
};
use tokio::{
    sync::Mutex,
    time::{Duration, Instant, sleep_until},
};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Size {
    rows: u16,
    cols: u16,
}
impl Size {
    fn resize(&self, handle: &ProcessHandle) -> Result<()> {
        ensure!(self.rows > 0 && self.cols > 0, "invalid terminal size");
        handle.resize(TerminalSize {
            rows: self.rows,
            cols: self.cols,
        })
    }
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Launch {
    argv: Vec<String>,
    #[serde(default)]
    tty: bool,
    #[serde(default)]
    stdin_open: bool,
    size: Option<Size>,
    env: Option<HashMap<String, Option<String>>>,
}
#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
enum Control {
    Write {
        data: String,
        close: bool,
        #[serde(default)]
        wait: bool,
    },
    Resize {
        size: Size,
    },
    Terminate,
}

#[derive(Default)]
pub(super) struct Terminal(Mutex<Weak<ProcessHandle>>);

impl Terminal {
    pub async fn control(&self, params: Value) -> Result<Value> {
        let handle = self
            .0
            .lock()
            .await
            .upgrade()
            .context("command no longer running")?;
        match serde_json::from_value::<Control>(params)? {
            Control::Resize { size } => size.resize(&handle)?,
            Control::Terminate => handle.request_terminate(),
            Control::Write { data, close, wait } => {
                let bytes = STANDARD.decode(data).context("invalid base64 stdin")?;
                if !bytes.is_empty() {
                    let sender = handle.writer_sender();
                    if wait {
                        // The CLI forwards one chunk at a time. Backpressure must
                        // not discard piped input when a child reads slowly.
                        sender.send(bytes).await.context("stdin closed")?;
                    } else {
                        // An editor may need to send terminate on this same RPC
                        // connection, so report a full queue immediately.
                        sender.try_send(bytes).context("stdin closed or full")?;
                    }
                }
                if close {
                    handle.close_stdin();
                }
            }
        }
        Ok(json!({}))
    }
    pub async fn run(
        &self,
        host: &Host,
        config: &Settings,
        params: Value,
        reply: &Reply,
    ) -> Result<Value> {
        self.launch(host, config, serde_json::from_value(params)?, reply, None)
            .await
    }
    async fn launch(
        &self,
        host: &Host,
        config: &Settings,
        req: Launch,
        reply: &Reply,
        hook: Option<(Vec<u8>, Option<std::path::PathBuf>)>,
    ) -> Result<Value> {
        let policy = process::evaluate(&req.argv, config)?;
        ensure!(
            policy["decision"] == "allow",
            "command denied by execution policy"
        );
        let profile = if let Some((_, Some(root))) = &hook {
            permissions::plugin_hook(host, config, root)?
        } else {
            permissions::effective(host, config, false, &[])?
        };
        let mut active = self.0.lock().await;
        ensure!(
            active.upgrade().is_none(),
            "a foreground command is already running"
        );
        let mut child = process::launch(
            host,
            profile,
            &host.root,
            req.argv,
            req.tty,
            req.stdin_open,
            req.env.unwrap_or_default(),
        )
        .await?;
        let handle = Arc::new(child.session);
        if let Some(size) = req.size {
            size.resize(&handle)?;
        }
        *active = Arc::downgrade(&handle);
        drop(active);
        if let Some((data, _)) = hook {
            handle
                .writer_sender()
                .try_send(data)
                .map_err(|_| anyhow::anyhow!("hook input unavailable"))?;
            handle.close_stdin();
        } else {
            reply.event(json!({"type":"ready"})).await?;
        }
        let mut stdout_open = true;
        let mut stderr_open = true;
        let mut code = None;
        let mut deadline = Instant::now();
        while code.is_none() || stdout_open || stderr_open {
            let (stream, data) = tokio::select! {
                _=sleep_until(deadline),if code.is_some()=>break,
                result=&mut child.exit_rx,if code.is_none()=>{
                    code=Some(result.context("child lost its exit code")?);
                    deadline=Instant::now()+Duration::from_millis(500);
                    continue;
                }
                chunk=child.stdout_rx.recv(),if stdout_open=>{
                    stdout_open=chunk.is_some();
                    ("stdout",chunk)
                }
                chunk=child.stderr_rx.recv(),if stderr_open=>{
                    stderr_open=chunk.is_some();
                    ("stderr",chunk)
                }
            };
            if let Some(bytes) = data {
                reply
                    .event(json!({"type":stream,"data":STANDARD.encode(bytes)}))
                    .await?;
            }
        }
        Ok(json!({"exitCode":code.context("missing exit code")?}))
    }
}

// A hook gets a one-shot stream so neither it nor its input can race another
// live command's PTY. The caller has already checked the declaration and
// package fingerprints. Enforce the active thread policy independently.
pub(super) async fn hook(
    host: &Host,
    config: &Settings,
    params: Value,
    reply: &Reply,
) -> Result<Value> {
    ensure!(
        config.public["trusted"] == true && config.public["features"]["hooks"] != false,
        "hooks require a trusted project"
    );
    let command = params["command"].as_str().context("missing hook command")?;
    let root = params["plugin"].as_str().map(std::path::PathBuf::from);
    let mut env = HashMap::new();
    if let Some(root) = root.as_deref() {
        let path = root.to_str().context("invalid hook root")?;
        for key in ["CODEX_PLUGIN_ROOT", "CLAUDE_PLUGIN_ROOT"] {
            env.insert(key.to_string(), Some(path.to_owned()));
        }
    }
    let mut input = serde_json::to_vec(&params["input"])?;
    ensure!(input.len() <= 8 * 1024 * 1024, "hook input too large");
    input.push(b'\n');
    let req = Launch {
        argv: vec!["/bin/bash".into(), "-c".into(), command.into()],
        tty: false,
        stdin_open: true,
        size: None,
        env: Some(env),
    };
    Terminal::default()
        .launch(host, config, req, reply, Some((input, root)))
        .await
}
