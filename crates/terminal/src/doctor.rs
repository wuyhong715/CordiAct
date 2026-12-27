//! Installation diagnostics are independent of any project or user account.
use anyhow::{Result, ensure};
use cordiact_protocol::{CORDI, sibling};
use serde_json::{Value, json};
use std::{
    env::consts::{ARCH, OS},
    os::unix::fs::PermissionsExt,
    path::Path,
    process::{Command, Output, Stdio},
};

fn executable(path: &str) -> bool {
    Path::new(path)
        .metadata()
        .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
}

fn probe(program: &str, flag: &str) -> Option<Output> {
    Command::new(sibling(program).ok()?)
        .current_dir("/")
        .arg(flag)
        .env_remove("CORDIACT_API_KEY")
        .env_remove("OPENAI_API_KEY")
        .env_remove("CORDIACT_API_BASE")
        .env_remove("CORDIACT_API_MODEL")
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .output()
        .ok()
}

pub fn check(as_json: bool) -> Result<()> {
    let agent = probe("cordiactd", "--probe")
        .filter(|child| child.status.success())
        .and_then(|child| serde_json::from_slice::<Value>(&child.stdout).ok())
        .filter(|report| report["node_major"] == 26 && report["plugins"].is_u64());
    let gui = probe("cordiact-gui", "--check-display");
    let display = gui.as_ref().is_some_and(|child| child.status.success());
    let missing = gui
        .filter(|child| child.status.code() == Some(3))
        .and_then(|child| String::from_utf8(child.stdout).ok())
        .map(|name| cordiact_protocol::visible(name.trim()));
    let phone = executable(CORDI);
    let opener = executable("/usr/bin/xdg-open");
    let version = env!("CARGO_PKG_VERSION");
    if as_json {
        println!(
            "{}",
            json!({
                "version":version,"os":OS,"arch":ARCH,"ok":agent.is_some(),
                "agent":agent,"x11":display,"x11_missing_library":missing,"cordi":phone,"xdg_open":opener
            })
        );
    } else {
        println!("CordiAct {version} · {OS} {ARCH}");
        if let Some(report) = &agent {
            println!(
                "底座与 Node.js 26 握手成功 · {} 个发行插件 · {} 个动作 · {} 项工具",
                report["plugins"], report["actions"], report["tools"]
            );
            println!(
                "命令沙盒  {}",
                report["sandbox"]["detail"]
                    .as_str()
                    .unwrap_or("当前版本未提供")
            );
        }
        if let Some(library) = missing {
            println!("工作台    无法加载 {library} 或其依赖。请核对 X11 系统库和完整安装包。");
        } else if display {
            println!("工作台    已连接 X11");
        } else {
            println!("工作台    X11 不可用。可继续使用终端，或在 CordiHost 中先打开桌面。");
        }
        println!(
            "手机工具  {}",
            if phone {
                "已找到 cordi，尚未连接手机"
            } else {
                "未找到 cordi，独立 Linux 可以跳过"
            }
        );
        println!(
            "浏览器    {}",
            if opener {
                "已找到 xdg-open，登录还需浏览器能访问本机回环"
            } else {
                "未找到 xdg-open，登录时请手动在同机浏览器中打开链接"
            }
        );
    }
    ensure!(
        agent.is_some(),
        "底座或内置 Agent 未就绪。请检查完整安装，开发环境请核对 Node.js 26 和 pnpm build 输出。"
    );
    Ok(())
}
