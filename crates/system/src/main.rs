//! Private, one-client stdio adapter for the Codex system crates.
//! A request performs one primitive. There is no sampling or tool loop here.
mod api;
mod command;
mod config;
mod daemon;
mod export;
mod mcp;
mod patch;
mod permissions;
mod process;
mod search;
mod storage;
mod transport;
mod websocket;
mod worktree;

use anyhow::{Context, Result, bail, ensure};
use codex_arg0::Arg0DispatchPaths;
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::sync::{OnceCell, mpsc};
use tokio::task::JoinSet;
use tokio_util::sync::CancellationToken;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Request {
    id: u64,
    method: String,
    #[serde(default)]
    params: Value,
}

struct Host {
    paths: Arg0DispatchPaths,
    root: PathBuf,
    home: PathBuf,
    auth: OnceCell<codex_websocket_auth::WebsocketAuthPolicy>,
    settings: OnceCell<Mutex<Arc<config::Settings>>>,
    processes: process::Processes,
    searches: search::Searches,
    terminal: command::Terminal,
    writers: storage::Writers,
    sockets: websocket::Pool,
}

#[derive(Clone)]
struct Reply {
    id: u64,
    tx: mpsc::Sender<Value>,
}

impl Reply {
    async fn event(&self, event: Value) -> Result<()> {
        self.tx.send(json!({"id":self.id, "event":event})).await?;
        Ok(())
    }
}

impl Host {
    async fn handle(&self, req: Request, reply: &Reply) -> Result<Value> {
        let params = req.params;
        match req.method.as_str() {
            "initialize" => {
                let settings = config::Settings::load(&self.home, &self.root, params).await?;
                let res = settings.public.clone();
                self.settings
                    .set(Mutex::new(Arc::new(settings)))
                    .map_err(|_| anyhow::anyhow!("already initialized"))?;
                return Ok(res);
            }
            method @ ("daemon/acquire" | "daemon/release") => {
                return self.writers.request(&self.home, method, params);
            }
            method @ ("daemon/inspect" | "daemon/stop") => {
                return daemon::control(&self.home, method, params);
            }
            "transport/auth" => {
                self.auth
                    .set(transport::policy(params)?)
                    .map_err(|_| anyhow::anyhow!("listener already initialized"))?;
                return Ok(Value::Null);
            }
            "transport/authorize" => {
                return Ok(transport::authorized(
                    self.auth.get().context("missing listener")?,
                    params,
                ));
            }
            "login" => return api::login(&self.home, params, reply).await,
            "logout" => return api::logout(&self.home).await,
            "auth/status" => return api::status(&self.home).await,
            "auth/account" => return api::account(&self.home, params).await,
            _ => {}
        }
        let settings = self.settings.get().context("initialize must run first")?;
        // Snapshot one coherent set of rules per primitive. Never hold a
        // synchronous lock while streaming a response or awaiting a child.
        let snapshot = {
            let mut current = settings
                .lock()
                .map_err(|_| anyhow::anyhow!("settings unavailable"))?;
            if req.method == "mcp/configurePlugins" {
                // Only during initialization, before the host handles any
                // client requests. User-defined MCP servers retain priority.
                let settings = Arc::get_mut(&mut current).context("configuration in use")?;
                let mcp = Arc::get_mut(&mut settings.mcp).context("MCP in use")?;
                mcp.add_plugins(params)?;
                return Ok(mcp.describe());
            }
            if matches!(
                req.method.as_str(),
                "permissions/preview" | "permissions/select"
            ) {
                let changed = current.changed(&self.home, &self.root, params)?;
                let res = changed.permission_settings();
                if req.method == "permissions/select" {
                    *current = Arc::new(changed);
                }
                return Ok(res);
            }
            Arc::clone(&current)
        };
        let config = &snapshot;
        match req.method.as_str() {
            "config/read" => config::document::read(&self.home, &params),
            "storage/history-db" => Ok(config.databases.history_path()),
            "storage/nfs" => config.databases.nfs(params, reply).await,
            "storage/migrate-rollouts" => {
                storage::migrate::rollouts(self, config, params, reply).await
            }
            method @ ("config/mcp" | "config/trust" | "config/skill" | "config/batch") => {
                let main = if method == "config/batch" || method == "config/trust" {
                    worktree::main_checkout(&self.root).await
                } else {
                    None
                };
                storage::edit(&self.home, &self.root, main.as_deref(), method, params)
            }
            "models/cache" | "models/fetch" => {
                api::catalog::read(&self.home, config, params, req.method == "models/fetch").await
            }
            "account/limits" => api::usage::read(&self.home, config).await,
            "memory/scope" => api::memory_scope(&self.home, config).await,
            "redact" => {
                let values: Vec<String> = serde_json::from_value(params)?;
                Ok(json!(
                    values
                        .into_iter()
                        .map(codex_secrets::redact_secrets)
                        .collect::<Vec<_>>()
                ))
            }
            method @ ("session/acquire" | "session/release" | "memory/acquire"
            | "memory/release" | "plugins/acquire" | "plugins/release") => {
                self.writers.request(&self.home, method, params)
            }
            method @ ("responses/stream" | "responses/websocket") => {
                api::stream(self, config, params, reply, method == "responses/websocket").await
            }
            "files/matchText" => process::match_text(self, config, params).await,
            "files/search" => search::search(params).await,
            "files/watch" => self.searches.watch(params, reply).await,
            "files/update" => self.searches.update(params),
            "files/export" => tokio::task::spawn_blocking(move || export::save(params)).await?,
            "hook/match" => {
                let pattern = params["pattern"].as_str().context("missing hook matcher")?;
                let targets: Vec<String> = serde_json::from_value(params["targets"].clone())?;
                let re = regex::RegexBuilder::new(pattern)
                    .size_limit(1024 * 1024)
                    .build()
                    .context("invalid hook matcher")?;
                Ok(json!(targets.iter().any(|value| re.is_match(value))))
            }
            "hook/execute" => command::hook(self, config, params, reply).await,
            "process/stream" => self.terminal.run(self, config, params, reply).await,
            "process/control" => self.terminal.control(params).await,
            "process/inspect" => process::inspect(params, config),
            "process/exec" => self.processes.start(self, config, params, reply).await,
            "process/list" => Ok(self.processes.list()),
            "process/write" => self.processes.write(params).await,
            "process/close" => self.processes.close(params).await,
            "permissions/intersect" => permissions::intersect(self, config, params),
            "text/diff" => patch::lines(params).await,
            "patch/parse" => process::changes(self, config, params),
            "patch/apply" => process::apply(self, config, params).await,
            "image/read" | "audio/read" => {
                process::attachment(self, config, params, req.method == "audio/read").await
            }
            method if method.starts_with("worktree/") => {
                let home = self.home.clone();
                let cwd = self.root.clone();
                let denied = config.public["untrusted"] == true;
                let name = method.to_owned();
                tokio::task::spawn_blocking(move || {
                    worktree::request(&home, cwd, &name, params, denied)
                })
                .await?
            }
            method if method.starts_with("mcp/") => {
                config.mcp.request(&self.root, method, params, reply).await
            }
            _ => bail!("unknown system method"),
        }
    }
}

async fn serve(paths: Arg0DispatchPaths) -> Result<()> {
    if std::env::args_os()
        .nth(1)
        .is_some_and(|arg| arg == "--executor")
    {
        let options = std::env::args_os()
            .nth(2)
            .context("missing executor options")?;
        return transport::serve(paths, options.to_str().context("invalid executor options")?)
            .await;
    }
    let home = std::env::var_os("CODEX_HOME").context("missing private home")?;
    let host = Arc::new(Host {
        paths,
        root: std::env::current_dir()?.canonicalize()?,
        home: PathBuf::from(home).canonicalize()?,
        auth: OnceCell::new(),
        settings: OnceCell::new(),
        processes: process::Processes::default(),
        searches: search::Searches::default(),
        terminal: command::Terminal::default(),
        writers: storage::Writers::default(),
        sockets: websocket::Pool::default(),
    });
    let (tx, mut rx) = mpsc::channel::<Value>(64);
    let mut writer = tokio::spawn(async move {
        let mut stdout = tokio::io::stdout();
        while let Some(value) = rx.recv().await {
            let mut line = serde_json::to_vec(&value)?;
            line.push(b'\n');
            stdout.write_all(&line).await?;
            stdout.flush().await?;
        }
        Ok::<_, anyhow::Error>(())
    });
    let mut lines = BufReader::new(tokio::io::stdin()).lines();
    let mut jobs = JoinSet::new();
    let mut pending = HashMap::<u64, CancellationToken>::new();
    let mut last = 0;
    loop {
        tokio::select! {
            result = &mut writer => return result?,
            Some(done) = jobs.join_next(), if !jobs.is_empty() => { pending.remove(&done?); }
            line = lines.next_line() => {
                let Some(line) = line? else { break };
                ensure!(line.len() < 128 * 1024 * 1024, "request too large");
                let req: Request = serde_json::from_str(&line).context("invalid stdio frame")?;
                let id = req.id;
                if req.method == "cancel" {
                    if let Some(token) = pending.get(&id) { token.cancel(); }
                    continue;
                }
                ensure!(id > last && pending.len() < 128, "invalid request sequence");
                last = id;
                let token = CancellationToken::new();
                pending.insert(id, token.clone());
                let host = host.clone();
                let reply = Reply {id,tx:tx.clone()};
                jobs.spawn(async move {
                    let envelope = tokio::select! {
                        biased;
                        _ = token.cancelled() => json!({"id":id,"error":"interrupted"}),
                        result = host.handle(req, &reply) => match result {
                            Ok(result) => json!({"id":id, "result":result}),
                            Err(err) => json!({"id":id, "error":format!("{err:#}")}),
                        }
                    };
                    let _ = reply.tx.send(envelope).await;
                    id
                });
            }
        }
    }
    jobs.shutdown().await;
    if let Some(settings) = host.settings.get() {
        let mcp = settings
            .lock()
            .map_err(|_| anyhow::anyhow!("settings unavailable"))?
            .mcp
            .clone();
        mcp.close().await
    }
    drop(host);
    drop(tx);
    writer.await?
}

fn main() -> Result<()> {
    let mut args = std::env::args_os().skip(1);
    if let Some(arg) = args.next() {
        if arg == patch::ARG {
            return patch::child(args.next().is_some_and(|a| a == "--report"));
        }
        if arg == process::MATCH_TEXT {
            return process::match_text_child();
        }
    }
    codex_arg0::arg0_dispatch_or_else(serve)
}
