//! Process groups let the daemon cancel the common case (a command and
//! children). They are not a sandbox. A program can create another session.
use crate::workspace::Workspace;
use anyhow::{Context, Result, ensure};
use rustix::process::{Pid, Signal, kill_process_group};
use serde_json::{Value, json};
use std::{
    path::Path,
    process::{ExitStatus, Stdio},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt},
    process::{Child, Command},
    time::timeout,
};
use tokio_util::sync::CancellationToken;

pub const SECONDS: u64 = 120;
const LIMIT: usize = 64 * 1024;
const SYSTEM_PATH: &str = "/usr/local/bin:/usr/bin:/bin";

/// Capture the explicitly configured development directories once, before
/// approval. The Node worker and MCP server have separate environments.
pub struct ToolEnvironment {
    path: String,
    home: Option<String>,
}
impl ToolEnvironment {
    pub fn configured() -> Result<Self> {
        let setting = |key: &str| -> Result<Option<String>> {
            let Some(raw) = std::env::var_os(key) else {
                return Ok(None);
            };
            let value = raw
                .into_string()
                .map_err(|_| anyhow::anyhow!("{key} 需要 UTF-8 路径"))?;
            ensure!(
                value.len() <= 4096
                    && cordiact_protocol::visible(&value) == value
                    && !value.contains('\n'),
                "{key} 含不可显示字符或过长"
            );
            Ok(Some(value))
        };
        let mut path = SYSTEM_PATH.to_owned();
        if let Some(extra) = setting("CORDIACT_TOOL_PATH")? {
            ensure!(
                std::env::split_paths(&extra).all(|part| part.is_absolute()),
                "CORDIACT_TOOL_PATH 只能包含用冒号分隔的绝对路径"
            );
            path = format!("{extra}:{SYSTEM_PATH}");
        }
        let home = setting("CORDIACT_TOOL_HOME")?;
        ensure!(
            home.as_ref().is_none_or(|v| Path::new(v).is_absolute()),
            "CORDIACT_TOOL_HOME 需要绝对路径"
        );
        Ok(Self { path, home })
    }
}

pub fn validate(program: &str, args: &[String]) -> Result<()> {
    ensure!(
        !program.is_empty() && program.len() <= 2048 && !program.chars().any(char::is_control),
        "程序名无效"
    );
    ensure!(
        args.len() <= 128
            && args.iter().map(String::len).sum::<usize>() <= 32 * 1024
            && args.iter().all(|a| !a.contains('\0')),
        "命令参数过长或含空字符"
    );
    Ok(())
}
pub fn command(root: &Path, program: &str, args: &[String]) -> Command {
    let mut cmd = Command::new(program);
    cmd.current_dir(root)
        .args(args)
        .process_group(0)
        .kill_on_drop(true)
        .env_clear()
        .env("PATH", SYSTEM_PATH)
        .env("LANG", "C.UTF-8")
        .env("LC_ALL", "C.UTF-8")
        .env("TERM", "dumb")
        .env("NO_COLOR", "1")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    cmd
}

pub struct Group(Option<Pid>);
impl Group {
    pub fn of(child: &Child) -> Self {
        Self(child.id().and_then(|n| Pid::from_raw(n as i32)))
    }
    pub fn kill(&mut self) {
        if let Some(pid) = self.0.take() {
            let _ = kill_process_group(pid, Signal::KILL);
        }
    }
}
impl Drop for Group {
    fn drop(&mut self) {
        self.kill();
    }
}

pub fn preview(
    workspace: &Workspace,
    program: &str,
    args: &[String],
    env: &ToolEnvironment,
) -> Result<String> {
    validate(program, args)?;
    Ok(format!(
        "进程将以当前 Linux 用户身份运行，可访问项目以外的数据和网络。\n目录  {}\n超时  {SECONDS} 秒\nPATH  {}\nHOME  {}\n程序  {}\n参数  {}",
        workspace.root.display(),
        env.path,
        env.home.as_deref().unwrap_or("未传入"),
        serde_json::to_string(program)?,
        serde_json::to_string_pretty(args)?
    ))
}
async fn drain(mut reader: impl AsyncRead + Unpin) -> Result<(String, usize)> {
    let mut data = Vec::new();
    let mut buf = [0u8; 8192];
    let mut total = 0usize;
    loop {
        let n = reader.read(&mut buf).await?;
        if n == 0 {
            break;
        }
        total = total.saturating_add(n);
        data.extend_from_slice(&buf[..n.min(LIMIT - data.len())]);
    }
    let skipped = total - data.len();
    let mut text = String::from_utf8_lossy(&data).into_owned();
    if skipped > 0 {
        text.push_str(&format!("\n… 另有 {skipped} 字节已省略\n"));
    }
    Ok((text, skipped))
}
pub async fn run(
    workspace: &Workspace,
    program: &str,
    args: &[String],
    env: &ToolEnvironment,
    cancel: &CancellationToken,
) -> Result<Value> {
    validate(program, args)?;
    workspace.check_root()?;
    ensure!(!cancel.is_cancelled(), "已取消，未启动程序");
    let mut cmd = command(&workspace.root, program, args);
    cmd.env("PATH", &env.path);
    if let Some(home) = &env.home {
        cmd.env("HOME", home);
    }
    let mut child = match cmd.spawn() {
        Ok(child) => child,
        Err(e) => {
            return Ok(json!({
                "exit_code":null, "signal":null, "reason":"程序未启动",
                "stdout":"", "stderr":format!("无法启动程序 {program}：{e}"),
                "omitted_stdout":0,"omitted_stderr":0
            }));
        }
    };
    let mut group = Group::of(&child);
    let stdout = child.stdout.take().context("缺少输出管道")?;
    let stderr = child.stderr.take().context("缺少错误管道")?;
    let wait = async {
        let (status, reason): (Option<ExitStatus>, &str) = tokio::select! {
            biased;
            result=child.wait()=>(Some(result?),""),
            ()=cancel.cancelled()=>(None,"已取消"),
            ()=tokio::time::sleep(Duration::from_secs(SECONDS))=>(None,"命令超时"),
        };
        group.kill();
        let exit = match status {
            Some(s) => s,
            None => timeout(Duration::from_secs(4), child.wait()).await??,
        };
        Ok::<_, anyhow::Error>((exit, reason))
    };
    // Bound the drain even if a detached process has inherited a pipe.
    let (tx, rx) = tokio::sync::oneshot::channel();
    let exit = async {
        let result = wait.await;
        let _ = tx.send(());
        result
    };
    let output = async {
        let copy = async { tokio::try_join!(drain(stdout), drain(stderr)) };
        tokio::pin!(copy);
        tokio::select! {
            result=&mut copy=>result,
            _=rx=>timeout(Duration::from_secs(2),copy).await.context("子进程仍占用输出管道")?,
        }
    };
    let (status, buffers) = tokio::join!(exit, output);
    let (exit, reason) = status?;
    let ((stdout, omitted_out), (stderr, omitted_err)) = buffers?;
    use std::os::unix::process::ExitStatusExt;
    Ok(
        json!({"exit_code":exit.code(),"signal":exit.signal(),"reason":reason,
        "stdout":stdout,"stderr":stderr,"omitted_stdout":omitted_out,"omitted_stderr":omitted_err}),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn drains_both_streams_after_limit_and_reports_real_exit() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let ws = Workspace::open(tmp.path())?;
        let args=vec!["-c".into(),"head -c 10485760 /dev/zero | tr '\\000' 'x'; head -c 10485760 /dev/zero | tr '\\000' 'y' >&2; exit 7".into()];
        let result = run(
            &ws,
            "/bin/sh",
            &args,
            &ToolEnvironment::configured()?,
            &CancellationToken::new(),
        )
        .await?;
        assert_eq!(result["exit_code"], 7);
        assert_eq!(result["omitted_stdout"], 10485760 - LIMIT);
        assert_eq!(result["omitted_stderr"], 10485760 - LIMIT);
        Ok(())
    }
    #[tokio::test]
    async fn can_stop_a_running_group() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let ws = Workspace::open(tmp.path())?;
        let token = CancellationToken::new();
        let env = ToolEnvironment::configured()?;
        let args = vec!["-c".into(), "sleep 30 & wait".into()];
        let (_, result) = tokio::join!(
            async {
                tokio::time::sleep(Duration::from_millis(50)).await;
                token.cancel();
            },
            timeout(
                Duration::from_secs(3),
                run(&ws, "/bin/sh", &args, &env, &token)
            )
        );
        assert_eq!(result??["reason"], "已取消");
        Ok(())
    }
}
