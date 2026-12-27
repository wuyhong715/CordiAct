//! Linux primitives for the local app-server pid backend. Adapted from
//! OpenAI Codex rust-v0.180.0 app-server-daemon/src/backend/pid.rs.
//! A stale state file must never signal the process that reused a pid.
use anyhow::{Context, Result, ensure};
use rustix::process::{Pid, PidfdFlags, Signal, getuid, pidfd_open, pidfd_send_signal};
use serde::Deserialize;
use serde_json::{Value, json};
use std::fs;
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Instance {
    pid: i32,
    node: PathBuf,
    module: PathBuf,
    start: Option<String>,
}

pub(super) fn control(home: &Path, method: &str, params: Value) -> Result<Value> {
    let instance: Instance = serde_json::from_value(params)?;
    ensure!(instance.pid > 1, "invalid daemon pid");
    let pid = Pid::from_raw(instance.pid).context("invalid daemon pid")?;
    let fd = match pidfd_open(pid, PidfdFlags::empty()) {
        Ok(fd) => fd,
        Err(rustix::io::Errno::SRCH) => return Ok(Value::Null),
        Err(e) => return Err(e.into()),
    };
    let root = PathBuf::from(format!("/proc/{}", instance.pid));
    let Ok(stat) = fs::read_to_string(root.join("stat")) else {
        return Ok(Value::Null);
    };
    let rest = stat.rsplit_once(") ").context("invalid daemon stat")?.1;
    let start = rest
        .split_ascii_whitespace()
        .nth(19)
        .context("missing daemon start time")?;
    if rest.starts_with("Z ") || instance.start.as_deref().is_some_and(|s| s != start) {
        return Ok(Value::Null);
    }
    let endpoint = format!(
        "unix://{}",
        home.join("app-server-control/app-server-control.sock")
            .display()
    );
    let Ok(command) = fs::read(root.join("cmdline")) else {
        return Ok(Value::Null);
    };
    let args: Vec<_> = command.split(|v| *v == 0).take(5).collect();
    if args
        != [
            instance.node.as_os_str().as_encoded_bytes(),
            instance.module.as_os_str().as_encoded_bytes(),
            b"app-server",
            b"--listen",
            endpoint.as_bytes(),
        ]
        || !instance.module.ends_with("cli.mjs")
        || !instance.module.is_absolute()
        || fs::metadata(&root)?.uid() != getuid().as_raw()
        || fs::read_link(root.join("exe"))? != instance.node
    {
        return Ok(Value::Null);
    }
    if method == "daemon/stop" {
        ensure!(instance.start.is_some(), "missing daemon identity");
        pidfd_send_signal(&fd, Signal::TERM)?;
    }
    Ok(json!(start))
}
