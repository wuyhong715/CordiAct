//! Single-threaded re-exec only. No untrusted code runs until both filters
//! have been installed. Every descendant inherits both filters across exec.
use anyhow::{Context, Result, bail, ensure};
use landlock::{
    ABI, Access, AccessFs as Fs, CompatLevel, Compatible, PathBeneath, PathFd, Ruleset,
    RulesetAttr, RulesetCreatedAttr, RulesetStatus,
};
use rustix::process::{
    Resource, Rlimit, Signal, getrlimit, set_parent_process_death_signal, setrlimit,
};
use seccompiler::{
    BpfProgram, SeccompAction, SeccompCmpArgLen, SeccompCmpOp, SeccompCondition, SeccompFilter,
    SeccompRule,
};
use std::{env, os::unix::process::CommandExt, path::Path, process::Command};

const ABI_VERSION: ABI = ABI::V3; // Includes REFER and TRUNCATE.
pub(super) const RUNTIME: &[&str] = &[
    "/bin",
    "/usr/bin",
    "/lib",
    "/lib64",
    "/usr/lib",
    "/usr/lib64",
    "/usr/include",
    "/usr/share/locale",
    "/usr/share/zoneinfo",
    "/usr/share/python3",
    "/usr/share/perl",
    "/usr/share/perl5",
    "/usr/share/nodejs",
    "/usr/share/vim",
    "/usr/share/icu",
    "/usr/share/terminfo",
];

pub(super) fn check_paths(path: &Path) -> Result<()> {
    ensure!(
        !RUNTIME
            .iter()
            .filter_map(|dir| Path::new(dir).canonicalize().ok())
            .any(|dir| path.starts_with(&dir) || dir.starts_with(path)),
        "项目或底座目录与系统运行库重合，不能创建命令沙盒"
    );
    Ok(())
}

fn constrain_files(writable: bool) -> Result<()> {
    let read = Fs::from_read(ABI_VERSION);
    let edit = read
        | Fs::WriteFile
        | Fs::Truncate
        | Fs::MakeReg
        | Fs::MakeDir
        | Fs::RemoveDir
        | Fs::RemoveFile
        | Fs::Refer;
    let mut rules = Ruleset::default()
        .set_compatibility(CompatLevel::HardRequirement)
        .handle_access(Fs::from_all(ABI_VERSION))?
        .create()?
        .add_rule(PathBeneath::new(
            PathFd::new(".")?,
            if writable { edit } else { read },
        ))?
        .add_rule(PathBeneath::new(PathFd::new("../scratch")?, edit))?;
    for dir in RUNTIME {
        if Path::new(dir).is_dir() {
            rules = rules.add_rule(PathBeneath::new(PathFd::new(dir)?, read))?;
        }
    }
    for file in [
        "/etc/ld.so.cache",
        "/etc/localtime",
        "/dev/zero",
        "/dev/random",
        "/dev/urandom",
    ] {
        if Path::new(file).exists() {
            rules = rules.add_rule(PathBeneath::new(PathFd::new(file)?, Fs::ReadFile))?;
        }
    }
    let status = rules
        .add_rule(PathBeneath::new(
            PathFd::new("/dev/null")?,
            Fs::ReadFile | Fs::WriteFile,
        ))?
        .restrict_self()?;
    ensure!(
        status.ruleset == RulesetStatus::FullyEnforced && status.no_new_privs,
        "必须完整启用 Landlock 和 no_new_privs"
    );
    Ok(())
}

fn condition(arg: u8, op: SeccompCmpOp, value: u64) -> Result<SeccompCondition> {
    Ok(SeccompCondition::new(
        arg,
        SeccompCmpArgLen::Qword,
        op,
        value,
    )?)
}

// An allowlist also rejects future syscalls and alternate syscall tables.
// Landlock checks opens, truncation, directory changes and execution. Avoid
// path-based metadata setters that Landlock v3 cannot mediate. No sockets,
// kernel async I/O, ptrace, other-process signals, setpgid or new sessions.
fn filter() -> Result<BpfProgram> {
    use SeccompCmpOp::{Eq, MaskedEq};
    use libc::*;
    let common = [
        SYS_read,
        SYS_write,
        SYS_readv,
        SYS_writev,
        SYS_pread64,
        SYS_pwrite64,
        SYS_preadv,
        SYS_pwritev,
        SYS_lseek,
        SYS_close,
        SYS_close_range,
        SYS_dup,
        SYS_dup3,
        SYS_openat,
        SYS_openat2,
        SYS_faccessat,
        SYS_faccessat2,
        SYS_fstat,
        SYS_newfstatat,
        SYS_statx,
        SYS_statfs,
        SYS_fstatfs,
        SYS_getdents64,
        SYS_fsync,
        SYS_fdatasync,
        SYS_ftruncate,
        SYS_truncate,
        SYS_fadvise64,
        SYS_copy_file_range,
        SYS_sendfile,
        SYS_flock,
        SYS_getcwd,
        SYS_chdir,
        SYS_fchdir,
        SYS_mkdirat,
        SYS_renameat,
        SYS_renameat2,
        SYS_unlinkat,
        SYS_umask,
        SYS_readlinkat,
        SYS_pipe2,
        SYS_mmap,
        SYS_mprotect,
        SYS_munmap,
        SYS_mremap,
        SYS_madvise,
        SYS_brk,
        SYS_msync,
        SYS_exit,
        SYS_exit_group,
        SYS_execve,
        SYS_wait4,
        SYS_waitid,
        SYS_getpid,
        SYS_getppid,
        SYS_gettid,
        SYS_getpgid,
        SYS_getsid,
        SYS_getuid,
        SYS_geteuid,
        SYS_getgid,
        SYS_getegid,
        SYS_getresuid,
        SYS_getresgid,
        SYS_getgroups,
        SYS_capget,
        SYS_uname,
        SYS_sysinfo,
        SYS_times,
        SYS_getrusage,
        SYS_getrandom,
        SYS_rt_sigaction,
        SYS_rt_sigprocmask,
        SYS_rt_sigpending,
        SYS_rt_sigreturn,
        SYS_rt_sigsuspend,
        SYS_rt_sigtimedwait,
        SYS_sigaltstack,
        SYS_clock_gettime,
        SYS_clock_getres,
        SYS_gettimeofday,
        SYS_clock_nanosleep,
        SYS_nanosleep,
        SYS_getitimer,
        SYS_setitimer,
        SYS_futex,
        SYS_futex_waitv,
        SYS_rseq,
        SYS_set_tid_address,
        SYS_set_robust_list,
        SYS_sched_getaffinity,
        SYS_sched_yield,
        SYS_sched_getparam,
        SYS_sched_getscheduler,
        SYS_ppoll,
        SYS_pselect6,
        SYS_epoll_create1,
        SYS_epoll_ctl,
        SYS_epoll_pwait,
        SYS_epoll_pwait2,
        SYS_eventfd2,
        SYS_timerfd_create,
        SYS_timerfd_settime,
        SYS_timerfd_gettime,
        #[cfg(target_arch = "x86_64")]
        SYS_arch_prctl,
    ];
    let mut rules: std::collections::BTreeMap<i64, Vec<SeccompRule>> =
        common.into_iter().map(|n| (n, vec![])).collect();
    #[cfg(target_arch = "x86_64")]
    for n in [
        SYS_open,
        SYS_creat,
        SYS_dup2,
        SYS_access,
        SYS_stat,
        SYS_lstat,
        SYS_getdents,
        SYS_mkdir,
        SYS_rename,
        SYS_unlink,
        SYS_rmdir,
        SYS_readlink,
        SYS_pipe,
        SYS_fork,
        SYS_vfork,
        SYS_getpgrp,
        SYS_getrlimit,
        SYS_time,
        SYS_alarm,
        SYS_pause,
        SYS_poll,
        SYS_select,
        SYS_epoll_wait,
    ] {
        rules.insert(n, vec![]);
    }
    // Keep fork, posix_spawn and pthreads. Reject unrelated namespaces,
    // reparenting and creation of a child with a nonstandard exit signal.
    let flags = (CLONE_VM
        | CLONE_FS
        | CLONE_FILES
        | CLONE_SIGHAND
        | CLONE_VFORK
        | CLONE_THREAD
        | CLONE_SYSVSEM
        | CLONE_SETTLS
        | CLONE_PARENT_SETTID
        | CLONE_CHILD_CLEARTID
        | CLONE_CHILD_SETTID) as u64;
    rules.insert(
        SYS_clone,
        vec![
            SeccompRule::new(vec![condition(0, MaskedEq(!flags), SIGCHLD as u64)?])?,
            SeccompRule::new(vec![condition(0, MaskedEq(!flags), 0)?])?,
        ],
    );
    rules.insert(
        SYS_prlimit64,
        vec![SeccompRule::new(vec![
            condition(0, Eq, 0)?,
            condition(2, Eq, 0)?,
        ])?],
    );
    // futimens(fd, ...) only. No timestamps on arbitrary file paths.
    rules.insert(
        SYS_utimensat,
        vec![SeccompRule::new(vec![condition(1, Eq, 0)?])?],
    );
    let mut fcntl = Vec::new();
    for op in [
        F_DUPFD,
        F_DUPFD_CLOEXEC,
        F_GETFD,
        F_SETFD,
        F_GETFL,
        F_SETFL,
        F_GETLK,
        F_SETLK,
        F_SETLKW,
    ] {
        fcntl.push(SeccompRule::new(vec![condition(1, Eq, op as u64)?])?);
    }
    rules.insert(SYS_fcntl, fcntl);
    // ENOSYS lets libc fall back from clone3 to the filtered clone ABI.
    let filter = SeccompFilter::new(
        rules,
        SeccompAction::Errno(ENOSYS as u32),
        SeccompAction::Allow,
        env::consts::ARCH.try_into()?,
    )?;
    Ok(filter.try_into()?)
}

fn limit(name: Resource, max: u64) -> Result<()> {
    let old = getrlimit(name);
    let cap = Some(old.current.unwrap_or(max).min(max));
    setrlimit(
        name,
        Rlimit {
            current: cap,
            maximum: cap,
        },
    )?;
    Ok(())
}

pub(super) fn exec() -> Result<()> {
    let mut args = env::args_os().skip(2);
    let mode = match args.next().as_deref().and_then(|s| s.to_str()) {
        Some("read-only") => Some(false),
        Some("workspace-write") => Some(true),
        Some("namespace") => None,
        _ => bail!("沙盒范围无效"),
    };
    let program = args.next().context("缺少命令")?;
    let mut command = Command::new(program);
    command.args(args);
    let bpf = filter()?;
    close_fds::set_fds_cloexec(3, &[]);
    set_parent_process_death_signal(Some(Signal::KILL))?;
    limit(Resource::Core, 0)?;
    limit(Resource::Cpu, crate::process::SECONDS)?;
    limit(Resource::Fsize, 64 * 1024 * 1024)?;
    limit(Resource::Nofile, 512)?;
    limit(Resource::Nproc, 512)?;
    if let Some(writable) = mode {
        constrain_files(writable).context("需要 Linux Landlock ABI 3 或更新版本")?;
    }
    seccompiler::apply_filter(&bpf).context("内核未启用 seccomp 过滤器")?;
    Err(command.exec()).context("命令在沙盒内未能启动")
}
