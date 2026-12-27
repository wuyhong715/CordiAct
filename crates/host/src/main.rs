#![forbid(unsafe_code)]
mod auth;
mod io;
mod learning;
mod mcp;
mod model;
mod oauth;
mod operation;
mod plugins;
mod process;
mod review;
mod sandbox;
mod session;
mod store;
mod team;
mod worker;
mod workspace;

use anyhow::{Context, Result, ensure};
use clap::Parser;
use cordiact_protocol::{Paths, Request, VERSION, id, visible};
use rustix::process::geteuid;
use serde_json::{Value, json};
use session::Session;
use std::{
    collections::HashMap,
    fs::{self, File},
    os::unix::fs::{FileTypeExt, MetadataExt, PermissionsExt},
    path::PathBuf,
    sync::{
        Arc,
        atomic::{AtomicU64, AtomicUsize, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::{
    io::BufReader,
    net::{UnixListener, UnixStream},
    sync::{Mutex, Semaphore},
    task::JoinSet,
};

#[derive(Parser)]
#[command(version, about = "CordiAct 本地运行时")]
struct Args {
    #[arg(long, hide = true, conflicts_with_all = ["remember", "forget"])]
    probe: bool,
    /// 仅使用内存会话库，不会跨运行时重启恢复任务
    #[arg(long)]
    memory: bool,
    /// 今后将令牌写入属主可读的本地文件。仅在信任的系统用户下使用
    #[arg(long, conflicts_with = "forget")]
    remember: bool,
    /// 清除本地令牌并恢复为仅在内存中保存。远端撤销请先在客户端使用 /logout
    #[arg(long)]
    forget: bool,
    /// 没有客户端和活动任务时保留的秒数，0 表示常驻
    #[arg(long, default_value_t = 120)]
    idle_seconds: u64,
}
pub struct Core {
    auth: Arc<auth::Auth>,
    packages: plugins::Packages,
    runtime: worker::Runtime,
    learning: learning::Learning,
    sandbox: sandbox::Sandbox,
    active: AtomicUsize,
    revision: AtomicU64,
}
struct Host {
    core: Arc<Core>,
    db: store::Database,
    state: PathBuf,
    sessions: Mutex<HashMap<(String, String), Arc<Session>>>,
}
impl Host {
    async fn session(&self, root: PathBuf, name: String) -> Result<Arc<Session>> {
        ensure!(
            root.is_absolute() && root.as_os_str().len() <= 4096,
            "工作区路径无效"
        );
        ensure!(
            !name.trim().is_empty()
                && name.len() <= 96
                && visible(&name) == name
                && !name.contains('\n'),
            "会话名须在 1 至 96 字节以内"
        );
        let mut w = workspace::Workspace::open(&root)?;
        w.exclude_state(&self.state)?;
        let identity = w.identity()?;
        let key = (identity.clone(), name.clone());
        let mut map = self.sessions.lock().await;
        if let Some(s) = map.get(&key) {
            return Ok(s.clone());
        }
        if map.len() >= 128 {
            map.retain(|_, s| Arc::strong_count(s) > 1);
            ensure!(map.len() < 128, "同时打开的会话过多");
        }
        let initial = store::Config {
            catalog: self.core.runtime.default.clone(),
            ..Default::default()
        };
        let (store, cfg) = self.db.load(identity, name.clone(), initial).await?;
        let session = Arc::new(Session::new(self.core.clone(), w, store, cfg, name));
        map.insert(key, session.clone());
        self.core.revision.fetch_add(1, Ordering::Release);
        Ok(session)
    }
}
struct Connection {
    who: String,
    kind: String,
    session: Option<Arc<Session>>,
    host: Arc<Host>,
}
impl Connection {
    async fn detach(&mut self) {
        if let Some(s) = self.session.take() {
            s.detach(&self.who).await;
        }
    }
    async fn dispatch(&mut self, frame: Value) -> Result<Value> {
        let req: Request = serde_json::from_value(frame).context("客户端请求或字段无效")?;
        if let Request::Attach {
            version,
            root,
            session,
            client,
            observe,
        } = req
        {
            ensure!(
                version == VERSION,
                "客户端协议不兼容，请升级两个客户端与运行时"
            );
            ensure!(
                matches!(client.as_str(), "gui" | "tui" | "cli" | "client" | "test"),
                "未知客户端类型"
            );
            let next = self.host.session(root, session).await?;
            self.detach().await;
            if self.kind.is_empty() {
                self.kind = client;
            }
            next.attach(&self.who, &self.kind, observe).await;
            self.session = Some(next.clone());
            return next.snapshot(&self.who, "").await;
        }
        let s = self.session.as_ref().context("请先连接会话")?;
        match req {
            Request::Attach { .. } => unreachable!(),
            Request::Snapshot { revision } => s.snapshot(&self.who, &revision).await,
            Request::History { before } => Ok(serde_json::to_value(
                s.store
                    .events(if before.is_empty() {
                        None
                    } else {
                        Some(before.parse()?)
                    })
                    .await?,
            )?),
            Request::Takeover { epoch } => s.takeover(&self.who, &self.kind, &epoch).await,
            Request::Control { epoch, command } => s.control(&self.who, &epoch, command).await,
        }
    }
    async fn serve(&mut self, socket: UnixStream) -> Result<()> {
        let (read, mut write) = socket.into_split();
        let mut reader = BufReader::new(read);
        loop {
            let mut frame = io::read_frame(&mut reader).await?;
            let key = frame["id"].take();
            ensure!(
                key.as_str().is_some_and(|k| !k.is_empty() && k.len() <= 96),
                "无效 ID"
            );
            let object = frame.as_object_mut().context("请求不是对象")?;
            object.remove("jsonrpc");
            object.remove("id");
            let response = match self.dispatch(frame).await {
                Ok(result) => json!({"jsonrpc":"2.0","id":key,"result":result}),
                Err(e) => {
                    let s = visible(&format!("{e:#}"));
                    json!({"jsonrpc":"2.0","id":key,"error":{"code":-32000,"message":&s[..s.floor_char_boundary(2048)]}})
                }
            };
            io::write_frame(&mut write, &response).await?;
        }
    }
}

fn main() -> Result<()> {
    if std::env::args_os().nth(1).as_deref() == Some(std::ffi::OsStr::new(sandbox::ARG)) {
        sandbox::enter();
    }
    serve()
}

#[tokio::main(worker_threads = 2)]
async fn serve() -> Result<()> {
    let args = Args::parse();
    if args.probe {
        // A real handshake, with an empty temporary package store. Do this
        // before opening any per-user settings, tokens, projects or sockets.
        let temp = tempfile::tempdir()?;
        let packages = plugins::Packages::open(temp.path())?;
        let runtime = worker::Runtime::find()?;
        let mut slot = None;
        let worker = runtime
            .ensure(&mut slot, &packages, &Default::default(), "probe")
            .await?;
        ensure!(
            worker.catalog == runtime.default,
            "发行插件目录与 Agent 不一致"
        );
        runtime.release(&mut slot).await;
        println!(
            "{}",
            json!({
                "sandbox":sandbox::Sandbox::open(temp.path()).status,
                "node_major":26, "plugins":runtime.default.plugins.len(),
                "actions":runtime.default.actions.len(), "tools":runtime.default.tools.len()
            })
        );
        return Ok(());
    }
    let paths = Paths::discover()?;
    let lock = File::options()
        .create(true)
        .truncate(false)
        .read(true)
        .write(true)
        .open(paths.state.join("host.lock"))?;
    lock.try_lock().context("本用户已有运行时")?;
    if let Ok(meta) = paths.socket.symlink_metadata() {
        ensure!(
            meta.file_type().is_socket() && meta.uid() == geteuid().as_raw(),
            "已有非本用户的运行时文件"
        );
        fs::remove_file(&paths.socket)?;
    }
    let core = Arc::new(Core {
        auth: auth::Auth::open(&paths.state, args.remember, args.forget)?,
        packages: plugins::Packages::open(&paths.state)?,
        runtime: worker::Runtime::find()?,
        learning: learning::Learning::default(),
        sandbox: sandbox::Sandbox::open(&paths.state),
        active: AtomicUsize::new(0),
        revision: AtomicU64::new(0),
    });
    let db = store::Database::open(&paths.state.join("sessions.sqlite3"), args.memory)?;
    let host = Arc::new(Host {
        core,
        db,
        state: paths.state,
        sessions: Mutex::new(HashMap::new()),
    });
    let socket = UnixListener::bind(&paths.socket)?;
    fs::set_permissions(&paths.socket, fs::Permissions::from_mode(0o600))?;
    let mut stop = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())?;
    let mut interrupt = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::interrupt())?;
    let mut connections = JoinSet::new();
    let mut check = tokio::time::interval(Duration::from_secs(1));
    let mut idle = Instant::now();
    let limit = Arc::new(Semaphore::new(64));
    loop {
        tokio::select! {
            _=stop.recv()=>break,
            _=interrupt.recv()=>break,
            Some(_)=connections.join_next()=>{idle=Instant::now();},
            _=check.tick()=>{
                if !connections.is_empty()||host.core.active.load(Ordering::Acquire)>0{idle=Instant::now();}
                if args.idle_seconds!=0&&idle.elapsed().as_secs()>=args.idle_seconds{break;}
                let rt=&host.core.runtime;
                if let Ok(mut slot)=rt.pool.try_lock() && slot.as_mut().is_some_and(|w|w.child.try_wait().ok().flatten().is_some()){
                    rt.release(&mut slot).await;
                }
            }
            result=socket.accept()=>{
                let (socket,_)=result?;
                if !socket.peer_cred().is_ok_and(|peer|peer.uid()==geteuid().as_raw()){continue;}
                let Ok(permit)=limit.clone().try_acquire_owned()else{continue};
                let mut conn=Connection{who:id(),kind:String::new(),session:None,host:host.clone()};
                connections.spawn(async move{
                    let _permit=permit;
                    let _=conn.serve(socket).await;
                    conn.detach().await;
                });
            }
        }
    }
    drop(socket);
    let _ = fs::remove_file(&paths.socket);
    connections.abort_all();
    for s in host.sessions.lock().await.values() {
        s.stop().await;
    }
    let _ = tokio::time::timeout(Duration::from_secs(6), async {
        while host.core.active.load(Ordering::Acquire) > 0 {
            tokio::time::sleep(Duration::from_millis(30)).await;
        }
        let runtime = &host.core.runtime;
        let mut slot = runtime.pool.lock().await;
        runtime.release(&mut slot).await;
    })
    .await;
    Ok(())
}
