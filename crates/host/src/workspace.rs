//! Workspace file operations are relative to an open directory. Every path
//! component is opened separately, so an intermediate symlink is never followed.
mod stage;
pub use stage::Stage;
use std::fs::{File, Permissions};
use std::io::{Read, Write};
use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use anyhow::{Context, Result, bail, ensure};
use rustix::fs::{self, AtFlags, Dir, FileType, Mode, OFlags};
use rustix::io::Errno;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use similar::TextDiff;

const FILE_LIMIT: usize = 512 * 1024;
const PAGE_LIMIT: usize = 24 * 1024;
const MAX_DIFF: usize = 128 * 1024;
const DIR_FLAGS: OFlags = OFlags::RDONLY
    .union(OFlags::DIRECTORY)
    .union(OFlags::CLOEXEC)
    .union(OFlags::NOFOLLOW);

pub struct Workspace {
    pub root: PathBuf,
    dir: File,
    excluded: Option<(u64, u64)>,
}

#[derive(PartialEq)]
struct Snapshot {
    text: String,
    mode: u32,
    dev: u64,
    ino: u64,
}

impl Snapshot {
    fn revision(&self) -> String {
        format!("{:x}", Sha256::digest(self.text.as_bytes()))
    }
}

pub struct Change {
    pub path: String,
    pub diff: String,
    before: Option<Snapshot>,
    after: String,
}

fn protected(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    matches!(
        lower.as_str(),
        ".git"
            | ".hg"
            | ".svn"
            | ".ssh"
            | ".gnupg"
            | ".aws"
            | ".kube"
            | ".netrc"
            | ".npmrc"
            | ".pypirc"
            | ".git-credentials"
            | ".docker"
            | ".codex"
            | ".cordiact"
            | ".claude"
            | ".config"
            | ".local"
            | ".bash_history"
            | ".zsh_history"
            | "id_rsa"
            | "id_ed25519"
            | "credentials"
            | "credentials.json"
            | "credentials.toml"
    ) || lower == ".env"
        || lower.starts_with(".env.")
        || lower.starts_with(".cordi-")
        || [".key", ".p12", ".pfx", ".pem", ".jks", ".keystore"]
            .iter()
            .any(|ext| lower.ends_with(ext))
}

fn components(path: &str) -> Result<Vec<&str>> {
    ensure!(
        !path.is_empty()
            && path.len() <= 2048
            && !path.contains('\\')
            && !path.chars().any(char::is_control),
        "路径无效"
    );
    let mut parts = Vec::new();
    for part in path.split('/') {
        ensure!(
            !part.is_empty() && part != ".." && part.len() <= 255,
            "请使用工作区内的相对路径"
        );
        if part == "." {
            continue;
        }
        ensure!(!protected(part), "拒绝访问受保护路径");
        parts.push(part);
    }
    ensure!(parts.len() <= 64, "路径过深");
    Ok(parts)
}

fn file_parts(path: &str) -> Result<(Vec<&str>, &str)> {
    let mut parts = components(path)?;
    ensure!(!path.ends_with("/."), "请输入文件名");
    let name = parts.pop().context("请输入文件名")?;
    Ok((parts, name))
}

fn clipped(text: &str, limit: usize) -> &str {
    &text[..text.floor_char_boundary(limit)]
}

fn read_at(dir: &File, name: &str) -> Result<Option<Snapshot>> {
    let flags =
        OFlags::RDONLY | OFlags::CLOEXEC | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::NOCTTY;
    let fd = match fs::openat(dir, name, flags, Mode::empty()) {
        Ok(fd) => fd,
        Err(Errno::NOENT) => return Ok(None),
        Err(e) => return Err(e).context("无法打开文件，禁止符号链接"),
    };
    let file = File::from(fd);
    let meta = file.metadata()?;
    ensure!(meta.is_file() && meta.nlink() == 1, "只支持独立的普通文件");
    ensure!(meta.len() <= FILE_LIMIT as u64, "文件超过 512 KiB");
    let mut text = String::new();
    file.take(FILE_LIMIT as u64 + 1)
        .read_to_string(&mut text)
        .context("只支持 UTF-8 文件")?;
    ensure!(
        text.len() <= FILE_LIMIT && !text.contains('\0'),
        "文件过大或含二进制数据"
    );
    Ok(Some(Snapshot {
        text,
        mode: meta.mode() & 0o777,
        dev: meta.dev(),
        ino: meta.ino(),
    }))
}

impl Workspace {
    pub fn open(path: &Path) -> Result<Self> {
        let root = path.canonicalize().context("找不到工作区")?;
        ensure!(root.is_dir(), "工作区必须是目录");
        ensure!(
            root.parent().is_some(),
            "请指定项目目录，不能使用系统根目录"
        );
        let dir = File::from(fs::open(&root, DIR_FLAGS, Mode::empty())?);
        Ok(Self {
            root,
            dir,
            excluded: None,
        })
    }

    pub fn exclude_state(&mut self, state: &Path) -> Result<()> {
        ensure!(!self.root.starts_with(state), "不能打开运行时状态目录");
        let meta = state.metadata()?;
        self.excluded = Some((meta.dev(), meta.ino()));
        Ok(())
    }
    pub fn check_root(&self) -> Result<()> {
        let old = self.dir.metadata()?;
        let current = self.root.symlink_metadata()?;
        ensure!(
            old.dev() == current.dev() && old.ino() == current.ino(),
            "工作区根目录已变化，请重新启动"
        );
        Ok(())
    }

    fn directory(&self, parts: &[&str], create: bool) -> Result<Option<File>> {
        self.check_root()?;
        let mut dir = self.dir.try_clone()?;
        for part in parts {
            let open = || fs::openat(&dir, *part, DIR_FLAGS, Mode::empty());
            let fd = match open() {
                Err(Errno::NOENT) if create => {
                    fs::mkdirat(&dir, *part, Mode::from_raw_mode(0o755))?;
                    open()?
                }
                Err(Errno::NOENT) => return Ok(None),
                result => result.context("无法打开目录，禁止符号链接")?,
            };
            dir = File::from(fd);
            if let Some(identity) = self.excluded {
                let m = dir.metadata()?;
                ensure!((m.dev(), m.ino()) != identity, "禁止访问底座状态目录");
            }
        }
        Ok(Some(dir))
    }

    fn snapshot(&self, path: &str) -> Result<Option<Snapshot>> {
        let (parts, name) = file_parts(path)?;
        match self.directory(&parts, false)? {
            Some(dir) => read_at(&dir, name),
            None => Ok(None),
        }
    }

    pub fn identity(&self) -> Result<String> {
        let meta = self.dir.metadata()?;
        let path = self.root.to_str().context("仅支持 UTF-8 工作区")?;
        Ok(format!("{}:{}:{}", meta.dev(), meta.ino(), path))
    }

    pub fn frontmatter(&self, path: &str) -> Result<Value> {
        let file = self.snapshot(path)?.context("技能文件不存在")?;
        let mut lines = file.text.lines();
        ensure!(lines.next() == Some("---"), "缺少技能元数据");
        let mut header = String::new();
        for (i, line) in lines.enumerate() {
            ensure!(i < 96 && header.len() + line.len() < 8192, "技能元数据过大");
            if line == "---" {
                return Ok(json!({"path":path,"text":header,"revision":file.revision()}));
            }
            header.push_str(line);
            header.push('\n');
        }
        bail!("技能元数据缺少结束分隔符")
    }
    pub fn read(
        &self,
        path: &str,
        start_line: usize,
        count: usize,
        optional: bool,
    ) -> Result<Value> {
        ensure!(
            start_line > 0 && (1..=500).contains(&count),
            "起始行从 1 开始，每次最多 500 行"
        );
        let Some(file) = self.snapshot(path)? else {
            ensure!(optional, "文件不存在");
            return Ok(json!({"path":path, "missing":true}));
        };
        let mut text = String::new();
        let mut lines = file
            .text
            .split_inclusive('\n')
            .skip(start_line - 1)
            .peekable();
        let mut next = start_line;
        let mut clipped_line = false;
        while next - start_line < count {
            let Some(line) = lines.peek() else {
                break;
            };
            if text.len() + line.len() > PAGE_LIMIT {
                if text.is_empty() {
                    text.push_str(clipped(line, PAGE_LIMIT));
                    clipped_line = true;
                    lines.next();
                    next += 1;
                }
                break;
            }
            text.push_str(line);
            lines.next();
            next += 1;
        }
        Ok(
            json!({"path":path,"revision":file.revision(),"start_line":start_line,
            "text":text,"next_line":lines.peek().map(|_|next),"clipped_line":clipped_line}),
        )
    }

    pub fn create(&self, path: String, text: String) -> Result<Change> {
        ensure!(
            self.snapshot(&path)?.is_none(),
            "目标已存在，请先读取并使用 edit_file"
        );
        Change::prepare(path, None, text)
    }

    pub fn edit(&self, path: String, revision: &str, old: &str, new: &str) -> Result<Change> {
        let before = self.snapshot(&path)?.context("文件不存在")?;
        ensure!(before.revision() == revision, "版本已变化，请重新读取文件");
        ensure!(
            !old.is_empty() && old != new,
            "old_text 不能为空或与 new_text 相同"
        );
        ensure!(
            before.text.find(old).is_some() && before.text.find(old) == before.text.rfind(old),
            "old_text 必须精确且唯一匹配，请补充上下文"
        );
        let after = before.text.replacen(old, new, 1);
        Change::prepare(path, Some(before), after)
    }

    pub fn restore(&self, checkpoint: crate::store::Checkpoint) -> Result<Change> {
        let text = checkpoint
            .previous
            .context("新建文件没有旧版本，请手动核对。不会自动删除文件")?;
        let current = self
            .snapshot(&checkpoint.path)?
            .context("目标文件已移除，无法恢复")?;
        ensure!(
            current.revision() == checkpoint.revision,
            "内容已变化，不能覆盖后续修改"
        );
        Change::prepare(checkpoint.path, Some(current), text)
    }

    pub fn apply(&self, change: Change) -> Result<Value> {
        let (parts, name) = file_parts(&change.path)?;
        let dir = self
            .directory(&parts, change.before.is_none())?
            .context("目标目录已变化")?;
        let tmp = format!(".cordi-{}.tmp", cordiact_protocol::id());
        let flags =
            OFlags::CREATE | OFlags::EXCL | OFlags::WRONLY | OFlags::CLOEXEC | OFlags::NOFOLLOW;
        let mut file = File::from(fs::openat(
            &dir,
            tmp.as_str(),
            flags,
            Mode::from_raw_mode(0o600),
        )?);
        let result = (|| -> Result<()> {
            file.write_all(change.after.as_bytes())?;
            if let Some(old) = &change.before {
                file.set_permissions(Permissions::from_mode(old.mode))?;
            }
            file.sync_all()?;
            // Re-read through the same directory descriptor after approval.
            ensure!(
                read_at(&dir, name)? == change.before,
                "审批期间目标已变化，未覆盖，请重新读取"
            );
            if change.before.is_some() {
                fs::renameat(&dir, tmp.as_str(), &dir, name)?;
            } else {
                // linkat fails if the destination appeared since the check.
                fs::linkat(&dir, tmp.as_str(), &dir, name, AtFlags::empty())?;
            }
            Ok(())
        })();
        if result.is_err() || change.before.is_none() {
            let _ = fs::unlinkat(&dir, tmp.as_str(), AtFlags::empty());
        }
        result?;
        dir.sync_all()
            .context("已写入，但目录同步失败，请检查实际内容")?;
        Ok(json!({"path":change.path,"bytes":change.after.len(),
            "revision":format!("{:x}",Sha256::digest(change.after.as_bytes()))}))
    }

    fn entries(&self, path: &str) -> Result<(Vec<(String, bool)>, bool)> {
        let dir = self
            .directory(&components(path)?, false)?
            .context("目录不存在")?;
        let mut entries = Vec::new();
        let mut truncated = false;
        for (n, entry) in Dir::read_from(&dir)?.enumerate() {
            if n >= 4096 {
                truncated = true;
                break;
            }
            let entry = entry?;
            let Ok(name) = entry.file_name().to_str() else {
                continue;
            };
            if matches!(name, "." | "..") || protected(name) || components(name).is_err() {
                continue;
            }
            let is_dir = match entry.file_type() {
                FileType::RegularFile => false,
                FileType::Directory => true,
                _ => continue,
            };
            entries.push((name.to_owned(), is_dir));
        }
        entries.sort_unstable();
        Ok((entries, truncated))
    }

    pub fn list(&self, path: &str, offset: usize) -> Result<Value> {
        let (entries, truncated) = self.entries(path)?;
        let mut page = Vec::new();
        let mut remaining = PAGE_LIMIT;
        for (name, is_dir) in entries.iter().skip(offset).take(200) {
            if name.len() + 1 > remaining {
                break;
            }
            remaining -= name.len() + 1;
            page.push(if *is_dir {
                format!("{name}/")
            } else {
                name.clone()
            });
        }
        let next = offset.saturating_add(page.len());
        Ok(json!({"path":path, "entries":page, "truncated":truncated,
            "next_offset": (next < entries.len()).then_some(next)}))
    }

    pub fn search(&self, base: &str, query: &str) -> Result<Value> {
        ensure!(
            !query.is_empty() && !query.contains('\n') && query.len() <= 1024,
            "搜索词须为 1 至 1024 字节的单行文本"
        );
        let mut stack = vec![base.to_owned()];
        let mut results = Vec::new();
        let mut skipped = 0;
        let mut truncated = false;
        let (mut files, mut dirs, mut read_bytes, mut output) = (0, 0, 0, 0);
        let start = Instant::now();
        'scan: while let Some(dir) = stack.pop() {
            dirs += 1;
            if dirs > 256 || start.elapsed() > Duration::from_secs(2) {
                truncated = true;
                break;
            }
            let (entries, partial) = match self.entries(&dir) {
                Ok(list) => list,
                Err(e) if dir == base => return Err(e),
                Err(_) => {
                    skipped += 1;
                    continue;
                }
            };
            truncated |= partial;
            for (name, is_dir) in entries {
                let path = if dir == "." {
                    name.clone()
                } else {
                    format!("{dir}/{name}")
                };
                if is_dir {
                    if matches!(
                        name.as_str(),
                        "node_modules" | "target" | ".gradle" | ".venv" | "build" | "dist"
                    ) {
                        skipped += 1;
                    } else if stack.len() < 512 {
                        stack.push(path);
                    } else {
                        truncated = true;
                    }
                    continue;
                }
                if files >= 1500
                    || read_bytes >= 12 * 1024 * 1024
                    || start.elapsed() > Duration::from_secs(2)
                {
                    truncated = true;
                    break 'scan;
                }
                files += 1;
                let Ok(Some(file)) = self.snapshot(&path) else {
                    skipped += 1;
                    continue;
                };
                read_bytes += file.text.len();
                for (index, line) in file.text.lines().enumerate() {
                    if let Some(pos) = line.find(query) {
                        let from = line.floor_char_boundary(pos.saturating_sub(100));
                        let excerpt = clipped(&line[from..], 480);
                        output += path.len() + excerpt.len() + 64;
                        if results.len() >= 80 || output > PAGE_LIMIT {
                            truncated = true;
                            break 'scan;
                        }
                        results.push(json!({"path":path,"line":index+1,"text":excerpt}));
                    }
                }
            }
        }
        Ok(json!({"matches":results,"files_checked":files,"skipped":skipped,"truncated":truncated}))
    }
}

impl Change {
    pub fn checkpoint(&self) -> crate::store::Checkpoint {
        crate::store::Checkpoint {
            path: self.path.clone(),
            previous: self.before.as_ref().map(|v| v.text.clone()),
            revision: crate::io::hash(self.after.as_bytes()),
            diff: self.diff.clone(),
        }
    }
    pub fn base(&self) -> String {
        self.before.as_ref().map_or_else(
            || "仅新建，不覆盖已有文件".into(),
            |s| format!("基础版本  {}", s.revision()),
        )
    }
    fn prepare(path: String, before: Option<Snapshot>, after: String) -> Result<Self> {
        // Skills remain readable, but a tool or staged command cannot install
        // or silently rewrite agent instructions for subsequent turns.
        ensure!(
            !components(&path)?
                .iter()
                .any(|p| p.eq_ignore_ascii_case(".agents")),
            ".agents 技能目录只读"
        );
        ensure!(
            after.len() <= FILE_LIMIT && !after.contains('\0'),
            "修改后文件过大或含二进制数据"
        );
        let (left, old) = match &before {
            Some(file) => (format!("a/{path}"), file.text.as_str()),
            None => ("/dev/null".to_owned(), ""),
        };
        let diff = TextDiff::configure()
            .timeout(Duration::from_millis(200))
            .diff_lines(old, after.as_str())
            .unified_diff()
            .context_radius(3)
            .header(&left, &format!("b/{path}"))
            .to_string();
        ensure!(diff.len() <= MAX_DIFF, "差异超过 128 KiB，请分步修改");
        Ok(Self {
            path,
            before,
            after,
            diff,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs::{hard_link, read_to_string, rename, write};
    use std::os::unix::fs::symlink;
    use tempfile::tempdir;

    #[test]
    fn anchored_paths_and_protected_files() {
        let root = tempdir().unwrap();
        let other = tempdir().unwrap();
        write(other.path().join("private"), "SECRET").unwrap();
        let ws = Workspace::open(root.path()).unwrap();
        symlink(other.path(), root.path().join("redirect")).unwrap();
        symlink(other.path().join("private"), root.path().join("link")).unwrap();
        hard_link(other.path().join("private"), root.path().join("hard")).unwrap();
        for path in [
            ".env",
            ".env.local",
            ".git/config",
            ".ssh/id_ed25519",
            "folder/../test",
            "/etc/passwd",
            "redirect/private",
            "link",
            "hard",
            "sub//file",
            "././../file",
        ] {
            assert!(ws.read(path, 1, 10, false).is_err(), "{path}");
            assert!(ws.read(path, 1, 10, true).is_err(), "{path}");
            assert!(ws.create(path.to_owned(), "fail".into()).is_err(), "{path}");
        }
        assert!(ws.search("redirect", "SECRET").is_err());
        assert_eq!(ws.search(".", "SECRET").unwrap()["matches"], json!([]));
    }

    #[test]
    fn preview_then_create_and_edit_preserve_modes() {
        let tmp = tempdir().unwrap();
        let ws = Workspace::open(tmp.path()).unwrap();
        let path = tmp.path().join("src/example");
        let change = ws.create("src/example".into(), "一\n二\n".into()).unwrap();
        assert!(!path.exists());
        assert!(change.diff.contains("+一"));
        ws.apply(change).unwrap();
        std::fs::set_permissions(&path, Permissions::from_mode(0o755)).unwrap();
        let r = ws.read("src/example", 1, 1, false).unwrap();
        assert_eq!(r["next_line"], 2);
        let rev = r["revision"].as_str().unwrap();
        let change = ws.edit("src/example".into(), rev, "二", "第二行").unwrap();
        assert!(change.diff.contains("-二\n+第二行"));
        ws.apply(change).unwrap();
        assert_eq!(read_to_string(&path).unwrap(), "一\n第二行\n");
        assert_eq!(path.metadata().unwrap().mode() & 0o777, 0o755);
        assert!(ws.edit("src/example".into(), rev, "一", "changed").is_err());
        assert!(
            ws.create("src/example".into(), "overwritten".into())
                .is_err()
        );
    }

    #[test]
    fn conflict_or_swapped_directory_does_not_overwrite() {
        let root = tempdir().unwrap();
        let ws = Workspace::open(root.path()).unwrap();
        let target = root.path().join("a");
        let change = ws.create("a".into(), "model".into()).unwrap();
        write(&target, "user").unwrap();
        assert!(ws.apply(change).is_err());
        let rev = ws.read("a", 1, 20, false).unwrap()["revision"]
            .as_str()
            .unwrap()
            .to_owned();
        let change = ws.edit("a".into(), &rev, "user", "model").unwrap();
        write(&target, "new user").unwrap();
        assert!(ws.apply(change).is_err());
        assert_eq!(read_to_string(target).unwrap(), "new user");
        let change = ws.create("dir/file".into(), "model".into()).unwrap();
        let other = tempdir().unwrap();
        symlink(other.path(), root.path().join("dir")).unwrap();
        assert!(ws.apply(change).is_err());
        assert!(!other.path().join("file").exists());
        rename(root.path().join("dir"), root.path().join("elsewhere")).unwrap();
        assert_eq!(ws.list(".", 0).unwrap()["entries"], json!(["a"]));
    }

    #[test]
    fn limits_are_utf8_safe_and_old_text_must_be_unique() {
        let root = tempdir().unwrap();
        let ws = Workspace::open(root.path()).unwrap();
        write(
            root.path().join("big"),
            format!("X{}\naaa", "汉".repeat(PAGE_LIMIT)),
        )
        .unwrap();
        let r = ws.read("big", 1, 99, false).unwrap();
        assert_eq!(r["clipped_line"], true);
        assert_eq!(r["next_line"], 2);
        assert!(
            ws.edit("big".into(), r["revision"].as_str().unwrap(), "aa", "x")
                .is_err()
        );
        assert!(ws.read("big", 0, 2, false).is_err());
        assert!(ws.read("big", usize::MAX, 1, false).is_ok());
        assert_eq!(ws.read("absent", 1, 1, true).unwrap()["missing"], true);
        assert!(ws.read("absent", 1, 1, false).is_err());
    }
}
