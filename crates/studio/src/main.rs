#![forbid(unsafe_code)]
mod collaboration;
mod design;
mod screen;
use clap::Parser;
use cordiact_protocol::{
    Command, Event, Link, Mode, Notice, Project, Request, USAGE, View, id, input, open_browser,
    visible,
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
    Mode(Mode),
    Usage,
    Copy(String),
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
}

impl Studio {
    fn new(project: Project) -> (Self, Task<Msg>) {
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
                width: 1000.,
                height: 596.,
                open: String::new(),
                follow: true,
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
        let message = match line.trim() {
            "/account" => Some(Pane::Account),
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
                        self.follow = true;
                        if !active.root.is_empty() {
                            self.editor = text_editor::Content::new();
                        }
                        tasks.push(operation::focus("prompt"));
                    }
                    let ticket = |v: &View| {
                        v.pending
                            .as_ref()
                            .map(|a| (a.ticket.clone(), a.operation.clone()))
                    };
                    if ticket(active) != ticket(&view) {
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
                    self.data = *view;
                }
                Notice::Submitted { line, error } => {
                    if let Some(error) = error {
                        self.notice = error;
                        if self.pane == Pane::Chat {
                            tasks.push(operation::focus("prompt"));
                        }
                    } else if self.editor.text() == line {
                        self.editor = text_editor::Content::new();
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
    fn update(&mut self, msg: Msg) -> Task<Msg> {
        let v = &self.data;
        match msg {
            Msg::Poll => return self.tick(),
            Msg::Resize(size) => {
                self.width = size.width;
                self.height = size.height;
            }
            Msg::Retry => {
                return {
                    let (mut new, task) = Self::new(self.project.clone());
                    std::mem::swap(&mut self.editor, &mut new.editor);
                    *self = new;
                    task
                };
            }
            Msg::Scroll(follow) => self.follow = follow,
            Msg::Edit(action) => self.editor.perform(action),
            Msg::Fill(s) => {
                let draft = self.editor.text();
                if !matches!(draft.trim(), "" | "/edit-plan") && draft != s {
                    self.notice = "输入框中已有草稿。请先提交或清空，再填入新内容。".into();
                    self.pane = Pane::Chat;
                    return operation::focus("prompt");
                }
                self.editor = text_editor::Content::with_text(&s);
                self.editor
                    .perform(text_editor::Action::Move(text_editor::Motion::DocumentEnd));
                self.pane = Pane::Chat;
                self.notice.clear();
                return operation::focus("prompt");
            }
            Msg::Submit => return self.lines(self.editor.text(), true),
            Msg::Send(s) => return self.lines(s, false),
            Msg::Pane(pane) => {
                if pane == Pane::Open {
                    self.open = v.root.clone();
                }
                if pane == Pane::Memory
                    && v.owner
                    && v.turn.is_none()
                    && v.memory.as_ref().is_some_and(|m| m.saved + m.pending > 0)
                    && v.memory_notes.is_empty()
                    && v.allows("memory")
                    && v.catalog.actions.iter().any(|a| a.id == "memory")
                {
                    self.send(Ok(v.control(v.submit("list", Some("memory".into())))));
                }
                let focus = match pane {
                    Pane::Open => operation::focus("workspace"),
                    Pane::Chat => operation::focus("prompt"),
                    _ => operation::snap_to("panel", operation::RelativeOffset::START),
                };
                self.pane = pane;
                self.notice.clear();
                return focus;
            }
            Msg::Escape => {
                self.notice.clear();
                self.pane = Pane::Chat;
                return operation::focus("prompt");
            }
            Msg::Takeover => self.send(Ok(v.takeover())),
            Msg::Mode(mode) => self.send(Ok(v.control(Command::Mode { mode }))),
            Msg::Cancel => self.send(v.cancel().map(|c| v.control(c))),
            Msg::Welcome(ticket) => {
                if v.account.welcome.as_ref() == Some(&ticket) {
                    self.send(Ok(v.control(Command::AcknowledgePlan { ticket })));
                }
            }
            Msg::Arm => {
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
            Msg::Copy(text) => return iced::clipboard::write(text),
            Msg::CopyLogin => {
                if let Some(url) = self.link.login_link() {
                    return iced::clipboard::write(url.to_owned());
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
                self.send(Ok(Request::History {
                    before: page.first().map(|e| e.seq.clone()).unwrap_or_default(),
                }));
            }
            Msg::Page(page) => {
                self.page = page;
                return operation::snap_to("review", operation::RelativeOffset::START);
            }
        }
        Task::none()
    }
    fn subscriptions(&self) -> Subscription<Msg> {
        Subscription::batch([
            if self.review_started.is_some() {
                iced::time::every(std::time::Duration::from_millis(120)).map(|_| Msg::Arm)
            } else {
                Subscription::none()
            },
            window::resize_events().map(|(_, s)| Msg::Resize(s)),
            keyboard::listen().filter_map(|e| match e {
                keyboard::Event::KeyPressed {
                    key: keyboard::Key::Named(keyboard::key::Named::F2),
                    ..
                } => Some(Msg::Pane(Pane::Team)),
                keyboard::Event::KeyPressed {
                    key: keyboard::Key::Named(keyboard::key::Named::F3),
                    ..
                } => Some(Msg::Pane(Pane::Memory)),
                keyboard::Event::KeyPressed {
                    key: keyboard::Key::Named(keyboard::key::Named::Escape),
                    ..
                } => Some(Msg::Escape),
                _ => None,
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

fn display_size() -> Option<Size> {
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
            let _ = tx.send(Size::new(
                f32::from(screen.width_in_pixels),
                f32::from(screen.height_in_pixels),
            ));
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
    let Some(screen) = display_size() else {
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
    iced::application(
        move || Studio::new(project.clone()),
        Studio::update,
        Studio::view,
    )
    .title("CordiAct")
    .theme(|_: &Studio| Theme::Light)
    .window(window_settings(screen))
    .subscription(Studio::subscriptions)
    .antialiasing(true)
    .run()
}
