//! One foreground plugin composition at a time. Bounded team and memory
//! workers are isolated and never wait for the foreground pool lock.
use crate::{
    io,
    model::{Conversation, STEPS},
    operation::Operation,
    plugins::{self, Extensions, Packages},
    session::Run,
    store::{memory, team::TeamOp},
};
use anyhow::{Context, Result, bail, ensure};
use cordiact_protocol::{Catalog, Settings, id, visible};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    env, fs,
    os::fd::OwnedFd,
    os::unix::net::UnixStream as Pipe,
    path::PathBuf,
    process::Stdio,
    sync::{RwLock, atomic::Ordering},
    time::Duration,
};
use tokio::{
    io::BufReader,
    net::UnixStream,
    process::{Child, Command},
    sync::Mutex,
    time::timeout,
};

// Concurrent cold starts on a two-core ARM guest can take over 15 seconds.
// This covers initialization only. Running turns can cancel the handshake.
pub(crate) const START_TIMEOUT: Duration = Duration::from_secs(30);

pub struct Runtime {
    node: PathBuf,
    agent: PathBuf,
    pub default: Catalog,
    pub pool: Mutex<Option<Worker>>,
    active: RwLock<Option<(String, u32)>>,
}
impl Runtime {
    pub fn find() -> Result<Self> {
        let exe = env::current_exe()?;
        let bin = exe.parent().context("无法定位程序目录")?;
        let shipped = bin.join("../lib/cordiact");
        let dist = if shipped.join("agent.mjs").is_file() {
            shipped
        } else if cfg!(debug_assertions) || env::var_os("CORDIACT_DEV_DIST").is_some() {
            env::var_os("CORDIACT_DEV_DIST")
                .map(PathBuf::from)
                .unwrap_or_else(|| PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../dist"))
        } else {
            bail!("缺少 lib/cordiact/agent.mjs，请重新安装完整发行包")
        };
        let agent = dist
            .join("agent.mjs")
            .canonicalize()
            .context("开发环境请先运行 pnpm build")?;
        let node = if dist.join("node").is_file() {
            dist.join("node")
        } else if let Some(path) = env::var_os("CORDIACT_NODE") {
            PathBuf::from(path)
        } else if cfg!(debug_assertions) || env::var_os("CORDIACT_DEV_DIST").is_some() {
            env::split_paths(&env::var_os("PATH").unwrap_or_default())
                .filter(|p| p.is_absolute())
                .map(|p| p.join("node"))
                .find(|p| p.is_file())
                .context("找不到 Node.js 26")?
        } else {
            bail!("发行包缺少 Node.js")
        };
        ensure!(node.is_absolute(), "请用绝对路径指定 Node");
        let default = serde_json::from_slice(&fs::read(dist.join("catalog.json"))?)?;
        plugins::validate(&default)?;
        Ok(Self {
            node: node.canonicalize()?,
            agent,
            default,
            pool: Mutex::new(None),
            active: RwLock::new(None),
        })
    }
    pub fn pid(&self, generation: &str) -> Option<u32> {
        self.active
            .read()
            .unwrap()
            .as_ref()
            .filter(|(g, _)| g == generation)
            .map(|(_, id)| *id)
    }
    pub async fn release(&self, slot: &mut Option<Worker>) {
        *self.active.write().unwrap() = None;
        if let Some(mut previous) = slot.take() {
            previous.dispose().await;
        }
    }
    pub async fn ensure<'a>(
        &self,
        slot: &'a mut Option<Worker>,
        packages: &Packages,
        settings: &Settings,
        generation: &str,
    ) -> Result<&'a mut Worker> {
        let reuse = if let Some(current) = slot.as_mut() {
            current.generation == generation && current.child.try_wait()?.is_none()
        } else {
            false
        };
        if !reuse {
            self.release(slot).await;
            let ext = packages.prepare(&settings.composition.extensions)?;
            let worker = timeout(START_TIMEOUT, self.start(ext, settings, generation, false))
                .await
                .context("插件启动超时")??;
            *self.active.write().unwrap() =
                worker.child.id().map(|pid| (generation.to_string(), pid));
            *slot = Some(worker);
        }
        slot.as_mut().context("Agent 未就绪")
    }
    pub async fn isolated(
        &self,
        packages: &Packages,
        settings: &Settings,
        generation: &str,
    ) -> Result<Worker> {
        let ext = packages.prepare(&settings.composition.extensions)?;
        timeout(START_TIMEOUT, self.start(ext, settings, generation, true))
            .await
            .context("独立 Agent 启动超时")?
    }
    async fn start(
        &self,
        ext: Extensions,
        settings: &Settings,
        generation: &str,
        teammate: bool,
    ) -> Result<Worker> {
        let (parent, child) = Pipe::pair()?;
        parent.set_nonblocking(true)?;
        let stream = UnixStream::from_std(parent)?;
        let mut command = Command::new(&self.node);
        command
            .env_clear()
            .env("LANG", "C.UTF-8")
            .current_dir(self.agent.parent().context("缺少 Agent 目录")?)
            .kill_on_drop(true)
            .process_group(0)
            .arg("--permission")
            .arg(if teammate {
                "--max-old-space-size=96"
            } else {
                "--max-old-space-size=160"
            });
        for module in &ext.paths {
            let p = module.to_str().context("插件路径不是 UTF-8")?;
            ensure!(!p.contains(['*', ',']), "插件路径含权限通配符");
            command.arg(format!("--allow-fs-read={p}"));
        }
        let child = command
            .arg(&self.agent)
            .stdin(Stdio::from(OwnedFd::from(child)))
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .context("无法启动 Node 26")?;
        let mut worker = Worker {
            child,
            ext,
            generation: generation.into(),
            io: BufReader::new(stream),
            catalog: Catalog::default(),
        };
        let init = json!({"version":1,"noLoop":settings.composition.no_loop,
            "disabled":settings.composition.disabled,"extensions":worker.ext.values});
        let key = worker.send("agent.initialize", init).await?;
        let frame = io::read_frame(&mut worker.io)
            .await
            .context("Agent 握手失败，请核对 Node.js 26 和插件入口")?;
        let result = response(frame, &key)?;
        ensure!(result["version"] == 1, "Agent 协议版本不匹配");
        worker.catalog = serde_json::from_value(result)?;
        plugins::validate(&worker.catalog)?;
        Ok(worker)
    }
}

fn response(mut frame: Value, key: &str) -> Result<Value> {
    ensure!(
        frame["id"] == key && frame.get("method").is_none(),
        "Agent 响应顺序错误"
    );
    if let Some(error) = frame.get("error") {
        let message = error["message"].as_str().unwrap_or("Agent 任务失败");
        bail!("{}", visible(&message[..message.floor_char_boundary(2048)]));
    }
    ensure!(frame["result"].is_object(), "缺少有效的 Agent 结果");
    Ok(frame["result"].take())
}
pub struct Worker {
    pub child: Child,
    io: BufReader<UnixStream>,
    pub ext: Extensions,
    pub generation: String,
    pub catalog: Catalog,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields, tag = "method", content = "params")]
enum Request {
    #[serde(rename = "operation.propose")]
    Operation {
        turn: String,
        key: String,
        operation: Operation,
    },
    #[serde(rename = "model.request")]
    Model { turn: String, input: Value },
    #[serde(rename = "memory.manage")]
    Manage { turn: String },
    #[serde(rename = "memory.stage")]
    Stage {
        turn: String,
        effect: memory::Effect,
    },
    #[serde(rename = "team.request")]
    Team { turn: String, op: TeamOp },
    #[serde(rename = "turn.progress")]
    Progress {
        turn: String,
        text: String,
        kind: String,
    },
}
impl Worker {
    pub async fn dispose(&mut self) {
        let _ = timeout(Duration::from_millis(350), async {
            self.notify("agent.dispose").await?;
            self.child.wait().await?;
            Ok::<_, anyhow::Error>(())
        })
        .await;
    }
    async fn send(&mut self, method: &str, params: Value) -> Result<String> {
        let key = id();
        io::write_frame(
            self.io.get_mut(),
            &json!({"jsonrpc":"2.0","id":key,"method":method,"params":params}),
        )
        .await?;
        Ok(key)
    }
    pub async fn notify(&mut self, method: &str) -> Result<()> {
        io::write_frame(
            self.io.get_mut(),
            &json!({"jsonrpc":"2.0","method":method,"params":{}}),
        )
        .await
    }
    pub async fn distill(
        &mut self,
        session: &crate::session::Session,
        job: &memory::Job,
        settings: &Settings,
        notes: &[memory::Note],
    ) -> Result<memory::Distilled> {
        #[derive(Deserialize)]
        #[serde(deny_unknown_fields)]
        struct Generate {
            turn: String,
            phase: String,
            instructions: String,
            content: String,
        }
        let key = self
            .send("memory.compile", json!({"source":job,"records":notes}))
            .await?;
        let mut calls = 0;
        loop {
            let mut frame =
                timeout(Duration::from_secs(10), io::read_frame(&mut self.io)).await??;
            if frame.get("method").is_none() {
                let output = response(frame, &key)?;
                ensure!(
                    calls > 0
                        && (calls == 2
                            || output["writes"].as_array().is_some_and(|a| a.is_empty())),
                    "记忆提交缺少抽取或合并步骤"
                );
                return Ok(serde_json::from_value(output)?);
            }
            ensure!(
                frame["method"] == "memory.generate" && calls < 2,
                "记忆进程只能抽取和合并"
            );
            let request_id = frame["id"]
                .as_str()
                .context("缺少记忆请求编号")?
                .to_string();
            let g: Generate = serde_json::from_value(frame["params"].take())?;
            let phase = if calls == 0 { "extract" } else { "merge" };
            ensure!(
                g.turn == job.turn
                    && g.phase == phase
                    && g.instructions.len() <= 8192
                    && g.content.len() <= 160 * 1024,
                "记忆请求顺序或内容无效"
            );
            session.store.generating(&job.turn, phase).await?;
            calls += 1;
            let input = json!({"instructions":g.instructions,"messages":[{"role":"user","content":g.content}],"tools":[]});
            let (step, _) = timeout(
                Duration::from_secs(28),
                Conversation::default().request(
                    &session.core.auth,
                    settings,
                    &job.route,
                    input,
                    |_| {},
                ),
            )
            .await??;
            let text = step["text"].as_str().context("记忆模型没有返回文字")?;
            ensure!(text.len() <= 32 * 1024, "记忆模型输出过长");
            io::write_frame(
                self.io.get_mut(),
                &json!({"jsonrpc":"2.0","id":request_id,"result":text}),
            )
            .await?;
        }
    }

    pub async fn execute(&mut self, run: &Run) -> Result<String> {
        let session = &run.session;
        let settings = &run.config.settings;
        ensure!(
            self.catalog == run.config.catalog,
            "插件目录已变化，使用 /reload 重新核对"
        );
        run.controller().await?;
        let management = memory::management(run.action.as_deref());
        let enabled =
            |id: &str| self.catalog.services.iter().any(|p| p == id) && self.ext.permits(id);
        let can_team = enabled("team") && (run.member.is_some() || run.team_verb().is_some());
        ensure!(
            !management || (run.member.is_none() && enabled("memory")),
            "记忆插件已停用或当前组合未声明 memory 能力"
        );
        ensure!(
            run.team_verb().is_none() || can_team,
            "团队插件已停用或当前组合未声明 team 能力"
        );
        let history = if management || run.member.is_some() || run.team_verb().is_some() {
            vec![]
        } else {
            session.store.history(&run.config.route).await?
        };
        let memory = if enabled("memory") && run.action.is_none() && run.member.is_none() {
            session.store.memory_context(&run.config.route).await?
        } else {
            None
        };
        let steps = run.team_model_limit().unwrap_or(STEPS);
        let mut managed = false;
        let mut inferences = 0;
        let mut staged: Option<memory::Effect> = None;
        let mut used_mcp = false;
        let mcp = if settings.mode == cordiact_protocol::Mode::Code && self.ext.permits("mcp") {
            session
                .mcp
                .lock()
                .await
                .as_ref()
                .map(|server| server.specs())
                .unwrap_or_default()
        } else {
            vec![]
        };
        let task = json!({"id":run.id,"prompt":run.prompt,"history":history,"mode":settings.mode,"permissions":settings.permissions,"policy":settings.permissions.policy(),"provider":settings.provider,"model":settings.model,"action":run.action,"mcp":mcp,"maxSteps":steps,
            "plan":run.config.plan,"memory":memory,"teammate":run.member,
            "capabilities":self.ext.grants});
        if run.member.is_none() {
            session.phase("处理中").await;
        }
        let key = self.send("turn.start", task).await?;
        let mut conversation = Conversation::default();
        for _ in 0..256 {
            let mut frame = tokio::select! {
                biased;
                _=run.cancel.cancelled()=>bail!("已取消"),
                r=timeout(Duration::from_secs(60),io::read_frame(&mut self.io))=>r.context("Agent 长时间无响应")??,
            };
            if frame.get("method").is_none() {
                let v = response(frame, &key)?;
                let text = v["answer"].as_str().context("Agent 未返回结果")?;
                ensure!(
                    !text.trim().is_empty() && text.len() <= 144 * 1024,
                    "Agent 返回空结果或内容过长"
                );
                if let Some(mut effect) = staged {
                    // A third-party hook might stage before later tool calls.
                    // Host observations always cover the complete turn.
                    effect.used_mcp = used_mcp;
                    ensure!(run.notes.set(effect).is_ok(), "重复提交记忆");
                }
                return Ok(text.into());
            }
            let request_id = frame["id"].take();
            ensure!(
                request_id
                    .as_str()
                    .is_some_and(|id| !id.is_empty() && id.len() <= 64),
                "Agent 请求 ID 无效"
            );
            let obj = frame.as_object_mut().context("需要请求对象")?;
            obj.remove("id");
            obj.remove("jsonrpc");
            let request: Request =
                serde_json::from_value(frame).context("Agent 通道不支持此请求")?;
            run.controller().await?;
            let result = match request {
                Request::Manage { turn } => {
                    ensure!(
                        turn == run.id && management && !managed,
                        "这不是用户提交的记忆管理动作"
                    );
                    managed = true;
                    let page = session
                        .store
                        .manage_memory(
                            &run.config.route,
                            &run.id,
                            run.action.as_deref().unwrap_or_default(),
                            &run.prompt,
                        )
                        .await?;
                    if page.changed {
                        if run.prompt.split_whitespace().next() == Some("chat")
                            && matches!(run.action.as_deref(), Some("memory" | "memories"))
                        {
                            session.cancel_learning();
                        } else {
                            session.cancel_memory_scope(&run.config.route);
                        }
                        session.core.revision.fetch_add(1, Ordering::Release);
                    }
                    if matches!(run.prompt.trim(), "" | "list") {
                        let _ = run.listed_notes.set(page.records.clone());
                    }
                    serde_json::to_value(page)?
                }
                Request::Stage { turn, mut effect } => {
                    ensure!(turn == run.id, "记忆回合已失效");
                    memory
                        .as_ref()
                        .context("当前回合未启用记忆")?
                        .verify(&mut effect)?;
                    ensure!(staged.replace(effect).is_none(), "重复提交记忆");
                    Value::Null
                }
                Request::Team { turn, op } => {
                    ensure!(turn == run.id && can_team, "只能在获准的团队回合中协作");
                    run.team_request(op).await?
                }
                Request::Progress { turn, text, kind } => {
                    ensure!(
                        turn == run.id
                            && matches!(kind.as_str(), "progress" | "plan")
                            && text.len() <= 128 * 1024,
                        "Agent 进度无效"
                    );
                    ensure!(!management, "记忆管理动作不能写入进度");
                    session
                        .store
                        .event(&run.id, &kind, &run.tagged(&text))
                        .await?;
                    session.touch();
                    Value::Null
                }
                Request::Operation {
                    turn,
                    key,
                    operation,
                } => {
                    ensure!(
                        turn == run.id
                            && !key.is_empty()
                            && key.len() <= 192
                            && !key.chars().any(char::is_control),
                        "操作标识无效"
                    );
                    ensure!(!management, "记忆管理动作不能调用项目工具");
                    ensure!(
                        run.team_verb().is_none() || operation.read_only(),
                        "团队负责人仅可读取项目"
                    );
                    run.budget.operation()?;
                    used_mcp |= matches!(operation, Operation::Mcp { .. });
                    let receipt = run.perform(self, &key, operation).await?;
                    serde_json::to_value(receipt)?
                }
                Request::Model { turn, input } => {
                    ensure!(
                        turn == run.id && self.ext.permits("model"),
                        "当前组合未授权推理"
                    );
                    inferences += 1;
                    ensure!(
                        !management && inferences <= steps,
                        "当前动作没有剩余模型请求额度"
                    );
                    run.budget.model(run.member.is_some())?;
                    run.infer(&mut conversation, input).await?
                }
            };
            ensure!(!run.cancel.is_cancelled(), "已取消");
            io::write_frame(
                self.io.get_mut(),
                &json!({"jsonrpc":"2.0","id":request_id,"result":result}),
            )
            .await?;
        }
        bail!("Agent 请求次数超出限制")
    }
}
