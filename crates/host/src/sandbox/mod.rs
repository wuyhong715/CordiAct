//! The daemon never restricts its own threads. Re-exec this binary in a
//! fresh working tree, then install both kernel filters before execve.
mod linux;

use anyhow::{Context, Result, ensure};
use cordiact_protocol::{SandboxStatus, private_dir};
use std::{
    fs,
    path::{Path, PathBuf},
    process::{Command, Stdio},
};
use tempfile::TempDir;

pub const ARG: &str = "--internal-command-sandbox";
pub const PATH: &str = "/usr/bin:/bin";
pub struct Sandbox {
    pub status: SandboxStatus,
    root: PathBuf,
    backend: Option<Backend>,
}

pub fn enter() -> ! {
    let error = linux::exec().unwrap_err();
    eprintln!("沙盒拒绝启动，未在沙盒外重试。{error:#}");
    std::process::exit(125)
}

#[derive(Clone, Copy)]
pub enum Backend {
    Landlock,
    Bubblewrap,
}
impl Backend {
    pub fn name(self) -> &'static str {
        match self {
            Self::Landlock => "Landlock + seccomp",
            Self::Bubblewrap => "Bubblewrap + seccomp",
        }
    }
    pub fn helper(self, dir: &Path, writable: bool) -> Result<Command> {
        let mut c = match self {
            Self::Landlock => {
                let mut c = Command::new("/proc/self/exe");
                c.current_dir(dir.join("project"))
                    .arg(ARG)
                    .arg(if writable {
                        "workspace-write"
                    } else {
                        "read-only"
                    })
                    .env_clear()
                    .env("HOME", dir.join("scratch"))
                    .env("TMPDIR", dir.join("scratch"));
                c
            }
            Self::Bubblewrap => {
                // A user namespace cannot resolve the parent's /proc/PID/exe.
                // Check the installed path before it is bound read-only.
                use std::os::unix::fs::MetadataExt;
                let path = std::env::current_exe()?;
                let running = fs::metadata("/proc/self/exe")?;
                let installed = path.metadata()?;
                ensure!(
                    running.dev() == installed.dev() && running.ino() == installed.ino(),
                    "运行时已更新，请重启底座后再运行命令"
                );
                let mut c = Command::new("/usr/bin/bwrap");
                c.current_dir("/")
                    .env_clear()
                    .env("HOME", "/tmp")
                    .env("TMPDIR", "/tmp")
                    .args([
                        "--unshare-all",
                        "--unshare-user",
                        "--disable-userns",
                        "--cap-drop",
                        "ALL",
                        "--die-with-parent",
                    ]);
                for path in linux::RUNTIME
                    .iter()
                    .copied()
                    .chain(["/etc/ld.so.cache", "/etc/localtime"])
                {
                    if Path::new(path).exists() {
                        c.args(["--ro-bind", path, path]);
                    }
                }
                c.args(["--dev", "/dev", "--ro-bind"])
                    .arg(path)
                    .arg("/cordiactd")
                    .arg(if writable { "--bind" } else { "--ro-bind" })
                    .arg(dir.join("project"))
                    .arg("/work")
                    .arg("--bind")
                    .arg(dir.join("scratch"))
                    .arg("/tmp")
                    .args([
                        "--remount-ro",
                        "/",
                        "--chdir",
                        "/work",
                        "--",
                        "/cordiactd",
                        ARG,
                        "namespace",
                    ]);
                c
            }
        };
        c.env("PATH", PATH)
            .env("LANG", "C.UTF-8")
            .env("LC_ALL", "C.UTF-8")
            .env("NO_COLOR", "1")
            .env("TERM", "dumb")
            .env("PYTHONDONTWRITEBYTECODE", "1")
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        Ok(c)
    }
}

fn temporary(root: &Path) -> Result<TempDir> {
    let temp = tempfile::Builder::new().prefix("job-").tempdir_in(root)?;
    fs::create_dir(temp.path().join("project"))?;
    fs::create_dir(temp.path().join("scratch"))?;
    Ok(temp)
}

fn probe(root: &Path) -> Result<Backend> {
    private_dir(root)?;
    linux::check_paths(root)?;
    // The daemon lock is held. Only remove abandoned private job directories.
    for entry in fs::read_dir(root)? {
        let entry = entry?;
        if entry.file_type()?.is_dir() && entry.file_name().as_encoded_bytes().starts_with(b"job-")
        {
            fs::remove_dir_all(entry.path())?;
        }
    }
    let temp = temporary(root)?;
    fs::write(temp.path().join("outside"), b"test")?;
    let backends: &[Backend] = match std::env::var("CORDIACT_SANDBOX_BACKEND").as_deref() {
        Ok("auto") | Err(std::env::VarError::NotPresent) => {
            &[Backend::Landlock, Backend::Bubblewrap]
        }
        Ok("landlock") => &[Backend::Landlock],
        Ok("bubblewrap") => &[Backend::Bubblewrap],
        _ => anyhow::bail!("沙盒后端必须为 auto、landlock 或 bubblewrap"),
    };
    for &backend in backends {
        // Fallback is limited to trusted self-tests. A real command is never
        // retried, even if the selected kernel isolation later fails to start.
        let test = |writable, script| {
            backend.helper(temp.path(), writable).is_ok_and(|mut cmd| {
                cmd.args(["/bin/sh", "-c", script])
                    .output()
                    .is_ok_and(|c| c.status.success())
            })
        };
        if test(
            true,
            "printf ok > inside && ! ( : < ../outside ) && ! ( : > ../outside )",
        ) && test(false, "test -r inside && ! ( : > inside )")
            && fs::read(temp.path().join("outside"))? == b"test"
            && fs::read(temp.path().join("project/inside"))? == b"ok"
        {
            return Ok(backend);
        }
    }
    anyhow::bail!("需要 seccomp 以及 Landlock ABI ≥ 3 或支持用户命名空间的 /usr/bin/bwrap")
}

impl Sandbox {
    pub fn open(state: &Path) -> Self {
        let root = state.join("sandboxes");
        let (status, backend) = match probe(&root) {
            Ok(backend) => (
                SandboxStatus {
                    available: true,
                    detail: format!("{} · 已就绪", backend.name()),
                },
                Some(backend),
            ),
            Err(e) => (
                SandboxStatus {
                    available: false,
                    detail: format!("不可用，已阻止沙盒命令。{e}"),
                },
                None,
            ),
        };
        Self {
            status,
            root,
            backend,
        }
    }

    pub fn temporary(&self, project: &Path) -> Result<(TempDir, Backend)> {
        ensure!(self.status.available, "{}", self.status.detail);
        linux::check_paths(project)?;
        Ok((temporary(&self.root)?, self.backend.context("沙盒未就绪")?))
    }
}
