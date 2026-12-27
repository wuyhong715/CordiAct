//! User-initiated transcript writes, adapted from OpenAI Codex rust-v0.180.0
//! tui/src/app/transcript_export.rs (Apache-2.0). Not a model tool.
use anyhow::{Context, Result, ensure};
use serde_json::{Value, json};
use std::{
    fs::{File, OpenOptions},
    io::{ErrorKind, Write},
    os::unix::{
        fs::{MetadataExt, OpenOptionsExt},
        io::AsRawFd,
    },
    path::{Component, Path, PathBuf},
};
use tempfile::NamedTempFile;

// Traverse an already resolved Linux directory without following a symlink
// substituted for a component. All later IO is relative to the held inode.
fn directory(path: &Path) -> Result<File> {
    let mut dir = File::open("/")?;
    for part in path.components() {
        let Component::Normal(name) = part else {
            ensure!(part == Component::RootDir, "invalid export directory");
            continue;
        };
        dir = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
            .open(anchor(&dir).join(name))?;
    }
    Ok(dir)
}

fn anchor(dir: &File) -> PathBuf {
    PathBuf::from(format!("/proc/self/fd/{}", dir.as_raw_fd()))
}

fn identity(dir: &File, path: &Path) -> Result<Value> {
    let root = dir.metadata()?;
    let file = path.symlink_metadata()?;
    ensure!(file.is_file(), "export destination is not a regular file");
    // Decimal strings avoid truncating inode numbers in the TS client.
    Ok(json!({
        "directory": [root.dev().to_string(),root.ino().to_string()],
        "file": [file.dev().to_string(),file.ino().to_string()],
        "size":file.len().to_string(),
        "changed": [file.ctime().to_string(), file.ctime_nsec().to_string()],
    }))
}

pub fn save(params: Value) -> Result<Value> {
    let path = Path::new(params["path"].as_str().context("missing export path")?);
    let markdown = params["markdown"]
        .as_str()
        .context("missing conversation")?;
    ensure!(
        path.is_absolute() && !markdown.is_empty(),
        "invalid export request"
    );
    let name = path.file_name().context("missing file name")?;
    let parent = path.parent().context("missing directory")?.canonicalize()?;
    let dir = directory(&parent)?;
    let anchored = anchor(&dir);
    let target = anchored.join(name);
    let resolved = parent.join(name);
    let mut file = NamedTempFile::new_in(anchored)?;
    file.write_all(markdown.as_bytes())?;
    file.as_file().sync_all()?;
    if let Some(expected) = params.get("replace") {
        ensure!(
            expected == &identity(&dir, &target)?,
            "export destination changed"
        );
        file.persist(&target).map_err(|e| e.error)?;
    } else if let Err(err) = file.persist_noclobber(&target) {
        if err.error.kind() != ErrorKind::AlreadyExists {
            return Err(err.error.into());
        }
        let conflict = identity(&dir, &target)?;
        return Ok(json!({"path":resolved, "conflict":conflict}));
    }
    dir.sync_all()?;
    Ok(json!({"path":resolved}))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{fs, os::unix::fs::symlink};

    #[test]
    fn conflicts_bind_target_and_directory() -> Result<()> {
        let root = tempfile::tempdir()?;
        let path = root.path().join("chat.md");
        let mut request = json!({"path":path, "markdown":"first"});
        save(request.clone())?;
        assert_eq!(path.metadata()?.mode() & 0o077, 0);
        request["markdown"] = json!("next");
        let first = save(request.clone())?;
        assert_eq!(fs::read_to_string(&path)?, "first");
        request["replace"] = first["conflict"].clone();
        fs::rename(&path, root.path().join("prior"))?;
        fs::write(&path, "unrelated")?;
        assert!(save(request.clone()).is_err());
        assert_eq!(fs::read_to_string(&path)?, "unrelated");
        request.as_object_mut().unwrap().remove("replace");
        request["replace"] = save(request.clone())?["conflict"].clone();
        save(request.clone())?;
        assert_eq!(fs::read_to_string(&path)?, "next");
        fs::remove_file(&path)?;
        symlink(root.path().join("prior"), &path)?;
        assert!(save(request).is_err());
        assert_eq!(fs::read_to_string(&path)?, "first");
        Ok(())
    }
}
