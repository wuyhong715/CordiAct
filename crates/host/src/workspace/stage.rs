//! Landlock permissions are additive. Granting write access on the real project
//! would also grant access to its .git, credentials, state and existing links.
//! Work on an independent, filtered tree. Only the host can publish changes.
use super::{Change, FILE_LIMIT, Workspace, components, protected};
use crate::{io::hash, sandbox::Sandbox};
use anyhow::{Context, Result, bail, ensure};
use rustix::fs::{self, AtFlags, Dir, FileType, Mode, OFlags};
use std::{
    collections::BTreeMap,
    fs::{File, Permissions},
    io::{Read, Write},
    os::unix::fs::{MetadataExt, PermissionsExt},
    path::Path,
    time::{Duration, Instant},
};
use tempfile::TempDir;
use tokio_util::sync::CancellationToken;

const MAX_ENTRIES: usize = 16_384;
const MAX_FILE: usize = 8 * 1024 * 1024;
const MAX_TREE: usize = 96 * 1024 * 1024;
const MAX_CHANGES: usize = 64;
const MAX_OUTPUT: usize = 2 * 1024 * 1024;

struct Original {
    revision: String,
    dev: u64,
    ino: u64,
    mode: u32,
}

pub struct Stage {
    pub dir: TempDir,
    pub backend: crate::sandbox::Backend,
    original: BTreeMap<String, Original>,
    pub omitted: usize,
}

fn ephemeral(name: &str) -> bool {
    matches!(
        name,
        "node_modules"
            | "target"
            | ".venv"
            | ".gradle"
            | "build"
            | "dist"
            | "__pycache__"
            | ".pytest_cache"
            | ".mypy_cache"
            | ".ruff_cache"
    )
}

struct Item {
    path: String,
    bytes: Vec<u8>,
    origin: Original,
}

impl Workspace {
    /// Source traversal uses directory descriptors and never follows a link.
    /// The same checks apply to the command's output, even after its exit.
    fn walk(
        &self,
        copy_to: Option<&Path>,
        cancel: &CancellationToken,
        mut visit: impl FnMut(Item) -> Result<()>,
    ) -> Result<usize> {
        self.check_root()?;
        let until = Instant::now() + Duration::from_secs(20);
        // Queue paths and identities, not open files. The number of open
        // descriptors stays bounded even for very wide directories.
        let root = self.dir.metadata()?;
        let mut stack = vec![(String::new(), root.ino())];
        let mut total = 0;
        let mut count = 0;
        let mut omitted = 0;
        while let Some((base, ino)) = stack.pop() {
            let dir = if base.is_empty() {
                self.dir.try_clone()?
            } else {
                self.directory(&components(&base)?, false)?
                    .context("扫描期间目录已移除")?
            };
            let md = dir.metadata()?;
            ensure!(
                md.dev() == root.dev() && md.ino() == ino,
                "扫描期间目录发生变化"
            );
            for entry in Dir::read_from(&dir)? {
                ensure!(!cancel.is_cancelled(), "已取消沙盒操作");
                ensure!(Instant::now() < until, "沙盒文件扫描超时");
                let entry = entry?;
                let Some(name) = entry.file_name().to_str().ok() else {
                    ensure!(copy_to.is_some(), "沙盒生成了非 UTF-8 路径");
                    omitted += 1;
                    continue;
                };
                if matches!(name, "." | "..") {
                    continue;
                }
                count += 1;
                ensure!(count <= MAX_ENTRIES, "沙盒文件和目录超过 16384 项");
                let path = if base.is_empty() {
                    name.to_owned()
                } else {
                    format!("{base}/{name}")
                };
                if protected(name) || components(&path).is_err() {
                    ensure!(copy_to.is_some(), "沙盒产生了受保护或无效的路径，不回写");
                    omitted += 1;
                    continue;
                }
                let stat = fs::statat(&dir, name, AtFlags::SYMLINK_NOFOLLOW)?;
                let kind = FileType::from_raw_mode(stat.st_mode);
                if kind == FileType::Directory {
                    if ephemeral(name) {
                        omitted += 1;
                        continue;
                    }
                    if self.excluded == Some((stat.st_dev, stat.st_ino))
                        || stat.st_dev != root.dev()
                    {
                        omitted += 1;
                        continue;
                    }
                    if let Some(dest) = copy_to {
                        std::fs::create_dir(dest.join(&path))?;
                    }
                    stack.push((path, stat.st_ino));
                    continue;
                }
                if kind != FileType::RegularFile || stat.st_nlink != 1 || stat.st_dev != root.dev()
                {
                    ensure!(copy_to.is_some(), "不回写链接或特殊文件");
                    omitted += 1;
                    continue;
                }
                let flags = OFlags::RDONLY
                    | OFlags::CLOEXEC
                    | OFlags::NOFOLLOW
                    | OFlags::NONBLOCK
                    | OFlags::NOCTTY;
                let file = File::from(fs::openat(&dir, name, flags, Mode::empty())?);
                let md = file.metadata()?;
                ensure!(
                    md.is_file()
                        && md.nlink() == 1
                        && md.dev() == stat.st_dev
                        && md.ino() == stat.st_ino,
                    "扫描期间文件发生变化"
                );
                ensure!(
                    md.len() <= MAX_FILE as u64,
                    "沙盒文件超过 8 MiB，未复制 {path}"
                );
                let mut bytes = Vec::new();
                file.take(MAX_FILE as u64 + 1).read_to_end(&mut bytes)?;
                total += bytes.len();
                ensure!(
                    bytes.len() <= MAX_FILE && total <= MAX_TREE,
                    "沙盒文件总量超过 96 MiB 或单文件超过 8 MiB"
                );
                if let Some(dest) = copy_to {
                    let mut out = File::create_new(dest.join(&path))?;
                    out.write_all(&bytes)?;
                    // Only the owner can execute copied scripts. Never copy privilege bits.
                    out.set_permissions(Permissions::from_mode(if md.mode() & 0o100 != 0 {
                        0o700
                    } else {
                        0o600
                    }))?;
                }
                let origin = Original {
                    revision: hash(&bytes),
                    mode: md.mode() & 0o777,
                    dev: md.dev(),
                    ino: md.ino(),
                };
                visit(Item {
                    path,
                    bytes,
                    origin,
                })?;
            }
        }
        Ok(omitted)
    }
}

impl Stage {
    pub fn prepare(sandbox: &Sandbox, ws: &Workspace, cancel: &CancellationToken) -> Result<Self> {
        let (dir, backend) = sandbox.temporary(&ws.root)?;
        let mut original = BTreeMap::new();
        let omitted = ws.walk(Some(&dir.path().join("project")), cancel, |item| {
            original.insert(item.path, item.origin);
            Ok(())
        })?;
        Ok(Self {
            dir,
            backend,
            original,
            omitted,
        })
    }

    pub fn publish(
        mut self,
        ws: &Workspace,
        cancel: &CancellationToken,
    ) -> Result<(Vec<String>, usize)> {
        let tree = Workspace::open(&self.dir.path().join("project"))?;
        let mut changes = Vec::new();
        let mut size = 0;
        // Validate *all* candidates before publishing the first change.
        let skipped = tree.walk(None, cancel, |item| {
            let Item {
                path,
                bytes,
                origin,
            } = item;
            let expected = self.original.remove(&path);
            if expected
                .as_ref()
                .is_some_and(|old| old.revision == origin.revision)
            {
                return Ok(());
            }
            size += bytes.len();
            ensure!(
                changes.len() < MAX_CHANGES && size <= MAX_OUTPUT && bytes.len() <= FILE_LIMIT,
                "沙盒回写超限，每次最多 64 个文本文件、2 MiB，单文件最多 512 KiB"
            );
            let current = ws.snapshot(&path)?;
            let matches = match (&current, &expected) {
                (Some(now), Some(old)) => {
                    now.dev == old.dev
                        && now.ino == old.ino
                        && now.mode == old.mode
                        && now.revision() == old.revision
                }
                (None, None) => true,
                _ => false,
            };
            ensure!(matches, "项目文件已变化，未覆盖 {path}");
            let text = String::from_utf8(bytes).context("不能回写二进制文件")?;
            changes.push(Change::prepare(path, current, text)?);
            Ok(())
        })?;
        ensure!(
            self.original.is_empty(),
            "沙盒不回写删除或重命名，请核对修改"
        );
        let mut written = Vec::new();
        for change in changes {
            let path = change.path.clone();
            let applied = if cancel.is_cancelled() {
                Err(anyhow::anyhow!("已取消"))
            } else {
                ws.apply(change)
            };
            if let Err(e) = applied {
                if written.is_empty() {
                    return Err(e);
                }
                bail!(
                    "已写入 {} 个文件，后续回写停止，请核对项目。{e:#}",
                    written.len()
                );
            }
            written.push(path);
        }
        Ok((written, skipped))
    }
}
