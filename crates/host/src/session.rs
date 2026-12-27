use crate::{
    Core, io,
    mcp::Server,
    store::{Config, Previous, Store, memory, team::Work},
    team::{Budget, Hub},
    workspace::Workspace,
};
use anyhow::{Context, Result, bail, ensure};
use cordiact_protocol::{
    Approval, Command, Mode, Permission, Provider, Reviewer, TAKEOVER_NOTICE, View, id, visible,
};
use serde_json::{Value, json};
use std::{
    sync::{
        Arc, OnceLock, RwLock,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::{
    process::Child,
    sync::{Mutex, Notify, oneshot},
    time::timeout,
};
use tokio_util::sync::CancellationToken;

const APPROVAL_TTL: Duration = Duration::from_secs(300);
struct Gate {
    approval: Approval,
    decision: oneshot::Sender<Option<CancellationToken>>,
}
#[derive(Clone)]
struct MemoryDisplay {
    turn: String,
    revision: u64,
    text: String,
    notes: Vec<memory::Note>,
}
struct Active {
    epoch: String,
    id: String,
    team: bool,
    cancel: CancellationToken,
}
struct Live {
    controller: Option<(String, String)>,
    authority: CancellationToken,
    epoch: String,
    phase: String,
    active: Option<Active>,
    pending: Option<Gate>,
    config: Config,
    // Deliberately outside Config so unrelated edits cannot persist this grant.
    full_access: bool,
    generation: String,
    mcp_names: Vec<String>,
    // The last explicitly requested memory page exists only for this
    // controller, until the next submission, handoff or change of scope.
    memory_page: Option<MemoryDisplay>,
}
impl Live {
    fn effective(&self) -> Config {
        let mut cfg = self.config.clone();
        if self.full_access {
            cfg.settings.permissions = Permission::Full;
            cfg.settings.mode = Mode::Code;
        }
        cfg
    }
    fn transfer(&mut self, next: Option<(String, String)>) {
        if std::mem::take(&mut self.full_access) && self.active.is_some() {
            self.cancel();
        }
        self.authority.cancel();
        self.authority = CancellationToken::new();
        self.memory_page = None;
        self.epoch = id();
        self.controller = next;
        if let Some(gate) = &mut self.pending {
            gate.approval.ticket = id();
        }
    }
    fn owner(&self, who: &str) -> bool {
        self.controller.as_ref().is_some_and(|p| p.0 == who)
    }
    fn idle(&self) -> Result<()> {
        ensure!(self.active.is_none(), "请等待本轮结束或先取消任务");
        Ok(())
    }
    fn cancel(&mut self) {
        if let Some(a) = &self.active {
            a.cancel.cancel();
        }
        self.pending = None;
        self.phase = "正在收尾".into();
    }
}
pub struct Session {
    pub core: Arc<Core>,
    pub workspace: Arc<Workspace>,
    pub store: Store,
    name: String,
    live: Mutex<Live>,
    changed: Notify,
    revision: AtomicU64,
    stream: RwLock<String>,
    pub mcp: Mutex<Option<Server>>,
    pub effects: Mutex<()>,
    pub hub: Hub,
}
pub struct Run {
    pub session: Arc<Session>,
    pub config: Config,
    pub id: String,
    pub cancel: CancellationToken,
    pub prompt: String,
    /// Original controller input, never the Agent's description of its task.
    pub user_request: Arc<str>,
    pub refused: AtomicBool,
    pub action: Option<String>,
    pub generation: String,
    pub member: Option<Work>,
    pub notes: OnceLock<memory::Effect>,
    pub listed_notes: OnceLock<Vec<memory::Note>>,
    pub budget: Arc<Budget>,
    pub failed: AtomicBool,
}
impl Session {
    pub fn new(
        core: Arc<Core>,
        workspace: Workspace,
        store: Store,
        mut config: Config,
        name: String,
    ) -> Self {
        // Migrate legacy mode-only sessions. Never restore an unrestricted grant.
        config.settings.permissions = match (config.settings.mode, config.settings.permissions) {
            (Mode::Plan, _) | (_, Permission::Full) => Permission::ReadOnly,
            (Mode::Code, Permission::ReadOnly) => Permission::Manual,
            (_, level) => level,
        };
        config.settings.mode = config.settings.permissions.mode();
        if config.settings.composition == Default::default() {
            config.catalog = core.runtime.default.clone();
        }
        Self {
            core,
            workspace: Arc::new(workspace),
            store,
            name,
            live: Mutex::new(Live {
                controller: None,
                authority: CancellationToken::new(),
                epoch: id(),
                phase: "就绪".into(),
                active: None,
                pending: None,
                config,
                full_access: false,
                generation: id(),
                mcp_names: vec![],
                memory_page: None,
            }),
            changed: Notify::new(),
            revision: AtomicU64::new(1),
            stream: RwLock::new(String::new()),
            mcp: Mutex::new(None),
            effects: Mutex::new(()),
            hub: Hub::default(),
        }
    }
    pub fn touch(&self) {
        self.revision.fetch_add(1, Ordering::Release);
        self.changed.notify_waiters();
    }
    pub async fn phase(&self, text: &str) {
        let mut state = self.live.lock().await;
        state.phase = text.into();
        self.touch();
    }
    pub fn delta(&self, delta: &str) {
        let mut stream = self.stream.write().unwrap();
        let part = visible(delta);
        let size = part.floor_char_boundary((64 * 1024usize).saturating_sub(stream.len()));
        if size > 0 {
            stream.push_str(&part[..size]);
            self.touch();
        }
    }
    pub fn clear_stream(&self) {
        self.stream.write().unwrap().clear();
        self.touch();
    }
    pub async fn clear_mcp(&self) {
        self.live.lock().await.mcp_names.clear();
        self.touch();
    }
    pub async fn attach(&self, who: &str, kind: &str, observe: bool) {
        let mut s = self.live.lock().await;
        if !observe && s.controller.is_none() {
            s.transfer(Some((who.into(), kind.into())));
            self.touch();
        }
    }
    pub async fn detach(&self, who: &str) {
        let mut s = self.live.lock().await;
        if s.owner(who) {
            self.revoke_connection(&mut s).await;
            s.transfer(None);
            self.core.auth.cancel_login(who);
            self.touch();
        }
    }
    async fn revoke_connection(&self, s: &mut Live) {
        if s.full_access && s.config.settings.mode == Mode::Plan {
            if s.active.is_some() {
                s.cancel();
            }
            *self.mcp.lock().await = None;
            s.mcp_names.clear();
        }
    }
    pub async fn takeover(&self, who: &str, kind: &str, epoch: &str) -> Result<Value> {
        let mut s = self.live.lock().await;
        ensure!(s.epoch == epoch, "控制端已变化，请刷新");
        if let Some((owner, _)) = &s.controller {
            self.core.auth.cancel_login(owner);
        }
        self.revoke_connection(&mut s).await;
        s.transfer(Some((who.into(), kind.into())));
        self.touch();
        Ok(json!({"info":TAKEOVER_NOTICE}))
    }
    pub async fn snapshot(&self, who: &str, since: &str) -> Result<Value> {
        let route;
        let page;
        let mut view = {
            let s = self.live.lock().await;
            let worker = self.core.runtime.pid(&s.generation);
            let revision = format!(
                "{}-{}-{}-{}-{}",
                s.generation,
                self.revision.load(Ordering::Acquire),
                self.core.revision.load(Ordering::Acquire),
                self.core.auth.revision(),
                worker.unwrap_or(0)
            );
            if revision == since {
                return Ok(Value::Null);
            }
            let owner = s.owner(who);
            route = s.config.route.clone();
            page = s
                .memory_page
                .as_ref()
                .filter(|p| owner && p.revision == self.core.revision.load(Ordering::Acquire))
                .cloned();
            View {
                revision,
                session: self.name.clone(),
                root: self.workspace.root.display().to_string(),
                owner,
                controller: s.controller.as_ref().map(|p| p.1.clone()),
                epoch: s.epoch.clone(),
                turn: s.active.as_ref().map(|a| a.id.clone()),
                phase: if s.controller.is_none() && s.active.is_some() {
                    "等待接管".into()
                } else {
                    s.phase.clone()
                },
                settings: s.effective().settings,
                reviewer_ready: s.config.reviewer_route_matches(&self.core.auth),
                sandbox: self.core.sandbox.status.clone(),
                plan: s.config.plan.clone(),
                account: self.core.auth.account(who),
                endpoint: self.core.auth.endpoint.clone(),
                generation: s.generation.clone(),
                catalog: s.config.catalog.clone(),
                builtins: self.core.runtime.default.plugins.clone(),
                installed: self.core.packages.installed(),
                pending: s.pending.as_ref().map(|g| {
                    let mut a = g.approval.clone();
                    if !owner {
                        a.ticket.clear();
                    }
                    a
                }),
                events: vec![],
                first_event_seq: None,
                stream: self.stream.read().unwrap().clone(),
                sessions: vec![],
                worker,
                mcp: s.mcp_names.clone(),
                memory: None,
                memory_notes: vec![],
                team: None,
            }
        };
        (view.events, view.first_event_seq) = self.store.event_page(None).await?;
        if let Some(page) = page
            && let Some(last) = view.events.last_mut()
            && last.turn == page.turn
        {
            last.text = page.text;
            view.memory_notes = page.notes;
        }
        if view.allows("memory") {
            view.memory = Some(self.store.memory_status(&route).await?);
        }
        if view.allows("team") {
            view.team = self.store.board(&route, None, true).await?;
        }
        view.sessions = self.store.sessions().await?;
        Ok(serde_json::to_value(view)?)
    }
    async fn reconfigure(&self, s: &mut Live, command: Command) -> Result<Value> {
        s.idle()?;
        let mut next = s.config.clone();
        let saved = next.settings.composition.clone();
        let installed = self.core.packages.installed();
        let composition = &mut next.settings.composition;
        let selected = &mut composition.extensions;
        let builtins = &self.core.runtime.default.plugins;
        match command {
            Command::Enable { ref package, .. } if package.starts_with("builtin:") => {
                let plugin = &package["builtin:".len()..];
                ensure!(builtins.iter().any(|id| id == plugin), "没有此发行插件");
                composition.disabled.retain(|id| id != plugin);
                if plugin == "coding" {
                    composition.no_loop = false;
                }
                ensure!(
                    composition != &saved,
                    "该发行插件已启用。请核对依赖或替代服务"
                );
            }
            Command::Enable { package, trust } => {
                ensure!(trust, "必须明确确认信任本机可执行插件");
                let new = installed
                    .iter()
                    .find(|p| p.key() == package)
                    .context("未找到对应归档，请核对版本和摘要")?;
                ensure!(
                    !builtins.contains(&new.id),
                    "扩展应使用独立 ID 并按所提供的服务替换发行插件"
                );
                selected.retain(|key| !installed.iter().any(|p| p.key() == *key && p.id == new.id));
                selected.push(package);
                if new.provides.iter().any(|name| name == "loop") {
                    composition.no_loop = false;
                }
            }
            Command::Disable { package } => {
                if let Some(plugin) = package
                    .as_deref()
                    .and_then(|key| key.strip_prefix("builtin:"))
                {
                    ensure!(builtins.iter().any(|id| id == plugin), "没有此发行插件");
                    ensure!(
                        !composition.disabled.iter().any(|id| id == plugin),
                        "该发行插件已停用"
                    );
                    composition.disabled.push(plugin.to_owned());
                    composition.disabled.sort();
                } else if let Some(key) = package {
                    selected.retain(|v| {
                        v != &key && !installed.iter().any(|p| p.key() == *v && p.id == key)
                    });
                    ensure!(*selected != saved.extensions, "插件未启用");
                } else {
                    *composition = Default::default();
                }
            }
            Command::Rollback { trust } => {
                ensure!(
                    trust,
                    "将重新加载上一组合的可执行代码，请用 /rollback --trust"
                );
                *composition = next
                    .previous
                    .take()
                    .context("没有上一套组合")?
                    .into_composition();
            }
            Command::NoLoop => composition.no_loop = true,
            Command::Reload => {}
            _ => bail!("无效插件操作"),
        }
        if *composition != saved {
            next.previous = Some(Previous::Composition(saved));
        }
        let generation = id();
        let runtime = &self.core.runtime;
        let mut slot = runtime
            .pool
            .try_lock()
            .context("另一个工作区正在使用 Agent，请稍后重试")?;
        let worker = runtime
            .ensure(&mut slot, &self.core.packages, &next.settings, &generation)
            .await?;
        next.catalog = worker.catalog.clone();
        if let Err(e) = self.store.configure(&next).await {
            runtime.release(&mut slot).await;
            return Err(e);
        }
        s.memory_page = None;
        self.cancel_learning();
        s.generation = generation;
        s.config = next;
        if s.config
            .settings
            .composition
            .disabled
            .iter()
            .any(|id| id == "cordihost")
        {
            let mut mcp = self.mcp.lock().await;
            if mcp.as_ref().is_some_and(|server| server.cordihost) {
                *mcp = None;
                s.mcp_names.clear();
            }
        }
        self.touch();
        Ok(json!({"info":"插件目录已更新"}))
    }
    pub async fn control(
        self: &Arc<Self>,
        who: &str,
        epoch: &str,
        command: Command,
    ) -> Result<Value> {
        let mut s = self.live.lock().await;
        ensure!(
            s.owner(who) && s.epoch == epoch,
            "只读或控制权已变化，请先接管"
        );
        match command {
            Command::Submit {
                key,
                prompt,
                action,
                generation,
                plan_revision,
            } => {
                ensure!(
                    key.len() <= 96
                        && !key.is_empty()
                        && prompt.len() <= 32768
                        && (!prompt.trim().is_empty() || action.is_some()),
                    "提交 ID 或任务内容无效"
                );
                let fingerprint = io::hash(serde_json::to_vec(&(&prompt, &action))?);
                if let Some(turn) = self
                    .store
                    .submitted(key.clone(), fingerprint.clone())
                    .await?
                {
                    return Ok(json!({"turn":turn,"duplicate":true}));
                }
                s.idle()?;
                ensure!(
                    plan_revision.as_deref().unwrap_or("0") == s.config.plan.revision,
                    "会话计划已更新，请核对后重新提交"
                );
                ensure!(
                    s.generation == generation,
                    "插件目录已变化，请刷新后重新提交"
                );
                let display = if let Some(a) = &action {
                    ensure!(
                        s.config.catalog.actions.iter().any(|v| v.id == *a),
                        "没有此动作"
                    );
                    if memory::management(Some(a)) {
                        format!("/{a}")
                    } else {
                        format!("/{a} {prompt}")
                    }
                } else {
                    ensure!(
                        s.config.catalog.has_loop,
                        "未装配 Agent 循环，可用 /disable 恢复默认组合"
                    );
                    prompt.clone()
                };
                self.workspace.check_root()?;
                let settings = &s.config.settings;
                let (_, route, cancel) =
                    self.core.auth.select(settings.provider, &settings.model)?;
                ensure!(
                    route == s.config.route,
                    "模型目的地或账号已变化，请重新选择模型"
                );
                let turn = self.store.begin(key, fingerprint, display.clone()).await?;
                s.memory_page = None;
                s.active = Some(Active {
                    epoch: s.epoch.clone(),
                    team: action.as_deref() == Some("team")
                        && matches!(prompt.split_whitespace().next(), Some("run" | "auto")),
                    id: turn.clone(),
                    cancel: cancel.clone(),
                });
                s.phase = "排队中".into();
                let auto_team = action.as_deref() == Some("team")
                    && prompt.split_whitespace().next() == Some("auto");
                let task = Run {
                    session: Arc::clone(self),
                    config: s.effective(),
                    id: turn.clone(),
                    cancel,
                    user_request: display.into(),
                    refused: AtomicBool::new(false),
                    prompt,
                    action,
                    generation,
                    member: None,
                    notes: OnceLock::new(),
                    listed_notes: OnceLock::new(),
                    budget: Arc::new(Budget::new(auto_team)),
                    failed: AtomicBool::new(false),
                };
                self.core.active.fetch_add(1, Ordering::AcqRel);
                self.touch();
                tokio::spawn(task.start());
                return Ok(json!({"turn":turn}));
            }
            Command::TeamSignal { turn, team, signal } => {
                ensure!(
                    s.active
                        .as_ref()
                        .is_some_and(|a| a.team && a.id == turn && !a.cancel.is_cancelled()),
                    "本轮团队任务已结束"
                );
                self.signal_team(&s.config.route, &turn, &team, signal)
                    .await?;
                return Ok(json!({"info":"已更新团队任务板"}));
            }
            Command::Decide { ticket, allow } => {
                let gate = s.pending.as_ref().context("审批已失效")?;
                ensure!(
                    gate.approval.ticket == ticket && !ticket.is_empty(),
                    "审批已更换，请重新核对"
                );
                ensure!(
                    s.active.as_ref().is_some_and(|a| !a.cancel.is_cancelled()),
                    "任务已取消"
                );
                let gate = s.pending.take().context("审批已消费")?;
                gate.decision
                    .send(allow.then(|| s.authority.child_token()))
                    .map_err(|_| anyhow::anyhow!("审批已过期"))?;
                s.phase = if allow { "正在复核" } else { "已拒绝" }.into();
            }
            Command::Cancel { turn } => {
                ensure!(
                    s.active.as_ref().is_some_and(|t| t.id == turn),
                    "该任务已结束"
                );
                s.cancel();
            }
            Command::SetPlan { base, text } => {
                s.idle()?;
                ensure!(
                    base == s.config.plan.revision,
                    "计划已在其他客户端更新，请重新打开后编辑"
                );
                let text = visible(text.trim());
                ensure!(text.len() <= 16 * 1024, "计划内容超过 16 KiB");
                ensure!(text != s.config.plan.text, "计划没有变化");
                let mut next = s.config.clone();
                next.plan.revision = base
                    .parse::<u64>()?
                    .checked_add(1)
                    .context("计划版本溢出")?
                    .to_string();
                next.plan.text = text;
                self.store.revise_plan(&next).await?;
                s.config = next;
            }
            Command::Mode { mode } => {
                let level = if mode == Mode::Plan {
                    Permission::ReadOnly
                } else {
                    Permission::Manual
                };
                self.set_permissions(&mut s, level, false).await?;
            }
            Command::Permissions { level, confirm } => {
                self.set_permissions(&mut s, level, confirm).await?;
            }
            Command::Reviewer { provider, model } => {
                s.idle()?;
                ensure!(
                    (provider == Provider::Offline) == model.is_empty(),
                    "请明确指定审批模型，或使用 /reviewer off"
                );
                let (model, route, _) = self.core.auth.select(provider, &model)?;
                let mut next = s.config.clone();
                next.settings.reviewer =
                    (provider != Provider::Offline).then_some(Reviewer { provider, model });
                next.reviewer_route = route;
                self.store.configure(&next).await?;
                s.config = next;
            }
            Command::Model { provider, model } => {
                s.idle()?;
                let (model, route, _) = self.core.auth.select(provider, &model)?;
                let mut next = s.config.clone();
                next.settings.provider = provider;
                next.settings.model = model;
                self.cancel_learning();
                next.route = route;
                s.memory_page = None;
                self.store.configure(&next).await?;
                s.config = next;
            }
            Command::Login { profile } => {
                let url = self.core.auth.login(who, profile).await?;
                return Ok(json!({"url":url}));
            }
            Command::LoginCancel => self.core.auth.cancel_login(who),
            Command::AcknowledgePlan { ticket } => self.core.auth.acknowledge(who, &ticket)?,
            Command::Logout => {
                self.cancel_learning();
                self.core.auth.logout()?;
                s.memory_page = None;
                if s.config.settings.provider == Provider::Chatgpt {
                    if s.active.is_some() {
                        s.cancel();
                    }
                    s.config.settings.provider = Provider::Offline;
                    s.config.settings.model.clear();
                    s.config.route.clear();
                    self.store.configure(&s.config).await?;
                }
            }
            Command::RefreshModels => {
                let auth = self.core.auth.clone();
                tokio::spawn(async move {
                    auth.refresh_models().await;
                });
            }
            Command::Install { source } => {
                drop(s);
                let package = self.core.packages.install(&source).await?;
                self.core.revision.fetch_add(1, Ordering::Release);
                return Ok(
                    json!({"info":format!("已安装，尚未启用  {} · {} · {}。执行插件具有本机用户权限，请核对来源和依赖。",package.key(),package.name,package.capabilities.join(", ")),"package":package}),
                );
            }
            Command::Mcp {
                program,
                args,
                trust,
            } => {
                s.idle()?;
                ensure!(
                    trust && (s.full_access || s.config.settings.mode == Mode::Code),
                    "启动 MCP 需要执行模式和明确的本机程序信任"
                );
                if program == cordiact_protocol::CORDI && args == ["mcp"] {
                    ensure!(
                        !s.config
                            .settings
                            .composition
                            .disabled
                            .iter()
                            .any(|id| id == "cordihost"),
                        "请先用 /enable builtin:cordihost 启用手机插件"
                    );
                }
                let server = timeout(
                    Duration::from_secs(12),
                    Server::start(&self.workspace, &program, &args),
                )
                .await
                .context("MCP 初始化超时")??;
                s.mcp_names = server.names();
                *self.mcp.lock().await = Some(server);
            }
            Command::McpStop => {
                if s.active.is_some() {
                    s.cancel();
                }
                s.mcp_names.clear();
                *self.mcp.lock().await = None;
            }
            other => {
                if matches!(other, Command::Disable { .. } | Command::NoLoop) && s.active.is_some()
                {
                    s.cancel();
                    self.touch();
                    loop {
                        let change = self.changed.notified();
                        drop(s);
                        timeout(Duration::from_secs(15), change)
                            .await
                            .context("任务仍在收尾，请稍后停用插件")?;
                        s = self.live.lock().await;
                        ensure!(s.owner(who) && s.epoch == epoch, "控制端已变化");
                        if s.active.is_none() {
                            break;
                        }
                    }
                }
                return self.reconfigure(&mut s, other).await;
            }
        }
        self.touch();
        Ok(Value::Null)
    }

    async fn set_permissions(&self, s: &mut Live, level: Permission, confirm: bool) -> Result<()> {
        s.idle()?;
        if level == Permission::Full {
            ensure!(confirm, "完全访问可读写项目外文件并联网，须明确确认");
            s.full_access = true;
        } else {
            let mut next = s.config.clone();
            next.settings.permissions = level;
            next.settings.mode = level.mode();
            self.store.configure(&next).await?;
            s.config = next;
            s.full_access = false;
            if level == Permission::ReadOnly {
                *self.mcp.lock().await = None;
                s.mcp_names.clear();
            }
        }
        Ok(())
    }
    pub async fn stop(&self) {
        let mut s = self.live.lock().await;
        self.cancel_learning();
        s.cancel();
        self.touch();
    }
}

impl Run {
    pub async fn controller(&self) -> Result<()> {
        let session = &self.session;
        loop {
            let wake = session.changed.notified();
            ensure!(!self.cancel.is_cancelled(), "已取消");
            if session.live.lock().await.controller.is_some() {
                return Ok(());
            }
            tokio::select! {
                _=self.cancel.cancelled()=>bail!("已取消"),
                r=timeout(APPROVAL_TTL,wake)=>r.context("等待接管超时")?,
            }
        }
    }
    /// Automatic grants belong to the controller that submitted this turn.
    pub async fn original_controller(&self) -> Option<CancellationToken> {
        let s = self.session.live.lock().await;
        (s.controller.is_some()
            && !self.cancel.is_cancelled()
            && s.active
                .as_ref()
                .is_some_and(|a| a.id == self.id && a.epoch == s.epoch))
        .then(|| s.authority.child_token())
    }

    pub async fn approve(
        &self,
        child: &mut Child,
        op: &str,
        title: &str,
        preview: String,
    ) -> Result<Option<CancellationToken>> {
        let session = &self.session;
        let (tx, rx) = oneshot::channel();
        let approval = Approval {
            ticket: id(),
            operation: op.to_owned(),
            title: title.into(),
            preview,
        };
        {
            let mut s = session.live.lock().await;
            ensure!(
                s.pending.is_none() && !self.cancel.is_cancelled(),
                "回合已关闭或有其他待审批事项"
            );
            s.pending = Some(Gate {
                approval,
                decision: tx,
            });
            s.phase = "等待审批".into();
            session.touch();
        }
        let allow = tokio::select! {
            biased;
            _=self.cancel.cancelled()=>None,
            _=child.wait()=>None,
            result=timeout(APPROVAL_TTL,rx)=>result.ok().and_then(Result::ok).flatten(),
        };
        let mut s = session.live.lock().await;
        s.pending = None;
        session.touch();
        ensure!(
            child.try_wait()?.is_none(),
            "Agent 在审批期间退出，已撤销本次操作"
        );
        Ok(allow.filter(|a| !a.is_cancelled() && !self.cancel.is_cancelled()))
    }

    async fn drive(&self) -> Result<String> {
        let s = &self.session;
        let runtime = &s.core.runtime;
        let mut slot = tokio::select! {
            _=self.cancel.cancelled()=>bail!("排队已取消"),
            slot=runtime.pool.lock()=>slot,
        };
        s.phase("加载 Agent").await;
        let worker = tokio::select! {
            biased;
            _ = self.cancel.cancelled() => bail!("已取消 Agent 启动"),
            result = runtime.ensure(
                &mut slot,
                &s.core.packages,
                &self.config.settings,
                &self.generation,
            ) => result?,
        };
        let result = worker.execute(self).await;
        if result.is_err() || self.cancel.is_cancelled() {
            if self.cancel.is_cancelled() {
                let _ = timeout(Duration::from_millis(100), worker.notify("turn.cancel")).await;
            }
            runtime.release(&mut slot).await;
        }
        result
    }
    async fn start(mut self) {
        let s = &self.session;
        let result = self.drive().await;
        let (kind, text) = if self.cancel.is_cancelled() {
            ("cancelled", "任务已取消，请核对已执行的操作。".into())
        } else {
            match result {
                Ok(text) => ("assistant", text),
                Err(e) => ("error", format!("{e:#}")),
            }
        };
        let page = memory::management(self.action.as_deref());
        let stored = if page {
            if kind == "assistant" {
                "已查看或管理本地记忆，内容仅临时显示。"
            } else {
                "本地记忆操作未完成。"
            }
        } else {
            &text
        };
        let route = if self.team_verb().is_some() {
            ""
        } else {
            &self.config.route
        };
        let notes = self.notes.take();
        let updated = notes.as_ref().is_some_and(|e| e.generate);
        let saved = s
            .store
            .finish(&self.id, kind, stored.to_owned(), route, notes)
            .await;
        let mut state = s.live.lock().await;
        let failed = saved.is_err();
        if let Ok(Some(job)) = saved {
            s.enqueue_learning(job, self.config.clone(), self.cancel.child_token());
        }
        if updated {
            s.core.revision.fetch_add(1, Ordering::AcqRel);
        }
        if page
            && !failed
            && state.config.route == self.config.route
            && state
                .active
                .as_ref()
                .is_some_and(|a| a.epoch == state.epoch)
        {
            state.memory_page = Some(MemoryDisplay {
                turn: self.id.clone(),
                revision: s.core.revision.load(Ordering::Acquire),
                text: visible(&text),
                notes: self.listed_notes.take().unwrap_or_default(),
            });
        }
        state.active = None;
        state.pending = None;
        state.phase = if failed {
            "回执写入失败，请检查磁盘"
        } else {
            match kind {
                "cancelled" => "已取消",
                "error" => "已停止",
                _ => "已完成",
            }
        }
        .into();
        s.clear_stream();
        s.core.active.fetch_sub(1, Ordering::AcqRel);
        s.touch();
    }
}
