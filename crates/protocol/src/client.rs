use super::*;
use anyhow::{Context, Result, bail, ensure};
use serde_json::{Value, json};
use std::{
    io::{BufRead, BufReader, Read, Write},
    os::unix::{net::UnixStream, process::CommandExt},
    process::{Command as Process, Stdio},
    sync::mpsc::{self, Receiver, SyncSender},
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
#[derive(Debug)]
pub enum Notice {
    View(Box<View>),
    Info(String),
    Login(String),
    History(Vec<Event>),
    Disconnected(String),
}
pub struct Link {
    tx: SyncSender<Request>,
    rx: Receiver<Notice>,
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
        let (tx, requests) = mpsc::sync_channel::<Request>(16);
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
                        Ok(req) => match client.call(&req) {
                            Ok(value) => {
                                if matches!(req, Request::History { .. }) {
                                    publish(Notice::History(serde_json::from_value(value)?))?;
                                } else if let Some(url) = value["url"].as_str() {
                                    publish(Notice::Login(url.to_owned()))?;
                                } else if let Some(text) = value["info"].as_str() {
                                    publish(Notice::Info(visible(text)))?;
                                }
                                revision.clear();
                            }
                            Err(err) => {
                                publish(Notice::Info(visible(&err.to_string())))?;
                            }
                        },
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
        Self { tx, rx }
    }
    pub fn send(&self, req: Request) -> Result<()> {
        self.tx
            .try_send(req)
            .map_err(|_| anyhow::anyhow!("连接未就绪或发送队列已满"))
    }
    pub fn poll(&self) -> Option<Notice> {
        self.rx.try_recv().ok()
    }
}
pub fn open_browser(url: &str) -> Result<()> {
    ensure!(
        url.starts_with("https://auth.openai.com/api/accounts/authorize?") || url == USAGE,
        "无效的授权站点"
    );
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
        "plan" => Command::Mode { mode: Mode::Plan },
        "code" => Command::Mode { mode: Mode::Code },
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
