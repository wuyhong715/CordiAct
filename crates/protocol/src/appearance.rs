//! A local client preference. No session RPC, account, or project data.
use crate::{Paths, id};
use std::{fs, io::Write, os::unix::fs::OpenOptionsExt, path::Path};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Appearance {
    Light,
    Dark,
}

impl Appearance {
    pub fn load(default: Self) -> Self {
        Paths::discover()
            .ok()
            .and_then(|p| Self::read(&p.state))
            .unwrap_or(default)
    }

    fn read(dir: &Path) -> Option<Self> {
        let path = dir.join("appearance");
        let info = path.symlink_metadata().ok()?;
        if !info.is_file() || info.len() > 16 {
            return None;
        }
        match fs::read_to_string(path).ok()?.trim() {
            "light" => Some(Self::Light),
            "dark" => Some(Self::Dark),
            _ => None,
        }
    }

    pub fn toggle(&mut self) -> anyhow::Result<()> {
        *self = match self {
            Self::Light => Self::Dark,
            Self::Dark => Self::Light,
        };
        self.save(&Paths::discover()?.state)?;
        Ok(())
    }

    fn save(self, dir: &Path) -> std::io::Result<()> {
        let tmp = dir.join(format!(".appearance-{}", id()));
        let mut file = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&tmp)?;
        let value = match self {
            Self::Light => b"light\n".as_slice(),
            Self::Dark => b"dark\n".as_slice(),
        };
        let result = file
            .write_all(value)
            .and_then(|_| fs::rename(&tmp, dir.join("appearance")));
        if result.is_err() {
            let _ = fs::remove_file(tmp);
        }
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn preferences_are_replaced_and_invalid_values_are_ignored() {
        let path = std::env::temp_dir().join(format!("cordiact-test-{}", id()));
        fs::create_dir(&path).unwrap();
        assert_eq!(Appearance::read(&path), None);
        for theme in [Appearance::Dark, Appearance::Light] {
            theme.save(&path).unwrap();
            assert_eq!(Appearance::read(&path), Some(theme));
        }
        fs::write(path.join("appearance"), "unknown").unwrap();
        assert_eq!(Appearance::read(&path), None);
        fs::remove_dir_all(path).unwrap();
    }
}
