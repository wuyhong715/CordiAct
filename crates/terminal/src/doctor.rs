//! Installation diagnostics are independent of any project or user account.
use anyhow::{Result, ensure};
use cordiact_protocol::{CORDI, sibling};
use serde_json::{Value, json};
use std::{
    env::consts::{ARCH, OS},
    os::unix::fs::PermissionsExt,
    path::Path,
    process::{Command, Stdio},
};

fn executable(path: &str) -> bool {
    Path::new(path)
        .metadata()
        .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
}

fn probe(program: &str, flag: &str) -> Option<Vec<u8>> {
    let child = Command::new(sibling(program).ok()?)
        .current_dir("/")
        .arg(flag)
        .env_remove("CORDIACT_API_KEY")
        .env_remove("OPENAI_API_KEY")
        .env_remove("CORDIACT_API_BASE")
        .env_remove("CORDIACT_API_MODEL")
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .output()
        .ok()?;
    child.status.success().then_some(child.stdout)
}

pub fn check(as_json: bool) -> Result<()> {
    let agent = probe("cordiactd", "--probe")
        .and_then(|payload| serde_json::from_slice::<Value>(&payload).ok())
        .filter(|report| report["node_major"] == 26 && report["plugins"].is_u64());
    let display = probe("cordiact-gui", "--check-display").is_some();
    let phone = executable(CORDI);
    let opener = executable("/usr/bin/xdg-open");
    let version = env!("CARGO_PKG_VERSION");
    if as_json {
        println!(
            "{}",
            json!({
                "version":version,"os":OS,"arch":ARCH,"ok":agent.is_some(),
                "agent":agent,"x11":display,"cordi":phone,"xdg_open":opener
            })
        );
    } else {
        println!("CordiAct {version} · {OS} {ARCH}");
        if let Some(report) = &agent {
            println!(
                "底座与 Node.js 26 握手成功 · {} 个发行插件 · {} 个动作 · {} 项工具",
                report["plugins"], report["actions"], report["tools"]
            );
        }
        println!(
            "工作台    {}",
            if display {
                "已连接 X11"
            } else {
                "X11 不可用。可继续使用终端，或在 CordiHost 中先打开桌面。"
            }
        );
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
