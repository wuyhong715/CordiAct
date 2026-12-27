#![forbid(unsafe_code)]
mod actions;
mod collaboration;
mod companion;
mod conversation;
mod design;
mod permissions;
mod screen;
mod settings;
use clap::Parser;
use collaboration::TeamTab;
use cordiact_protocol::{
    Appearance, Command, Event, Link, Notice, Permission, Project, Provider, Request,
    TAKEOVER_NOTICE, USAGE, View, id, input, open_browser, visible,
};
use design::Ui;
use iced::{
    Size, Subscription, Task, Theme, keyboard,
    widget::{operation, text_editor},
    window,
};
use std::path::Path;

#[derive(Parser, Clone)]
#[command(version, about = "CordiAct 图形工作台")]
struct Args {
    #[command(flatten)]
    project: Project,
    #[arg(long, hide = true)]
    check_display: bool,
}

#[derive(Clone, Debug, PartialEq)]
enum Pane {
    Chat,
    Memory,
    Team,
    Plugins,
    Account,
    Permissions,
    ConfirmFull,
    Reviewer,
    Login,
    Actions,
    Details,
    Help,
    Open,
    History,
    Text(String),
    Navigation,
}
#[derive(Clone, Debug)]
enum Msg {
    Poll,
    Resize(Size),
    Edit(text_editor::Action),
    Submit,
    Fill(String),
    Send(String),
    Pane(Pane),
    Cancel,
    Takeover,
    Arm,
    Welcome(String),
    Decide(String, bool),
    Permission(Permission),
    ReviewerProvider(Provider),
    ReviewerName(String),
    SaveReviewer,
    ClearReviewer,
    Usage,
    Copy(String),
    Copied(String, String),
    Theme,
    Sidebar,
    Query(String),
    Select(i32),
    Pick(String),
    Latest,
    MemorySettings,
    Dismiss,
    PluginTab(settings::PluginTab),
    TeamTab(TeamTab),
    Manage(String),
    CopyLogin,
    New,
    Open(String),
    Page(usize),
    Scroll(bool),
    Earlier,
    Retry,
    Escape,
}

struct Studio {
    project: Project,
    link: Link,
    data: View,
    editor: text_editor::Content,
    notice: String,
    closed: bool,
    pane: Pane,
    open: String,
    history: Vec<Event>,
    page: usize,
    review_started: Option<std::time::Instant>,
    width: f32,
    height: f32,
    follow: bool,
    appearance: Appearance,
    collapsed: bool,
    query: String,
    selected: usize,
    team_tab: TeamTab,
    plugin_tab: settings::PluginTab,
    memory_settings: bool,
    reviewer_provider: Provider,
    reviewer_name: String,
    refresh_notes: bool,
    copied: Option<(String, std::time::Instant)>,
}

impl Studio {
    fn new(project: Project, size: Size) -> (Self, Task<Msg>) {
        let (mut wake, events) = iced::futures::channel::mpsc::channel(1);
        let link = Link::notifying(project.clone(), "gui", move || {
            let _ = wake.try_send(());
        });
        (
            Self {
                link,
                project,
                data: View::default(),
                editor: text_editor::Content::new(),
                notice: String::new(),
                closed: false,
                pane: Pane::Chat,
                history: vec![],
                page: 0,
                review_started: None,
                width: size.width,
                height: size.height,
                open: String::new(),
                follow: true,
                appearance: Appearance::load(Appearance::Light),
                collapsed: false,
                query: String::new(),
                selected: 0,
                team_tab: TeamTab::Tasks,
                plugin_tab: settings::PluginTab::Extensions,
                memory_settings: false,
                reviewer_provider: Provider::Api,
                reviewer_name: String::new(),
                refresh_notes: false,
                copied: None,
            },
            Task::batch([operation::focus("prompt"), Task::run(events, |_| Msg::Poll)]),
        )
    }
    fn project_name(&self) -> String {
        Path::new(&self.data.root)
            .file_name()
            .and_then(|s| s.to_str())
            .map(visible)
            .unwrap_or_else(|| "工作区".into())
    }
    fn send(&mut self, request: anyhow::Result<Request>) {
        if let Err(error) = request.and_then(|r| self.link.send(r)) {
            self.notice = visible(&error.to_string());
        }
    }
    fn lines(&mut self, line: String, typed: bool) -> Task<Msg> {
        let v = &self.data;
        self.notice.clear();
        if line.trim() == "/edit-plan" {
            return self.update(Msg::Fill(v.edit_plan(&v.plan.text)));
        }
        if line.trim().is_empty() {
            return Task::none();
        }
        let message = match line.trim() {
            "/" => Some(Pane::Actions),
            "/account" => Some(Pane::Account),
            "/permissions" | "/sandbox" => Some(Pane::Permissions),
            "/reviewer" => Some(Pane::Reviewer),
            "/login-link" => Some(Pane::Login),
            "/plugins" => Some(Pane::Plugins),
            "/board" => Some(Pane::Team),
            "/team" if v.turn.is_some() => Some(Pane::Team),
            "/status" => Some(Pane::Details),
            "/help" => Some(Pane::Help),
            "/usage" => {
                if typed {
                    self.editor = text_editor::Content::new();
                }
                return self.update(Msg::Usage);
            }
            _ => None,
        };
        if let Some(pane) = message {
            if typed {
                self.editor = text_editor::Content::new();
            }
            return self.update(Msg::Pane(pane));
        }
        let result = if typed {
            self.link.submit(v, &line)
        } else {
            input(v, &line).and_then(|r| self.link.send(r))
        };
        if let Err(e) = result {
            self.notice = visible(&e.to_string());
            return Task::none();
        }
        if !line.trim().starts_with("/login ")
            && !matches!(
                line.trim(),
                "/models" | "/login" | "/logout" | "/login-cancel" | "/history"
            )
        {
            self.pane = Pane::Chat;
        }
        self.follow = true;
        Task::batch([operation::focus("prompt"), operation::snap_to_end("chat")])
    }
    fn tick(&mut self) -> Task<Msg> {
        let mut tasks = vec![];
        while let Some(notice) = self.link.poll() {
            match notice {
                Notice::View(view) => {
                    let active = &self.data;
                    let changed = active.session != view.session || active.root != view.root;
                    if changed {
                        self.project.workspace = (&view.root).into();
                        self.project.session = view.session.clone();
                        self.pane = Pane::Chat;
                        self.history.clear();
                        self.copied = None;
                        self.team_tab = TeamTab::Tasks;
                        self.memory_settings = false;
                        self.refresh_notes = false;
                        self.follow = true;
                        if !active.root.is_empty() {
                            self.editor = text_editor::Content::new();
                        }
                        tasks.push(operation::focus("prompt"));
                    }
                    if view.epoch != active.epoch
                        && matches!(self.pane, Pane::ConfirmFull | Pane::Reviewer)
                    {
                        self.pane = Pane::Permissions;
                        self.reviewer_name.clear();
                    }
                    view.sync_takeover_notice(active, &mut self.notice);
                    if !changed
                        && !active.owner
                        && view.owner
                        && self.pane == Pane::Chat
                        && view.pending.is_none()
                    {
                        tasks.push(operation::focus("prompt"));
                    }
                    let ticket = |v: &View| {
                        v.pending
                            .as_ref()
                            .map(|a| (a.ticket.clone(), a.operation.clone()))
                    };
                    if ticket(active) != ticket(&view) {
                        if active.owner && self.notice == TAKEOVER_NOTICE {
                            self.notice.clear();
                        }
                        self.page = 0;
                        self.review_started = view
                            .pending
                            .as_ref()
                            .filter(|_| view.owner)
                            .map(|_| std::time::Instant::now());
                        self.pane = Pane::Chat;
                        self.follow = true;
                        tasks.push(operation::snap_to(
                            "review",
                            operation::RelativeOffset::START,
                        ));
                        if view.pending.is_none() {
                            tasks.push(operation::focus("prompt"));
                        }
                    }
                    if active.account.welcome != view.account.welcome {
                        self.pane = Pane::Account;
                    }
                    if active.account.login_pending && !view.account.login_pending {
                        if self.pane == Pane::Login {
                            self.pane = Pane::Account;
                        }
                        self.notice.clear();
                    }
                    if self.follow && self.pane == Pane::Chat && view.pending.is_none() {
                        tasks.push(operation::snap_to_end("chat"));
                    }
                    // Never retain controller-only note content across a change of owner.
                    // Only request a fresh page once a local setting change has completed.
                    let new_event =
                        active.events.last().map(|e| &e.seq) != view.events.last().map(|e| &e.seq);
                    if !view.owner || self.pane != Pane::Memory {
                        self.refresh_notes = false;
                    }
                    if new_event
                        && view.turn.is_none()
                        && matches!(self.pane, Pane::Memory | Pane::Team)
                    {
                        if let Some(error) = view.events.last().filter(|e| e.kind == "error") {
                            self.notice = error.text.clone();
                        } else if self.refresh_notes && Self::needs_notes(&view) {
                            self.send(Ok(view.control(view.submit("list", Some("memory".into())))));
                        }
                        self.refresh_notes = false;
                    }
                    self.data = *view;
                }
                Notice::Submitted { line, error } => {
                    if let Some(error) = error {
                        self.notice = error;
                        if self.pane == Pane::Chat {
                            tasks.push(operation::focus("prompt"));
                        }
                    } else if let Some(next) = self.editor.text().strip_prefix(line.as_ref()) {
                        self.set_draft(next);
                    }
                }
                Notice::Info(s) => self.notice = s,
                Notice::History(events) => {
                    if events.is_empty() {
                        self.notice = "已到达最早一条记录".into();
                    } else {
                        self.history = events;
                        self.pane = Pane::History;
                        tasks.push(operation::snap_to_end("panel"));
                    }
                }
                Notice::Login { opened, .. } => {
                    self.pane = Pane::Account;
                    if !opened {
                        self.notice = "系统浏览器未打开。请在下方查看本次授权链接。".into();
                    }
                }
                Notice::Disconnected(msg) => {
                    self.closed = true;
                    self.data.pending = None;
                    self.notice = msg;
                }
            }
        }
        Task::batch(tasks)
    }
    fn set_draft(&mut self, text: &str) {
        self.editor = text_editor::Content::with_text(text);
        self.editor
            .perform(text_editor::Action::Move(text_editor::Motion::DocumentEnd));
    }
    fn update(&mut self, msg: Msg) -> Task<Msg> {
        let v = &self.data;
        match msg {
            Msg::Poll => return self.tick(),
            Msg::Resize(size) => {
                let had_sidebar = self.has_sidebar();
                self.width = size.width;
                self.height = size.height;
                if self.width >= 790. && self.pane == Pane::Navigation {
                    self.pane = Pane::Chat;
                }
                if had_sidebar != self.has_sidebar() {
                    return self.focus_pane();
                }
                if self.pane == Pane::Chat && self.follow {
                    return operation::snap_to_end("chat");
                }
            }
            Msg::Retry => {
                return {
                    let (mut new, task) =
                        Self::new(self.project.clone(), Size::new(self.width, self.height));
                    std::mem::swap(&mut self.editor, &mut new.editor);
                    new.collapsed = self.collapsed;
                    new.appearance = self.appearance;
                    *self = new;
                    task
                };
            }
            Msg::Scroll(follow) => self.follow = follow,
            Msg::Latest => {
                self.follow = true;
                return operation::snap_to_end("chat");
            }
            Msg::Theme => {
                if self.appearance.toggle().is_err() {
                    self.notice = "外观已切换，但无法保存。请检查状态目录的写入权限。".into();
                }
            }
            Msg::Sidebar => {
                if self.width < 790. {
                    if v.pending.is_none() {
                        return self.update(if self.pane == Pane::Navigation {
                            Msg::Escape
                        } else {
                            Msg::Pane(Pane::Navigation)
                        });
                    }
                } else {
                    self.collapsed = !self.collapsed;
                    return self.focus_pane();
                }
            }
            Msg::Query(query) => {
                self.query = query;
                self.selected = 0;
                return operation::snap_to("commands", operation::RelativeOffset::START);
            }
            Msg::Select(delta) => {
                if self.pane == Pane::Actions {
                    self.selected = self
                        .selected
                        .saturating_add_signed(delta as isize)
                        .min(self.matches().len().saturating_sub(1));
                    return operation::scroll_to(
                        "commands",
                        operation::AbsoluteOffset {
                            x: 0.,
                            y: (self.selected.saturating_sub(1) as f32) * actions::ROW_HEIGHT,
                        },
                    );
                }
            }
            Msg::Pick(command) => {
                let draft = self.editor.text();
                if let Some(prefix) = cordiact_protocol::command_prefix(&draft)
                    && command.starts_with(prefix)
                {
                    self.editor = text_editor::Content::new();
                }
                return self.update(Msg::Fill(format!("/{command} ")));
            }
            Msg::Edit(action) => {
                let editing = self.link.tracking_draft() && action.is_edit();
                if editing && self.editor.cursor().selection.is_some() {
                    self.link.replace_draft();
                }
                self.editor.perform(action);
                if editing {
                    self.link.track_draft(&self.editor.text());
                }
            }
            Msg::Fill(s) => {
                let draft = self.editor.text();
                if !matches!(draft.trim(), "" | "/edit-plan") && draft != s {
                    self.notice = "输入框中已有草稿。请先提交或清空，再填入新内容。".into();
                    self.pane = Pane::Chat;
                    return operation::focus("prompt");
                }
                self.link.replace_draft();
                self.set_draft(&s);
                self.pane = Pane::Chat;
                self.notice.clear();
                return operation::focus("prompt");
            }
            Msg::Submit => return self.lines(self.editor.text(), true),
            Msg::Send(s) => return self.lines(s, false),
            Msg::Manage(s) => {
                self.notice.clear();
                let request = input(v, &s);
                self.refresh_notes =
                    self.pane == Pane::Memory && s != "/memory list" && request.is_ok();
                self.send(request);
            }
            Msg::MemorySettings => self.memory_settings = !self.memory_settings,
            Msg::Dismiss => self.notice.clear(),
            Msg::PluginTab(tab) => {
                self.plugin_tab = tab;
                return operation::snap_to("panel", operation::RelativeOffset::START);
            }
            Msg::TeamTab(tab) => {
                self.team_tab = tab;
                return operation::snap_to("panel", operation::RelativeOffset::START);
            }
            Msg::Pane(pane) => {
                if v.pending.is_some() || v.account.welcome.is_some() {
                    return Task::none();
                }
                if pane == Pane::Actions {
                    self.query = cordiact_protocol::command_prefix(&self.editor.text())
                        .unwrap_or("")
                        .to_owned();
                    self.selected = 0;
                }
                if pane == Pane::Reviewer {
                    self.reviewer_provider = v
                        .settings
                        .reviewer
                        .as_ref()
                        .map_or(Provider::Api, |r| r.provider);
                    self.reviewer_name = v
                        .settings
                        .reviewer
                        .as_ref()
                        .map_or_else(String::new, |r| r.model.clone());
                }
                if pane == Pane::Open {
                    self.open = v.root.clone();
                }
                if pane == Pane::Team && self.pane != Pane::Team {
                    self.team_tab = TeamTab::Tasks;
                }
                if pane == Pane::Memory && Self::needs_notes(v) {
                    self.send(Ok(v.control(v.submit("list", Some("memory".into())))));
                }
                self.pane = pane;
                self.notice.clear();
                return self.focus_pane();
            }
            Msg::Escape => {
                if matches!(self.pane, Pane::ConfirmFull | Pane::Reviewer) {
                    return self.update(Msg::Pane(Pane::Permissions));
                }
                self.notice.clear();
                self.pane = Pane::Chat;
                return operation::focus("prompt");
            }
            Msg::Takeover => self.send(Ok(v.takeover())),
            Msg::Permission(level) => {
                if !v.owner || v.turn.is_some() || self.closed {
                    return Task::none();
                }
                if level == Permission::Full && self.pane != Pane::ConfirmFull {
                    return self.update(Msg::Pane(Pane::ConfirmFull));
                }
                self.notice.clear();
                self.send(Ok(v.control(Command::Permissions {
                    level,
                    confirm: level == Permission::Full,
                })));
                if level == Permission::Full {
                    self.pane = Pane::Permissions;
                    return self.focus_pane();
                }
            }
            Msg::ReviewerProvider(provider) => {
                if self.reviewer_provider != provider {
                    self.reviewer_name.clear();
                }
                self.reviewer_provider = provider;
            }
            Msg::ReviewerName(name) => self.reviewer_name = name,
            Msg::SaveReviewer | Msg::ClearReviewer => {
                if !v.owner || v.turn.is_some() || self.closed || self.pane != Pane::Reviewer {
                    return Task::none();
                }
                let (provider, model) = if matches!(msg, Msg::ClearReviewer) {
                    (Provider::Offline, String::new())
                } else {
                    (
                        self.reviewer_provider,
                        self.reviewer_name.trim().to_string(),
                    )
                };
                self.notice.clear();
                self.send(Ok(v.control(Command::Reviewer { provider, model })));
            }
            Msg::Cancel => self.send(v.cancel().map(|c| v.control(c))),
            Msg::Welcome(ticket) => {
                if v.account.welcome.as_ref() == Some(&ticket) {
                    self.send(Ok(v.control(Command::AcknowledgePlan { ticket })));
                }
            }
            Msg::Arm => {
                if self.copied.as_ref().is_some_and(|(_, since)| {
                    since.elapsed() >= std::time::Duration::from_millis(1500)
                }) {
                    self.copied = None;
                }
                if self
                    .review_started
                    .is_some_and(|since| since.elapsed() >= std::time::Duration::from_millis(420))
                {
                    self.review_started = None;
                }
            }
            Msg::Decide(ticket, allow) => {
                if v.pending.as_ref().is_some_and(|p| p.ticket == ticket)
                    && v.owner
                    && (!allow || self.review_started.is_none())
                {
                    self.review_started = Some(std::time::Instant::now());
                    self.send(Ok(v.control(Command::Decide { ticket, allow })));
                }
            }
            Msg::Usage => {
                if open_browser(USAGE).is_err() {
                    self.notice = USAGE.into();
                }
            }
            Msg::Copy(text) => return self.update(Msg::Copied(String::new(), text)),
            Msg::Copied(key, text) => {
                self.copied = Some((key, std::time::Instant::now()));
                return iced::clipboard::write(text);
            }
            Msg::CopyLogin => {
                if let Some(url) = self.link.login_link() {
                    return self.update(Msg::Copied("login".into(), url.to_owned()));
                }
            }
            Msg::New => return self.lines(format!("/resume session-{}", &id()[..6]), false),
            Msg::Open(s) => self.open = s,
            Msg::Earlier => {
                let page = if self.pane == Pane::History {
                    &self.history
                } else {
                    &v.events
                };
                if let Some(before) = v.earlier_cursor(page) {
                    self.send(Ok(Request::History {
                        before: before.to_owned(),
                    }));
                }
            }
            Msg::Page(page) => {
                self.page = page;
                return operation::snap_to("review", operation::RelativeOffset::START);
            }
        }
        Task::none()
    }
    fn needs_notes(v: &View) -> bool {
        v.owner
            && v.turn.is_none()
            && v.memory.as_ref().is_some_and(|m| m.saved > 0)
            && v.memory_notes.is_empty()
            && v.allows("memory")
            && v.catalog.actions.iter().any(|a| a.id == "memory")
    }
    fn focus_pane(&self) -> Task<Msg> {
        match self.pane {
            Pane::Open => operation::focus("workspace"),
            Pane::Reviewer => Task::batch([
                operation::focus("reviewer"),
                operation::snap_to("panel", operation::RelativeOffset::START),
            ]),
            Pane::Actions => Task::batch([
                operation::focus("query"),
                operation::snap_to("commands", operation::RelativeOffset::START),
            ]),
            Pane::Chat if self.follow => {
                Task::batch([operation::focus("prompt"), operation::snap_to_end("chat")])
            }
            Pane::Chat => operation::focus("prompt"),
            _ => operation::snap_to("panel", operation::RelativeOffset::START),
        }
    }
    fn copied(&self, key: &str) -> bool {
        self.copied.as_ref().is_some_and(|(seq, _)| seq == key)
    }
    fn subscriptions(&self) -> Subscription<Msg> {
        Subscription::batch([
            if self.review_started.is_some() || self.copied.is_some() {
                iced::time::every(std::time::Duration::from_millis(120)).map(|_| Msg::Arm)
            } else {
                Subscription::none()
            },
            window::resize_events().map(|(_, s)| Msg::Resize(s)),
            iced::event::listen_with(|event, _, _| {
                use keyboard::{Key, key::Named};
                let iced::Event::Keyboard(keyboard::Event::KeyPressed {
                    key,
                    modifiers,
                    repeat,
                    ..
                }) = event
                else {
                    return None;
                };
                match key.as_ref() {
                    Key::Named(Named::ArrowUp) => Some(Msg::Select(-1)),
                    Key::Named(Named::ArrowDown) => Some(Msg::Select(1)),
                    _ if repeat => None,
                    Key::Named(Named::F1) => Some(Msg::Pane(Pane::Help)),
                    Key::Named(Named::F2) => Some(Msg::Pane(Pane::Team)),
                    Key::Named(Named::F3) => Some(Msg::Pane(Pane::Memory)),
                    Key::Named(Named::F4) if modifiers.is_empty() => Some(Msg::Theme),
                    Key::Named(Named::F5) => Some(Msg::Pane(Pane::Details)),
                    Key::Named(Named::F6) => Some(Msg::Pane(Pane::Permissions)),
                    Key::Named(Named::Escape) => Some(Msg::Escape),
                    Key::Character("k") if modifiers.command() => Some(Msg::Pane(Pane::Actions)),
                    Key::Character("b") if modifiers.command() => Some(Msg::Sidebar),
                    _ => None,
                }
            }),
        ])
    }
    fn view(&self) -> Ui<'_> {
        self.screen()
    }
}
// A live X server alone is insufficient: winit expects these libraries
// and can panic on a minimal desktop before the first window is created.
fn check_libraries() -> Result<(), &'static str> {
    use x11_dl::{xcursor::Xcursor, xinput2::XInput2, xlib::Xlib, xlib_xcb::Xlib_xcb};
    Xlib::open().map_err(|_| "libX11.so.6")?;
    Xcursor::open().map_err(|_| "libXcursor.so.1")?;
    Xlib_xcb::open().map_err(|_| "libX11-xcb.so.1")?;
    XInput2::open().map_err(|_| "libXi.so.6")?;
    xkbcommon_dl::xkbcommon_option().ok_or("libxkbcommon.so.0")?;
    xkbcommon_dl::xkbcommon_compose_option().ok_or("libxkbcommon.so.0")?;
    xkbcommon_dl::x11::xkbcommon_x11_option().ok_or("libxkbcommon-x11.so.0")?;
    Ok(())
}

fn probe_display() -> Option<(Size, x11rb::rust_connection::RustConnection)> {
    // DISPLAY may already be set in the guest while its desktop is off.
    use x11rb::{connection::Connection, reexports::x11rb_protocol::parse_display::parse_display};
    let display = parse_display(None).ok()?;
    // The TCP fallback uses port 6000 + display number.
    if display.display > u16::MAX - 6000 {
        return None;
    }
    let (tx, rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        if let Ok((connection, index)) = x11rb::connect(None)
            && let Some(screen) = connection.setup().roots.get(index)
        {
            let size = Size::new(
                f32::from(screen.width_in_pixels),
                f32::from(screen.height_in_pixels),
            );
            let _ = tx.send((size, connection));
        }
    });
    rx.recv_timeout(std::time::Duration::from_secs(3)).ok()
}

fn window_settings(screen: Size) -> window::Settings {
    let size = Size::new(1000_f32.min(screen.width), 596_f32.min(screen.height));
    // IceWM reserves space for both its title bar and taskbar. Let the
    // window manager place and maximize compact windows within its work area.
    let compact = screen.width - size.width < 32. || screen.height - size.height < 96.;
    window::Settings {
        size,
        min_size: Some(Size::new(534., 380.)),
        maximized: compact,
        position: if compact {
            window::Position::Default
        } else {
            window::Position::Centered
        },
        ..Default::default()
    }
}

fn main() -> iced::Result {
    let Args {
        project,
        check_display,
    } = Args::parse();
    let Some((screen, connection)) = probe_display() else {
        eprintln!(
            "无法连接 X11。请先在 CordiHost 打开桌面，或检查 DISPLAY 和 X11 授权。终端可直接运行 cordiact -C 项目目录。"
        );
        std::process::exit(1);
    };
    if let Err(library) = check_libraries() {
        if check_display {
            println!("{library}");
        }
        eprintln!("无法加载 {library} 或其依赖。请核对 X11 系统库和完整安装包。仍可使用终端。");
        std::process::exit(3);
    }
    if check_display {
        return Ok(());
    }
    // The probe may be the only X client. Closing it before winit connects
    // can reset (or terminate) the display. Iced boots after its event loop
    // owns a display connection, so release the probe at that point.
    let probe = std::cell::Cell::new(Some(connection));
    let settings = window_settings(screen);
    let initial_size = settings.size;
    iced::application(
        move || {
            let _ = probe.take();
            Studio::new(project.clone(), initial_size)
        },
        Studio::update,
        Studio::view,
    )
    .title("CordiAct")
    .default_font(design::UI_FONT)
    .theme(|s: &Studio| match s.appearance {
        Appearance::Light => Theme::Light,
        Appearance::Dark => Theme::Dark,
    })
    .window(settings)
    .subscription(Studio::subscriptions)
    .antialiasing(true)
    .run()
}
