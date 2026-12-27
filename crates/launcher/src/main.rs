//! Linux entry point. Resolve everything relative to this executable, never the project.
use std::env;
use std::io;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, ExitCode};

fn install_dir(exe: &Path) -> io::Result<PathBuf> {
    let dir = exe.parent().ok_or(io::ErrorKind::NotFound)?;
    let packaged = dir.join("../lib/cordiact");
    if dir.ends_with("bin") && packaged.join("cli.mjs").is_file() {
        return packaged.canonicalize();
    }
    // Also support direct runs from Cargo's target/{debug,release} directory.
    let dist = dir.join("../../dist");
    if dir.parent().is_some_and(|p| p.ends_with("target")) && dist.join("cli.mjs").is_file() {
        return dist.canonicalize();
    }
    Err(io::Error::new(
        io::ErrorKind::NotFound,
        "cannot find the CordiAct client. Reinstall or run pnpm build",
    ))
}

fn launch() -> io::Result<()> {
    let exe = env::current_exe()?;
    let dir = install_dir(&exe)?;
    let (node, helper) = if dir.ends_with("dist") {
        (PathBuf::from("node"), exe.with_file_name("cordiactd"))
    } else {
        (dir.join("node"), dir.join("cordiactd"))
    };
    let err = Command::new(node)
        .arg(dir.join("cli.mjs"))
        .args(env::args_os().skip(1))
        .env("CORDIACT_SYSTEM", helper)
        .env_remove("NODE_OPTIONS")
        .env_remove("NODE_PATH")
        .exec();
    Err(err)
}

fn main() -> ExitCode {
    match launch() {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("cordiact: {e}");
            ExitCode::FAILURE
        }
    }
}
