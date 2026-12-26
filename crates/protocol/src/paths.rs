use anyhow::{Context, Result, ensure};
use rustix::process::geteuid;
use sha2::{Digest, Sha256};
use std::{
    env, fs,
    os::unix::fs::{DirBuilderExt, MetadataExt},
    path::{Path, PathBuf},
};

pub struct Paths {
    pub state: PathBuf,
    pub socket: PathBuf,
}
pub fn private_dir(dir: &Path) -> Result<()> {
    fs::DirBuilder::new()
        .mode(0o700)
        .recursive(true)
        .create(dir)
        .with_context(|| format!("无法创建 {}", dir.display()))?;
    let m = fs::symlink_metadata(dir)?;
    ensure!(
        m.is_dir() && m.uid() == geteuid().as_raw() && m.mode() & 0o077 == 0,
        "目录必须仅属于本人且权限为 0700：{}",
        dir.display()
    );
    Ok(())
}
impl Paths {
    pub fn discover() -> Result<Self> {
        let state = if let Some(root) = env::var_os("CORDIACT_HOME") {
            PathBuf::from(root)
        } else {
            let base = env::var_os("XDG_STATE_HOME")
                .map(PathBuf::from)
                .or_else(|| env::var_os("HOME").map(|d| PathBuf::from(d).join(".local/state")))
                .context("请设置 HOME 或 CORDIACT_HOME")?;
            base.join("cordiact")
        };
        ensure!(state.is_absolute(), "状态目录必须为绝对路径");
        private_dir(&state)?;
        let state = state.canonicalize()?;
        let mut socket = state.join("runtime.sock");
        if socket.as_os_str().len() >= 104 {
            let key = format!("{:x}", Sha256::digest(state.as_os_str().as_encoded_bytes()));
            let tmp = PathBuf::from(format!(
                "/tmp/cordiact-{}-{}",
                geteuid().as_raw(),
                &key[..24]
            ));
            private_dir(&tmp)?;
            socket = tmp.join("runtime.sock");
        }
        Ok(Self { state, socket })
    }
}
pub fn sibling(name: &str) -> Result<PathBuf> {
    let p = env::current_exe()?.with_file_name(name);
    ensure!(
        p.is_file(),
        "未找到 {name}，请安装完整发行包。开发环境先构建整个 workspace。"
    );
    Ok(p)
}
