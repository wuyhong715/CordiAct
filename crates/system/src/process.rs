// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/cli/src/debug_sandbox.rs,
// codex-rs/core/src/unified_exec and codex-rs/apply-patch (Apache-2.0).
use crate::{
    Host, Reply,
    config::Settings,
    permissions::{effective, uri},
};
use anyhow::{Context, Result, bail, ensure};
use codex_apply_patch::{Hunk, parse_patch};
use codex_execpolicy::Decision;
use codex_protocol::{
    config_types::WindowsSandboxLevel,
    models::{AdditionalPermissionProfile, PermissionProfile},
};
use codex_sandboxing::{
    SandboxCommand, SandboxExecutables, SandboxManager, SandboxNetwork, SandboxSelection,
    SandboxTransformRequest, SandboxType, SpawnOptions,
};
use codex_shell_command::{
    bash::parse_shell_lc_plain_commands, is_dangerous_command::dangerous_command_match,
};
use codex_utils_absolute_path::AbsolutePathBuf;
use codex_utils_image::{PromptImageMode, load_for_prompt_bytes};
use codex_utils_pty::{ChildFds, ProcessHandle, SpawnedProcess};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    env,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex as Registry,
        atomic::{AtomicU32, Ordering},
    },
};
use tokio::sync::{Mutex, mpsc, oneshot};
use tokio::time::{Duration, Instant, sleep_until};

const MAX_OUTPUT: usize = 1024 * 1024;
const MAX_PROCESSES: usize = 64;

fn child_env(tty: bool) -> HashMap<String, String> {
    let mut vars = HashMap::new();
    for name in [
        "PATH",
        "HOME",
        "SHELL",
        "LANG",
        "LC_ALL",
        "LC_CTYPE",
        "USER",
        "LOGNAME",
        "TMPDIR",
        "TZ",
        "COLORTERM",
        "CARGO_HOME",
        "RUSTUP_HOME",
        "JAVA_HOME",
        "ANDROID_HOME",
        "ANDROID_SDK_ROOT",
        "GOPATH",
        "NVM_DIR",
        "XDG_CACHE_HOME",
        "XDG_DATA_HOME",
    ] {
        if let Ok(v) = env::var(name) {
            vars.insert(name.into(), v);
        }
    }
    vars.insert(
        "TERM".into(),
        if tty { "xterm-256color" } else { "dumb" }.into(),
    );
    vars.insert("PAGER".into(), "cat".into());
    vars.insert("GIT_PAGER".into(), "cat".into());
    vars.insert("CODEX_CI".into(), "1".into());
    vars
}

async fn spawn(
    host: &Host,
    profile: PermissionProfile,
    cwd: &Path,
    argv: Vec<String>,
    tty: bool,
) -> Result<SpawnedProcess> {
    launch(host, profile, cwd, argv, tty, tty, HashMap::new()).await
}

pub(super) async fn launch(
    host: &Host,
    profile: PermissionProfile,
    cwd: &Path,
    argv: Vec<String>,
    tty: bool,
    stdin_open: bool,
    overrides: HashMap<String, Option<String>>,
) -> Result<SpawnedProcess> {
    let mut env = child_env(tty);
    for (name, value) in overrides {
        ensure!(
            !name.is_empty() && !name.contains(['=', '\0']),
            "invalid environment variable name"
        );
        if let Some(value) = value {
            env.insert(name, value);
        } else {
            env.remove(&name);
        }
    }
    let mut parts = argv.into_iter();
    let program = parts.next().context("missing command")?;
    let root = uri(&host.root)?;
    let cwd = uri(&cwd.canonicalize().context("invalid working directory")?)?;
    let sandbox = if matches!(profile, PermissionProfile::Disabled) {
        SandboxType::None
    } else {
        SandboxType::LinuxSeccomp
    };
    let wrapped = SandboxManager::new().transform(SandboxTransformRequest {
        command: SandboxCommand {
            program: program.into(),
            args: parts.collect(),
            cwd,
            env,
            managed_network: None,
            additional_permissions: None,
        },
        permissions: &profile,
        workspace_roots: Some(std::slice::from_ref(&root)),
        selection: SandboxSelection::Explicit(sandbox),
        network: SandboxNetwork::new(false, None, None),
        sandbox_policy_cwd: &root,
        executables: SandboxExecutables::Launcher(host.paths.codex_linux_sandbox_exe.as_deref()),
        use_legacy_landlock: false,
        windows_sandbox_level: WindowsSandboxLevel::Disabled,
    })?;
    wrapped
        .spawn(SpawnOptions {
            tty,
            stdin_open,
            inherited_fds: ChildFds::Inherited(&[]),
        })
        .await
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Exec {
    argv: Vec<String>,
    #[serde(default)]
    tty: bool,
    #[serde(default)]
    workdir: Option<PathBuf>,
    #[serde(default)]
    escalated: bool,
    #[serde(default)]
    approved: bool,
    #[serde(default)]
    review_only: bool,
    #[serde(default)]
    grants: Vec<AdditionalPermissionProfile>,
    #[serde(default)]
    yield_time_ms: u64,
    #[serde(default)]
    notify: bool,
}

pub(super) fn evaluate(command: &[String], config: &Settings) -> Result<Value> {
    ensure!(!command.is_empty(), "empty argv");
    let commands = parse_shell_lc_plain_commands(command);
    let dangerous = dangerous_command_match(command).is_some()
        || commands
            .as_ref()
            .is_some_and(|list| list.iter().any(|c| dangerous_command_match(c).is_some()));
    let mut checks = commands.clone().unwrap_or_default();
    checks.push(command.to_vec());
    let policy = config.policy.check_multiple(&checks, &|_| Decision::Allow);
    Ok(json!({"dangerous":dangerous, "decision":policy.decision,
        "matched":policy.is_match(), "commands":commands}))
}

pub fn inspect(params: Value, config: &Settings) -> Result<Value> {
    let request: Exec = serde_json::from_value(params)?;
    evaluate(&request.argv, config)
}

#[derive(Default)]
pub struct Processes {
    next: AtomicU32,
    sessions: Registry<Sessions>,
}

type Sessions = HashMap<u32, Option<Arc<Terminal>>>;

// Polling stdout must never hide a process from a second request (notably
// list/terminate while exec_command or write_stdin is still waiting).
struct Terminal {
    session: ProcessHandle,
    tty: bool,
    output: Mutex<Output>,
}

struct Output {
    stdout_rx: mpsc::Receiver<Vec<u8>>,
    stderr_rx: mpsc::Receiver<Vec<u8>>,
    exit_rx: oneshot::Receiver<i32>,
    stdout_open: bool,
    stderr_open: bool,
    code: Option<i32>,
}

impl Terminal {
    fn new(child: SpawnedProcess, tty: bool) -> Self {
        Self {
            session: child.session,
            tty,
            output: Mutex::new(Output {
                stdout_rx: child.stdout_rx,
                stderr_rx: child.stderr_rx,
                exit_rx: child.exit_rx,
                stdout_open: true,
                stderr_open: true,
                code: None,
            }),
        }
    }
}

impl Output {
    async fn poll(&mut self, ms: u64) -> Result<Value> {
        self.poll_with_limit(ms, MAX_OUTPUT).await
    }

    async fn poll_with_limit(&mut self, ms: u64, limit: usize) -> Result<Value> {
        let started = Instant::now();
        let mut deadline = started + Duration::from_millis(ms.clamp(1, 3_600_000));
        let mut output = Vec::<u8>::new();
        let mut count = 0usize;
        while self.code.is_none() || self.stdout_open || self.stderr_open {
            let part = tokio::select! {
                _ = sleep_until(deadline) => break,
                value = self.stdout_rx.recv(), if self.stdout_open => {
                    if value.is_none() {self.stdout_open = false;}
                    value
                }
                value = self.stderr_rx.recv(), if self.stderr_open => {
                    if value.is_none() {self.stderr_open = false;}
                    value
                }
                code = &mut self.exit_rx, if self.code.is_none() => {
                    self.code = Some(code.context("lost process status")?);
                    // Drain bytes already written, without waiting forever on inherited pipes.
                    deadline = Instant::now() + Duration::from_millis(250);
                    None
                }
            };
            if let Some(bytes) = part {
                count = count.saturating_add(bytes.len());
                let keep = bytes.len().min(limit.saturating_sub(output.len()));
                output.extend_from_slice(&bytes[..keep]);
            }
        }
        let mut text = String::from_utf8_lossy(&output).into_owned();
        if count > limit {
            text.push_str(&format!("\n[{} bytes truncated]", count - limit));
        }
        Ok(json!({"output":text,"bytes":count,"exit_code":self.code,
            "wall_time":started.elapsed().as_secs_f64()}))
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Write {
    session_id: u32,
    chars: String,
    yield_time_ms: u64,
}

// Dropping a cancelled RPC also drops the execution handle. A successful
// yield is the only path that leaves the entry available to later requests.
struct PollGuard<'a> {
    table: &'a Processes,
    id: u32,
    keep: bool,
}
impl Drop for PollGuard<'_> {
    fn drop(&mut self) {
        if !self.keep {
            self.table.sessions().remove(&self.id);
        }
    }
}
impl PollGuard<'_> {
    async fn poll(mut self, output: &mut Output, ms: u64) -> Result<Value> {
        let mut result = output.poll(ms).await?;
        if output.code.is_none() {
            self.keep = true;
            result["session_id"] = json!(self.id);
        }
        Ok(result)
    }
}

impl Processes {
    fn sessions(&self) -> std::sync::MutexGuard<'_, Sessions> {
        self.sessions.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn list(&self) -> Value {
        let sessions = self.sessions();
        let ids: Vec<_> = sessions
            .iter()
            .filter_map(|(id, entry)| {
                Some(json!({"id":id, "active":!entry.as_ref()?.session.has_exited()}))
            })
            .collect();
        Value::Array(ids)
    }

    pub async fn start(
        &self,
        host: &Host,
        config: &Settings,
        params: Value,
        reply: &Reply,
    ) -> Result<Value> {
        let req: Exec = serde_json::from_value(params)?;
        let check = evaluate(&req.argv, config)?;
        ensure!(
            check["decision"] != "forbidden",
            "command forbidden by rules"
        );
        if matches!(check["decision"].as_str(), Some("prompt" | "prompt-user")) {
            ensure!(
                req.approved && config.can_prompt,
                "command requires approval"
            );
        }
        let profile = if req.review_only {
            ensure!(
                !req.approved && !req.escalated && req.grants.is_empty(),
                "reviewer cannot request permissions"
            );
            crate::permissions::reviewer(host, config)?
        } else {
            effective(host, config, req.escalated, &req.grants)?
        };
        let cwd = req
            .workdir
            .as_ref()
            .map(|d| host.root.join(d))
            .unwrap_or_else(|| host.root.clone());
        let id = self.next.fetch_add(1, Ordering::Relaxed) + 1;
        {
            let mut sessions = self.sessions();
            // Preserve a completed session's unread output until capacity is
            // needed. Never evict an active terminal or an outstanding poll.
            if sessions.len() >= MAX_PROCESSES {
                let oldest = sessions
                    .iter()
                    .filter(|(_, slot)| {
                        slot.as_ref().is_some_and(|item| {
                            item.session.has_exited() && item.output.try_lock().is_ok()
                        })
                    })
                    .map(|(key, _)| *key)
                    .min()
                    .context("too many active terminal sessions")?;
                sessions.remove(&oldest);
            }
            // Reserve capacity before spawning. Failed or cancelled starts
            // release their reservation with the same guard as active polls.
            sessions.insert(id, None);
        }
        let guard = PollGuard {
            table: self,
            id,
            keep: false,
        };
        let child = spawn(host, profile, &cwd, req.argv, req.tty).await?;
        let term = Arc::new(Terminal::new(child, req.tty));
        let mut output = term.output.lock().await;
        *self.sessions().get_mut(&id).context("session closed")? = Some(Arc::clone(&term));
        if req.notify {
            reply.event(json!({"session_id":id})).await?;
        }
        guard.poll(&mut output, req.yield_time_ms).await
    }

    pub async fn write(&self, params: Value) -> Result<Value> {
        let req: Write = serde_json::from_value(params)?;
        let term = self
            .sessions()
            .get(&req.session_id)
            .and_then(Option::as_ref)
            .cloned()
            .context("unknown session")?;
        let mut output = term.output.try_lock().context("busy session")?;
        ensure!(output.code.is_none(), "unknown session");
        ensure!(
            term.tty || req.chars.is_empty(),
            "stdin is closed for this session. Run exec_command with tty=true"
        );
        if !req.chars.is_empty() {
            term.session
                .writer_sender()
                .send(req.chars.into_bytes())
                .await
                .context("stdin closed")?;
        }
        let guard = PollGuard {
            table: self,
            id: req.session_id,
            keep: false,
        };
        guard.poll(&mut output, req.yield_time_ms).await
    }

    pub async fn close(&self, params: Value) -> Result<Value> {
        let closing: Vec<_> = {
            let mut sessions = self.sessions();
            if let Some(id) = params.get("session_id") {
                let id = u32::try_from(id.as_u64().context("invalid session id")?)?;
                sessions.remove(&id).flatten().into_iter().collect()
            } else {
                ensure!(params == json!({}), "expected session id or empty object");
                sessions
                    .drain()
                    .filter_map(|(_, session)| session)
                    .collect()
            }
        };
        // Keep PTY masters open while signalling the process groups. Dropping
        // the master first can deliver EOF to a blocked shell and let it run
        // the rest of its script with the old permissions.
        for term in &closing {
            term.session.request_terminate();
        }
        let results = futures::future::join_all(closing.iter().map(|term| async {
            let mut output = tokio::time::timeout(Duration::from_secs(4), term.output.lock())
                .await
                .context("timed out waiting for active terminal poll")?;
            if output.code.is_none() {
                output.poll(3000).await?;
            }
            ensure!(output.code.is_some(), "timed out terminating a session");
            Ok::<(), anyhow::Error>(())
        }))
        .await;
        for result in results {
            result?;
        }
        Ok(json!(!closing.is_empty()))
    }
}

fn patch_text(params: &Value) -> Result<&str> {
    params["patch"].as_str().context("missing patch")
}

fn patch_grants(params: &Value) -> Result<Vec<AdditionalPermissionProfile>> {
    Ok(params
        .get("grants")
        .map(|v| serde_json::from_value(v.clone()))
        .transpose()?
        .unwrap_or_default())
}

pub fn changes(host: &Host, config: &Settings, params: Value) -> Result<Value> {
    let profile = effective(host, config, false, &patch_grants(&params)?)?;
    let fs = profile.file_system_sandbox_policy();
    let patch = parse_patch(patch_text(&params)?)?;
    ensure!(!patch.hunks.is_empty(), "empty patch");
    let mut changes = Vec::new();
    for hunk in patch.hunks {
        let (path, kind, target) = match hunk {
            Hunk::AddFile { path, .. } => (path, "add", None),
            Hunk::DeleteFile { path } => (path, "delete", None),
            Hunk::UpdateFile {
                path, move_path, ..
            } => (path, "update", move_path),
        };
        let writable = fs.can_write_local_path_with_cwd(&host.root.join(&path), &host.root)
            && target
                .as_ref()
                .is_none_or(|to| fs.can_write_local_path_with_cwd(&host.root.join(to), &host.root));
        changes.push(json!({"path":AbsolutePathBuf::from_absolute_path(host.root.join(path))?, "kind":kind, "writable":writable,
            "move_path":target.map(|path|AbsolutePathBuf::from_absolute_path(host.root.join(path))).transpose()?}));
    }
    Ok(json!(changes))
}

pub async fn apply(host: &Host, config: &Settings, params: Value) -> Result<Value> {
    let text = patch_text(&params)?;
    parse_patch(text)?;
    let exe = host
        .paths
        .codex_self_exe
        .as_ref()
        .context("cannot locate system binary")?;
    let escalated = params["escalated"].as_bool().unwrap_or(false);
    let profile = effective(host, config, escalated, &patch_grants(&params)?)?;
    if !escalated {
        let result = changes(host, config, params.clone())?;
        ensure!(
            result
                .as_array()
                .is_some_and(|list| list.iter().all(|entry| entry["writable"] == true)),
            "patch outside writable roots"
        );
    }
    let mut argv = vec![exe.to_string_lossy().to_string(), crate::patch::ARG.into()];
    if params["report"] == true {
        argv.push("--report".into());
    }
    let child = launch(host, profile, &host.root, argv, false, true, HashMap::new()).await?;
    child
        .session
        .writer_sender()
        .try_send(text.as_bytes().to_vec())
        .map_err(|_| anyhow::anyhow!("patch input unavailable"))?;
    child.session.close_stdin();
    let term = Terminal::new(child, false);
    let mut task = term.output.lock().await;
    let result = task
        .poll_with_limit(120_000, crate::patch::REPORT_LIMIT)
        .await?;
    ensure!(task.code.is_some(), "patch timed out");
    // The helper's raw stream can contain private file contents. Only forward
    // a validated report. Do not echo malformed frames into a model receipt.
    ensure!(task.code == Some(0), "sandboxed patch helper failed");
    let mut report: Value = serde_json::from_str(result["output"].as_str().unwrap_or_default())
        .map_err(|_| {
            anyhow::anyhow!("patch report unavailable, check workspace before retrying")
        })?;
    let ok = report["ok"].as_bool().context("missing patch status")?;
    let length = report["output"]
        .as_str()
        .context("missing patch output")?
        .len();
    Ok(json!({"output":report["output"].take(), "bytes":length,
        "exit_code": if ok {0} else {1}, "wall_time":result["wall_time"],
        "delta":report["delta"].take()}))
}

// File equality primitive for the approved-plan handoff. The bytes are compared
// by a helper in the existing permission profile. Only the boolean leaves it.
pub const MATCH_TEXT: &str = "--cordiact-match-text";
pub fn match_text_child() -> Result<()> {
    use std::io::Read;
    use std::os::unix::fs::OpenOptionsExt;

    let input: Value = serde_json::from_reader(std::io::stdin().lock().take(8 * 1024 * 1024))?;
    let path = input["path"].as_str().context("missing path")?;
    let text = input["text"].as_str().context("missing text")?.as_bytes();
    let meta = std::fs::symlink_metadata(path)?;
    if meta.is_file() && meta.len() == text.len() as u64 {
        let file = std::fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(path)?;
        if file.metadata()?.is_file() {
            let mut data = Vec::new();
            file.take(text.len() as u64 + 1).read_to_end(&mut data)?;
            if data == text {
                println!("match");
            }
        }
    }
    Ok(())
}

pub async fn match_text(host: &Host, config: &Settings, params: Value) -> Result<Value> {
    let path = Path::new(params["path"].as_str().context("missing path")?);
    let profile = effective(host, config, false, &patch_grants(&params)?)?;
    ensure!(
        path.is_absolute()
            && profile
                .file_system_sandbox_policy()
                .can_read_local_path_with_cwd(path, &host.root),
        "cannot read attachment"
    );
    let exe = host
        .paths
        .codex_self_exe
        .as_ref()
        .context("cannot locate system binary")?;
    let argv = vec![exe.to_string_lossy().to_string(), MATCH_TEXT.into()];
    let child = launch(host, profile, &host.root, argv, false, true, HashMap::new()).await?;
    child
        .session
        .writer_sender()
        .try_send(serde_json::to_vec(
            &json!({"path":path,"text":params["text"]}),
        )?)
        .map_err(|_| anyhow::anyhow!("helper input unavailable"))?;
    child.session.close_stdin();
    let term = Terminal::new(child, false);
    let mut task = term.output.lock().await;
    let report = task.poll_with_limit(5000, 1024).await?;
    Ok(Value::Bool(
        task.code == Some(0)
            && report["output"]
                .as_str()
                .is_some_and(|s| s.trim() == "match"),
    ))
}

// Adapted from user-input/src/local_media.rs. Read the validated descriptor
// once and cap the bytes again after opening, including files that grow.
pub async fn attachment(
    host: &Host,
    config: &Settings,
    params: Value,
    audio: bool,
) -> Result<Value> {
    use codex_protocol::models::MAX_PROMPT_AUDIO_INPUT_BYTES;
    use std::io::Read;
    use std::os::fd::AsRawFd;
    use std::os::unix::fs::OpenOptionsExt;
    let selected = Path::new(params["path"].as_str().context("missing attachment path")?);
    let mime = if audio {
        Some(
            match selected
                .extension()
                .unwrap_or_default()
                .to_string_lossy()
                .to_ascii_lowercase()
                .as_str()
            {
                "wav" => "audio/wav",
                "mp3" => "audio/mpeg",
                "m4a" => "audio/mp4",
                "webm" => "audio/webm",
                "ogg" => "audio/ogg",
                _ => bail!("unsupported audio format"),
            },
        )
    } else {
        None
    };
    let path = host.root.join(selected).canonicalize()?;
    let original = params["detail"] == "original";
    let user = params["user_input"] == true;
    let profile = if params["review_only"] == true {
        crate::permissions::reviewer(host, config)?
    } else {
        effective(host, config, false, &patch_grants(&params)?)?
    };
    let fs = profile.file_system_sandbox_policy();
    if !fs.can_read_local_path_with_cwd(&path, &host.root) {
        bail!("attachment path is outside permitted read roots");
    }
    let limit = if audio {
        MAX_PROMPT_AUDIO_INPUT_BYTES
    } else if user {
        codex_utils_image::MAX_PROMPT_IMAGE_INPUT_BYTES
    } else {
        20 * 1024 * 1024
    };
    tokio::task::spawn_blocking(move || {
        let input = std::fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(&path)?;
        let target = std::fs::read_link(format!("/proc/self/fd/{}", input.as_raw_fd()))?;
        let metadata = input.metadata()?;
        ensure!(
            target == path && metadata.is_file(),
            "not a regular attachment"
        );
        ensure!(
            metadata.len() <= limit as u64,
            "input exceeds {limit} bytes"
        );
        let mut bytes = Vec::new();
        input.take(limit as u64 + 1).read_to_end(&mut bytes)?;
        ensure!(bytes.len() <= limit, "input exceeds {limit} bytes");
        if let Some(mime) = mime {
            return Ok(json!({"url":codex_utils_image::data_url_from_bytes(mime,&bytes)}));
        }
        let mode = if original {
            PromptImageMode::ORIGINAL_DETAIL
        } else {
            PromptImageMode::HIGH_DETAIL
        };
        let img = match load_for_prompt_bytes(&path, bytes, mode) {
            Ok(img) => img,
            Err(_) if user => return Ok(json!({"omitted":true})),
            Err(error) => return Err(error.into()),
        };
        let size = [img.width, img.height];
        Ok(json!({"url":img.into_data_url(),"size":size}))
    })
    .await?
}
