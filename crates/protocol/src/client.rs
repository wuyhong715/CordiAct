use super::*;
use anyhow::{Context, Result, bail, ensure};
use serde_json::{Value, json};
use std::{
    io::{BufRead, BufReader, Read, Write},
    os::unix::{net::UnixStream, process::CommandExt},
    process::{Command as Process, Stdio},
    sync::{
        Arc,
        mpsc::{self, Receiver, SyncSender},
    },
    thread,
    time::Duration,
};

pub struct Client {
    reader: BufReader<UnixStream>,
}
fn launch() -> Result<()> {
    let mut daemon = Process::new(sibling("cordiactd")?)
        .current_dir("/")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .process_group(0)
        .spawn()?;
    thread::spawn(move || {
        let _ = daemon.wait();
    });
    Ok(())
}
impl Client {
    pub fn connect(project: &Project, kind: &str) -> Result<(Self, View)> {
        let paths = Paths::discover()?;
        let stream = match UnixStream::connect(&paths.socket) {
            Ok(conn) => conn,
            Err(error)
                if matches!(
                    error.kind(),
                    std::io::ErrorKind::NotFound | std::io::ErrorKind::ConnectionRefused
                ) =>
            {
                launch()?;
                let mut result = Err(error);
                for _ in 0..100 {
                    thread::sleep(Duration::from_millis(50));
                    result = UnixStream::connect(&paths.socket);
                    if result.is_ok() {
                        break;
                    }
                }
                result.context("无法连接底座。可在终端运行 cordiactd 查看原因")?
            }
            Err(err) => return Err(err.into()),
        };
        stream.set_read_timeout(Some(Duration::from_secs(90)))?;
        stream.set_write_timeout(Some(Duration::from_secs(5)))?;
        let mut client = Self {
            reader: BufReader::new(stream),
        };
        let initial = client.attach(project, kind)?;
        Ok((client, initial))
    }
    pub fn attach(&mut self, p: &Project, kind: &str) -> Result<View> {
        let value = self.call(&Request::Attach {
            version: VERSION,
            root: p.workspace.canonicalize().context("找不到工作区")?,
            session: p.session.clone(),
            client: kind.to_string(),
            observe: p.observe,
        })?;
        Ok(serde_json::from_value(value)?)
    }
    pub fn call(&mut self, method: &Request) -> Result<Value> {
        let id = id();
        let mut frame = serde_json::to_value(method)?;
        frame["id"] = json!(id);
        frame["jsonrpc"] = json!("2.0");
        let mut data = serde_json::to_vec(&frame)?;
        data.push(b'\n');
        ensure!(data.len() <= FRAME, "消息超出上限");
        self.reader.get_mut().write_all(&data)?;
        data.clear();
        (&mut self.reader)
            .take(FRAME as u64)
            .read_until(b'\n', &mut data)?;
        ensure!(data.last() == Some(&b'\n'), "底座已断开或响应过长");
        let mut response: Value = serde_json::from_slice(&data)?;
        ensure!(
            response["id"] == id && response["jsonrpc"] == "2.0",
            "响应标识不匹配"
        );
        if let Some(error) = response.get("error") {
            bail!(
                "{}",
                visible(error["message"].as_str().unwrap_or("底座请求失败"))
            );
        }
        ensure!(response.get("result").is_some(), "缺少响应");
        Ok(response["result"].take())
    }
    pub fn snapshot(&mut self, since: &str) -> Result<Option<View>> {
        Ok(serde_json::from_value(self.call(&Request::Snapshot {
            revision: since.to_string(),
        })?)?)
    }
}
/// The native clients share an I/O thread. Slow repaint never delays socket reads.
pub enum Notice {
    View(Box<View>),
    /// Only the acknowledged prefix can be removed. Later input stays editable.
    Submitted {
        line: Arc<str>,
        error: Option<String>,
    },
    Info(String),
    Login {
        url: String,
        opened: bool,
    },
    History(Vec<Event>),
    Disconnected(String),
}
enum Submission {
    Tracking(Arc<str>),
    Revised,
}
pub struct Link {
    tx: SyncSender<(Request, Option<Arc<str>>)>,
    rx: Receiver<Notice>,
    sending: Option<Submission>,
    login_url: Option<String>,
}
impl Link {
    pub fn open(project: Project, kind: &'static str) -> Self {
        Self::notifying(project, kind, || {})
    }
    pub fn notifying(
        project: Project,
        kind: &'static str,
        mut notify: impl FnMut() + Send + 'static,
    ) -> Self {
        let (tx, requests) = mpsc::sync_channel::<(Request, Option<Arc<str>>)>(16);
        let (updates, rx) = mpsc::sync_channel(8);
        thread::spawn(move || {
            let mut publish = |message| {
                let r = updates.send(message);
                notify();
                r
            };
            let result = (|| -> Result<()> {
                let (mut client, initial) = Client::connect(&project, kind)?;
                let mut revision = initial.revision.clone();
                publish(Notice::View(Box::new(initial)))?;
                loop {
                    match requests.recv_timeout(Duration::from_millis(115)) {
                        Err(mpsc::RecvTimeoutError::Disconnected) => return Ok(()),
                        Err(mpsc::RecvTimeoutError::Timeout) => {}
                        Ok((req, draft)) => {
                            let result = client.call(&req);
                            let typed = draft.is_some();
                            if let Some(line) = draft {
                                publish(Notice::Submitted {
                                    line,
                                    error: result.as_ref().err().map(|e| visible(&e.to_string())),
                                })?;
                            }
                            match result {
                                Ok(value) => {
                                    if matches!(req, Request::History { .. }) {
                                        publish(Notice::History(serde_json::from_value(value)?))?;
                                    } else if let Some(url) = value["url"].as_str() {
                                        ensure!(is_authorization(url), "无效的授权链接");
                                        let opened = open_browser(url).is_ok();
                                        publish(Notice::Login {
                                            url: url.to_owned(),
                                            opened,
                                        })?;
                                    } else if let Some(text) = value["info"].as_str()
                                        && !matches!(req, Request::Takeover { .. })
                                    {
                                        // Takeover feedback belongs to the next ownership snapshot.
                                        publish(Notice::Info(visible(text)))?;
                                    }
                                    revision.clear();
                                }
                                Err(err) if !typed => {
                                    publish(Notice::Info(visible(&err.to_string())))?;
                                }
                                Err(_) => {}
                            }
                        }
                    }
                    if let Some(view) = client.snapshot(&revision)? {
                        revision = view.revision.clone();
                        publish(Notice::View(Box::new(view)))?;
                    }
                }
            })();
            if let Err(e) = result {
                let _ = publish(Notice::Disconnected(visible(&format!("{e:#}"))));
            }
        });
        Self {
            tx,
            rx,
            sending: None,
            login_url: None,
        }
    }
    pub fn send(&self, req: Request) -> Result<()> {
        self.enqueue(req, None)
    }
    pub fn submit(&mut self, view: &View, line: &str) -> Result<()> {
        ensure!(self.sending.is_none(), "草稿未发送，请在上条确认后重试");
        ensure!(!view.root.is_empty(), "正在连接底座，请稍后再提交");
        let request = input(view, line)?;
        let line = Arc::<str>::from(line);
        self.enqueue(request, Some(line.clone()))?;
        self.sending = Some(Submission::Tracking(line));
        Ok(())
    }
    /// Once the user edits or clears the submitted prefix, a later reply
    /// must not erase even an identical replacement draft.
    pub fn track_draft(&mut self, text: &str) {
        if let Some(Submission::Tracking(line)) = &self.sending
            && !text.starts_with(line.as_ref())
        {
            self.sending = Some(Submission::Revised);
        }
    }
    pub fn replace_draft(&mut self) {
        if self.sending.is_some() {
            self.sending = Some(Submission::Revised);
        }
    }
    pub fn tracking_draft(&self) -> bool {
        matches!(self.sending, Some(Submission::Tracking(_)))
    }
    fn enqueue(&self, req: Request, draft: Option<Arc<str>>) -> Result<()> {
        self.tx
            .try_send((req, draft))
            .map_err(|_| anyhow::anyhow!("连接未就绪或发送队列已满"))
    }
    pub fn poll(&mut self) -> Option<Notice> {
        loop {
            let message = self.rx.try_recv().ok()?;
            match &message {
                Notice::Login { url, .. } => self.login_url = Some(url.clone()),
                Notice::View(v) if !v.account.login_pending || !v.owner => self.login_url = None,
                Notice::Disconnected(_) => {
                    self.login_url = None;
                    self.sending = None;
                }
                Notice::Submitted { error, .. } => {
                    if let Some(Submission::Revised) = self.sending.take()
                        && error.is_none()
                    {
                        continue;
                    }
                }
                _ => {}
            }
            return Some(message);
        }
    }
    pub fn login_link(&self) -> Option<&str> {
        self.login_url.as_deref()
    }
}
fn is_authorization(url: &str) -> bool {
    url.starts_with("https://auth.openai.com/api/accounts/authorize?")
        && url.bytes().all(|b| b.is_ascii_graphic())
        && url.len() <= 8192
}
pub fn open_browser(url: &str) -> Result<()> {
    ensure!(is_authorization(url) || url == USAGE, "无效的授权站点");
    let mut child = Process::new("/usr/bin/xdg-open")
        .arg(url)
        .current_dir("/")
        .env_remove("CORDIACT_API_KEY")
        .env_remove("OPENAI_API_KEY")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .context("无法启动系统浏览器")?;
    // The login request runs on the link thread. xdg-open can be installed
    // without a working browser, or run until the browser exits.
    if url != USAGE {
        for _ in 0..12 {
            if let Some(status) = child.try_wait()? {
                ensure!(status.success(), "系统未能打开授权页面");
                return Ok(());
            }
            thread::sleep(Duration::from_millis(20));
        }
    }
    thread::spawn(move || {
        let _ = child.wait();
    });
    Ok(())
}
/// Parse text that the user explicitly submitted. Approval is a separate control.
pub fn input(view: &View, line: &str) -> Result<Request> {
    let line = line.trim();
    ensure!(!line.is_empty(), "请输入任务");
    if !line.starts_with('/') {
        return Ok(view.control(view.submit(line, None)));
    }
    let (name, args) = line[1..]
        .split_once(char::is_whitespace)
        .unwrap_or((&line[1..], ""));
    let args = args.trim();
    let command = match name {
        "team" if view.turn.is_some() => {
            let board = view.team.as_ref().context("团队尚未就绪")?;
            let (verb, rest) = args.split_once(char::is_whitespace).unwrap_or((args, ""));
            let rest = rest.trim();
            let signal = match verb {
                "msg" => {
                    let (to, text) = rest
                        .split_once(char::is_whitespace)
                        .context("用法 /team msg 队友或all 消息")?;
                    TeamSignal::Msg {
                        to: to.into(),
                        text: text.trim().into(),
                    }
                }
                "stop" => TeamSignal::Stop { name: rest.into() },
                "cancel" => TeamSignal::Cancel {
                    number: rest.parse().context("用法 /team cancel 任务编号")?,
                },
                _ => bail!("协作期间可用 /board、/team msg、/team cancel、/team stop 或 /cancel"),
            };
            Command::TeamSignal {
                turn: view.turn.clone().context("回合已结束")?,
                team: board.id.clone(),
                signal,
            }
        }
        "takeover" => return Ok(view.takeover()),
        "open" => {
            let path = PathBuf::from(args);
            ensure!(path.is_absolute(), "请提供项目的绝对路径");
            return Ok(Request::Attach {
                version: VERSION,
                root: path.canonicalize()?,
                session: "main".into(),
                client: "client".into(),
                observe: false,
            });
        }
        "history" => {
            return Ok(Request::History {
                before: view
                    .events
                    .first()
                    .map(|e| e.seq.clone())
                    .unwrap_or_default(),
            });
        }
        "plan" => {
            ensure!(
                args.is_empty(),
                "使用 /plan 进入只读模式。保存计划请用 /set-plan 计划内容"
            );
            Command::Mode { mode: Mode::Plan }
        }
        "set-plan" => {
            let (base, text) = if let Some(entry) = args.strip_prefix("--base=") {
                let (revision, text) = entry
                    .split_once(char::is_whitespace)
                    .context("需要计划内容")?;
                (revision, text.trim())
            } else {
                (view.plan.revision.as_str(), args)
            };
            ensure!(
                !text.is_empty() && text.len() <= 16 * 1024,
                "请输入 1 至 16384 字节的计划内容"
            );
            Command::SetPlan {
                base: base.to_owned(),
                text: text.to_owned(),
            }
        }
        "clear-plan" => {
            ensure!(args.is_empty(), "清空当前计划请使用 /clear-plan");
            Command::SetPlan {
                base: view.plan.revision.clone(),
                text: String::new(),
            }
        }
        "code" => Command::Mode { mode: Mode::Code },
        "permissions" => {
            let level = Permission::ALL.into_iter().find(|p| p.command() == args)
                .context("用法 /permissions read-only|manual|workspace|review。完全访问允许本机读写和联网，须显式输入 /permissions full --confirm")?;
            Command::Permissions {
                level,
                confirm: level == Permission::Full,
            }
        }
        "reviewer" => {
            let parts: Vec<_> = args.split_whitespace().collect();
            let (provider, model) = match parts.as_slice() {
                ["off"] => (Provider::Offline, ""),
                ["api", m] => (Provider::Api, *m),
                ["chatgpt", m] => (Provider::Chatgpt, *m),
                _ => bail!("用法 /reviewer api|chatgpt 模型名 或 /reviewer off"),
            };
            Command::Reviewer {
                provider,
                model: model.into(),
            }
        }
        "cancel" => view.cancel()?,
        "login" => Command::Login {
            profile: if args.is_empty() {
                None
            } else {
                Some(args.parse()?)
            },
        },
        "logout" => Command::Logout,
        "models" => Command::RefreshModels,
        "model" => {
            let (p, m) = args.split_once(' ').unwrap_or((args, ""));
            let provider = match p {
                "api" => Provider::Api,
                "offline" => Provider::Offline,
                "chatgpt" => Provider::Chatgpt,
                _ => bail!("用法 /model offline 或 /model api|chatgpt 模型名"),
            };
            Command::Model {
                provider,
                model: m.trim().to_string(),
            }
        }
        "reload" => Command::Reload,
        "disable" => Command::Disable {
            package: (!args.is_empty()).then(|| args.to_string()),
        },
        "no-loop" => Command::NoLoop,
        "login-cancel" => Command::LoginCancel,
        "rollback" => Command::Rollback {
            trust: args == "--trust",
        },
        "mcp-stop" => Command::McpStop,
        "cordihost" => {
            ensure!(
                args == "--trust",
                "在 CordiHost 的 Debian 来宾内使用 /code 和 /cordihost --trust。将启动本机程序 /usr/local/bin/cordi mcp，手机目录由宿主授权。"
            );
            Command::Mcp {
                program: CORDI.into(),
                args: vec!["mcp".into()],
                trust: true,
            }
        }
        "mcp" => {
            let Some(params) = args.strip_prefix("--trust ") else {
                bail!("将以本机用户权限启动程序。用法 /mcp --trust [\"/绝对路径\",\"参数\"]")
            };
            let mut argv = serde_json::from_str::<Vec<String>>(params)?.into_iter();
            Command::Mcp {
                program: argv.next().context("缺少程序")?,
                args: argv.collect(),
                trust: true,
            }
        }
        "enable" if args.starts_with("builtin:") => Command::Enable {
            package: args.to_owned(),
            trust: false,
        },
        "enable" => {
            let Some(key) = args.strip_prefix("--trust ") else {
                bail!(
                    "启用可执行代码将授予本机用户权限。核对来源和依赖后使用 /enable --trust 包标识"
                )
            };
            Command::Enable {
                package: key.to_string(),
                trust: true,
            }
        }
        "install" => Command::Install {
            source: if args.starts_with("npm:") {
                args.to_string()
            } else {
                PathBuf::from(&view.root)
                    .join(args)
                    .canonicalize()?
                    .to_string_lossy()
                    .into()
            },
        },
        "resume" => {
            return Ok(Request::Attach {
                version: VERSION,
                root: PathBuf::from(&view.root),
                session: args.to_string(),
                client: "client".into(),
                observe: false,
            });
        }
        _ => {
            ensure!(
                view.catalog.actions.iter().any(|a| a.id == name),
                "没有这样的命令。输入 /help 查看列表"
            );
            view.submit(args, Some(name.into()))
        }
    };
    Ok(view.control(command))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn permission_controls_require_an_unambiguous_choice() {
        let view = View::default();
        for line in [
            "/permissions full",
            "/permissions full --yes",
            "/permissions workspace --confirm",
            "/permissions full --confirm extra",
            "/reviewer api",
            "/reviewer off extra",
            "/reviewer model",
        ] {
            assert!(input(&view, line).is_err(), "{line}");
        }
        for preset in Permission::ALL {
            let req = input(&view, &format!("/permissions {}", preset.command())).unwrap();
            let Request::Control {
                command: Command::Permissions { level, confirm },
                ..
            } = req
            else {
                panic!("permission choice must use the control channel");
            };
            assert_eq!(level, preset);
            assert_eq!(confirm, preset == Permission::Full);
        }
        assert!(matches!(input(&view, "/reviewer api audit-small").unwrap(),
            Request::Control { command: Command::Reviewer { provider: Provider::Api, model }, .. } if model == "audit-small"));
    }

    #[test]
    fn active_team_signals_bind_both_identifiers() {
        let view = View {
            turn: Some("running".into()),
            epoch: "control".into(),
            team: Some(TeamView {
                id: "board".into(),
                goal: "g".into(),
                members: vec![],
                tasks: vec![],
                messages: vec![],
            }),
            ..Default::default()
        };
        let req = input(&view, "/team msg reader 检查 parser.py").unwrap();
        let Request::Control {
            epoch,
            command:
                Command::TeamSignal {
                    turn,
                    team,
                    signal: TeamSignal::Msg { to, text },
                },
        } = req
        else {
            panic!("wrong command")
        };
        assert_eq!(
            (epoch.as_str(), turn.as_str(), team.as_str()),
            ("control", "running", "board")
        );
        assert_eq!(to, "reader");
        assert_eq!(text, "检查 parser.py");
        assert!(input(&view, "/team cancel x").is_err());
        assert!(input(&view, "/team run").is_err());
        assert!(input(&view, "/team msg reader").is_err());
    }

    #[test]
    fn revised_draft_ignores_a_late_success_but_still_receives_errors() {
        let (tx, requests) = mpsc::sync_channel(1);
        let (updates, rx) = mpsc::sync_channel(2);
        let mut link = Link {
            tx,
            rx,
            sending: None,
            login_url: None,
        };
        let view = View {
            root: "/project".into(),
            ..View::default()
        };
        for rejected in [false, true] {
            link.submit(&view, "/code").unwrap();
            let (_, draft) = requests.recv().unwrap();
            let line = draft.unwrap();
            link.track_draft("/code你好");
            assert!(link.tracking_draft());
            link.track_draft("");
            link.track_draft("/code");
            assert!(!link.tracking_draft());
            assert!(link.submit(&view, "/plan").is_err());
            updates
                .send(Notice::Submitted {
                    line,
                    error: rejected.then(|| "rejected".into()),
                })
                .unwrap();
            updates.send(Notice::Info("next".into())).unwrap();
            if rejected {
                assert!(matches!(
                    link.poll(),
                    Some(Notice::Submitted { error: Some(_), .. })
                ));
            }
            assert!(matches!(link.poll(), Some(Notice::Info(_))));
            assert!(link.sending.is_none());
            assert!(requests.try_recv().is_err());
        }
    }

    #[test]
    fn manual_authorization_link_lives_only_on_the_requesting_client() {
        let (tx, _requests) = mpsc::sync_channel(1);
        let (updates, rx) = mpsc::sync_channel(1);
        let mut link = Link {
            tx,
            rx,
            sending: None,
            login_url: None,
        };
        let url = "https://auth.openai.com/api/accounts/authorize?state=fixture";
        assert!(is_authorization(url));
        assert!(!is_authorization(
            "https://example.org/authorize?state=fixture"
        ));
        assert!(!is_authorization(&format!("{url}\nmessage")));
        let mut view = View {
            owner: true,
            ..View::default()
        };
        view.account.login_pending = true;
        for end in 0..3 {
            updates
                .send(Notice::Login {
                    url: url.to_owned(),
                    opened: false,
                })
                .unwrap();
            link.poll();
            updates.send(Notice::View(Box::new(view.clone()))).unwrap();
            link.poll();
            assert_eq!(link.login_link(), Some(url));
            let mut finished = view.clone();
            let message = match end {
                0 => {
                    finished.owner = false;
                    Notice::View(Box::new(finished))
                }
                1 => {
                    finished.account.login_pending = false;
                    Notice::View(Box::new(finished))
                }
                _ => Notice::Disconnected("closed".into()),
            };
            updates.send(message).unwrap();
            link.poll();
            assert!(link.login_link().is_none());
        }
    }
}
