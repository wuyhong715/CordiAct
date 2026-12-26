#![forbid(unsafe_code)]
mod doctor;
mod tui;

use anyhow::{Result, bail, ensure};
use clap::{Parser, Subcommand};
use cordiact_protocol::{
    Client, Command, Project, Provider, Request, View, event_title, input, visible,
};
use std::{
    io::{self, IsTerminal},
    path::PathBuf,
    thread,
    time::Duration,
};

#[derive(Parser)]
#[command(version, about = "CordiAct 编程 Agent。无子命令时打开交互终端。")]
struct Args {
    #[command(flatten)]
    project: Project,
    #[command(subcommand)]
    action: Option<Action>,
}
#[derive(Subcommand)]
enum Action {
    /// 离线检查安装、内置 Agent、X11 与 CordiHost 入口
    Doctor {
        #[arg(long)]
        json: bool,
    },
    /// 非交互提交。需要审批时拒绝该步，不从管道接受授权
    Ask {
        prompt: String,
        #[arg(long)]
        json: bool,
    },
    /// 显示会话、模式和控制端
    Status {
        #[arg(long)]
        json: bool,
    },
    /// 只读查看当前团队任务板、依赖、成员与最近消息
    Team {
        #[arg(long)]
        json: bool,
    },
    /// 读取最近的事件
    History {
        #[arg(long)]
        json: bool,
        #[arg(long, default_value = "")]
        before: String,
    },
    /// 显示或管理插件
    Plugins {
        #[command(subcommand)]
        command: Option<Plugin>,
    },
    /// 指定推理路线，API 费用与 ChatGPT 套餐分开
    Model {
        provider: Provider,
        #[arg(default_value = "")]
        model: String,
    },
    /// 打开本项目的独立图形工作台
    Gui,
}
#[derive(Subcommand)]
enum Plugin {
    /// 校验归档并保存，不执行其中的代码
    Install { source: String },
    /// 信任并加载本机可执行代码。插件可能访问用户数据和系统资源
    Enable {
        package: String,
        #[arg(long)]
        trust: bool,
    },
    /// 停用指定插件，省略时恢复发行组合
    Disable { package: Option<String> },
    /// 恢复先前的锁定组合
    Rollback {
        #[arg(long)]
        trust: bool,
    },
    /// 移除循环服务以诊断组合
    NoLoop,
    /// 重新加载当前组合
    Reload,
}
fn ask(mut client: Client, view: View, prompt: String, json: bool) -> Result<()> {
    ensure!(view.owner, "当前会话由其他客户端控制");
    let req = input(&view, &prompt)?;
    ensure!(
        matches!(
            req,
            Request::Control {
                command: Command::Submit { .. },
                ..
            }
        ),
        "ask 只接受任务或插件动作"
    );
    let result = client.call(&req)?;
    let turn = result["turn"].as_str().unwrap_or_default();
    let mut revision = view.revision;
    let mut refused = false;
    loop {
        thread::sleep(Duration::from_millis(85));
        let Some(s) = client.snapshot(&revision)? else {
            continue;
        };
        revision = s.revision.clone();
        if s.turn.as_deref() == Some(turn) {
            if s.pending.is_some() && s.owner {
                client.call(&s.control(s.decide(false)?))?;
                refused = true;
            }
            continue;
        }
        let events: Vec<_> = s.events.iter().filter(|e| e.turn == turn).collect();
        let Some(event) = events.last() else {
            bail!("任务已结束，请通过 history 查看结果")
        };
        if json {
            println!("{}", serde_json::to_string(&events)?);
        } else {
            println!("{}", visible(&event.text));
        }
        ensure!(
            !refused,
            "非交互模式已拒绝待审操作，请在交互终端或图形工作台重试"
        );
        ensure!(event.kind == "assistant", "任务未成功结束");
        break;
    }
    Ok(())
}
fn main() -> Result<()> {
    let Args {
        mut project,
        action,
    } = Args::parse();
    let Some(action) = action else {
        ensure!(
            io::stdin().is_terminal() && io::stdout().is_terminal(),
            "交互模式需要终端。可使用 cordiact ask '任务' 或 cordiact status"
        );
        return tui::start(project);
    };
    if let Action::Doctor { json } = action {
        return doctor::check(json);
    }
    if matches!(action, Action::Gui) {
        let mut gui = std::process::Command::new(cordiact_protocol::sibling("cordiact-gui")?);
        gui.arg("-C")
            .arg(&project.workspace)
            .arg("-s")
            .arg(project.session);
        if project.observe {
            gui.arg("--observe");
        }
        ensure!(gui.status()?.success(), "工作台退出异常");
        return Ok(());
    }
    project.observe |= matches!(
        action,
        Action::Team { .. }
            | Action::Status { .. }
            | Action::History { .. }
            | Action::Plugins { command: None }
    );
    let (mut c, v) = Client::connect(&project, "cli")?;
    match action {
        Action::Gui | Action::Doctor { .. } => unreachable!(),
        Action::Ask { prompt, json } => ask(c, v, prompt, json)?,
        Action::Status { json } => println!(
            "{}",
            if json {
                serde_json::to_string(&v)?
            } else {
                v.status()
            }
        ),
        Action::Team { json } => {
            if json {
                println!("{}", serde_json::to_string(&v.team)?);
            } else {
                println!("{}", visible(&v.board_info()));
            }
        }
        Action::History { json, before } => {
            let page = c.call(&Request::History { before })?;
            if json {
                println!("{page}");
            } else {
                for e in serde_json::from_value::<Vec<cordiact_protocol::Event>>(page)? {
                    println!(
                        "{}  {}\n{}\n",
                        e.seq,
                        event_title(&e.kind),
                        visible(&e.text)
                    );
                }
            }
        }
        Action::Plugins { command: None } => println!("{}", v.plugins()),
        Action::Plugins { command: Some(p) } => {
            let command = match p {
                Plugin::Install { source } => Command::Install {
                    source: if source.starts_with("npm:") {
                        source
                    } else {
                        PathBuf::from(source)
                            .canonicalize()?
                            .to_string_lossy()
                            .into()
                    },
                },
                Plugin::Enable { package, trust } => Command::Enable { package, trust },
                Plugin::Disable { package } => Command::Disable { package },
                Plugin::Rollback { trust } => Command::Rollback { trust },
                Plugin::Reload => Command::Reload,
                Plugin::NoLoop => Command::NoLoop,
            };
            let result = c.call(&v.control(command))?;
            if let Some(info) = result["info"].as_str() {
                println!("{}", visible(info));
            }
        }
        Action::Model { provider, model } => {
            c.call(&v.control(Command::Model { provider, model }))?;
            if let Some(v) = c.snapshot("")? {
                println!("{}", v.billing());
            }
        }
    }
    Ok(())
}
