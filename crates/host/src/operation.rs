//! An operation is proposed by an agent. The host computes the exact
//! preview, enforces a single scoped decision, and records the actual outcome.
use crate::{
    io,
    model::Conversation,
    process,
    review::{Application, Outcome},
    session::Run,
    store::Receipt,
    worker::Worker,
    workspace::{Change, Workspace},
};
use anyhow::{Context, Result, bail, ensure};
use cordiact_protocol::{Mode, id, visible};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::sync::{Arc, atomic::Ordering};

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields, tag = "kind", rename_all = "lowercase")]
pub enum Operation {
    List {
        path: String,
        offset: Option<usize>,
    },
    Read {
        path: String,
        start_line: Option<usize>,
        count: Option<usize>,
        frontmatter: Option<bool>,
        optional: Option<bool>,
    },
    Search {
        path: String,
        query: String,
    },
    Changes {
        checkpoint: Option<String>,
    },
    Restore {
        checkpoint: String,
    },
    Create {
        path: String,
        text: String,
    },
    Edit {
        path: String,
        revision: String,
        old_text: String,
        new_text: String,
    },
    Command {
        program: String,
        args: Vec<String>,
        #[serde(default, skip_serializing_if = "process::Scope::implicit")]
        scope: process::Scope,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        justification: Option<String>,
    },
    Mcp {
        server: String,
        tool: String,
        arguments: Value,
    },
}
pub(crate) enum Prepared {
    Read(Value),
    Change(Change),
    Command(String, Vec<String>, process::Boundary),
    Mcp(String, Value),
}
impl Operation {
    pub fn read_only(&self) -> bool {
        self.info().0 == "read"
    }
    fn info(&self) -> (&'static str, String) {
        match self {
            Self::List { path, .. } => ("read", format!("列目录  {path}")),
            Self::Read { path, .. } => ("read", format!("读取  {path}")),
            Self::Search { path, .. } => ("read", format!("搜索  {path}")),
            Self::Changes { .. } => ("read", "查看本会话的文件变更".into()),
            Self::Restore { checkpoint } => ("write", format!("恢复变更前的内容  {checkpoint}")),
            Self::Create { path, .. } => ("write", format!("新建文件  {path}")),
            Self::Edit { path, .. } => ("write", format!("修改文件  {path}")),
            Self::Command { program, .. } => ("command", format!("运行命令  {program}")),
            Self::Mcp { tool, .. } => ("mcp", format!("调用本地工具  {tool}")),
        }
    }
    async fn prepare(self, run: &Run) -> Result<Prepared> {
        let store = &run.session.store;
        let workspace = run.session.workspace.clone();
        match self {
            Self::Changes { checkpoint: None } => Ok(Prepared::Read(store.checkpoints().await?)),
            Self::Changes {
                checkpoint: Some(key),
            } => {
                let point = store.checkpoint(&key).await?;
                Ok(Prepared::Read(serde_json::json!({"path":point.path,
                    "revision":point.revision,"diff":point.diff,"can_restore":point.previous.is_some()})))
            }
            Self::Restore { checkpoint } => {
                let point = store.checkpoint(&checkpoint).await?;
                tokio::task::spawn_blocking(move || workspace.restore(point).map(Prepared::Change))
                    .await?
            }
            Self::Command {
                program,
                args,
                scope,
                justification,
            } => {
                process::validate(&program, &args)?;
                let level = run.config.settings.permissions;
                let core = run.session.core.clone();
                let cancel = run.cancel.clone();
                tokio::task::spawn_blocking(move || {
                    process::Boundary::prepare(
                        &core.sandbox,
                        &workspace,
                        level,
                        scope,
                        justification,
                        &cancel,
                    )
                    .map(|boundary| Prepared::Command(program, args, boundary))
                })
                .await?
            }
            other => tokio::task::spawn_blocking(move || other.local(&workspace)).await?,
        }
    }
    fn local(self, w: &Workspace) -> Result<Prepared> {
        use Prepared::*;
        Ok(match self {
            Self::Changes { .. } | Self::Restore { .. } => bail!("需要会话检查点"),
            Self::List { path, offset } => Read(w.list(&path, offset.unwrap_or(0))?),
            Self::Read {
                path,
                start_line,
                count,
                frontmatter,
                optional,
            } => {
                if frontmatter.unwrap_or(false) {
                    ensure!(
                        start_line.is_none() && count.is_none() && !optional.unwrap_or_default(),
                        "技能头不能指定页码或使用可选读取"
                    );
                    Read(w.frontmatter(&path)?)
                } else {
                    Read(w.read(
                        &path,
                        start_line.unwrap_or(1),
                        count.unwrap_or(500),
                        optional.unwrap_or_default(),
                    )?)
                }
            }
            Self::Search { path, query } => Read(w.search(&path, &query)?),
            Self::Create { path, text } => Change(w.create(path, text)?),
            Self::Edit {
                path,
                revision,
                old_text,
                new_text,
            } => Change(w.edit(path, &revision, &old_text, &new_text)?),
            Self::Command { .. } => bail!("需要会话权限和命令沙盒"),
            Self::Mcp {
                server,
                tool,
                arguments,
            } => {
                ensure!(
                    server == "local"
                        && io::name(&tool)
                        && arguments.is_object()
                        && serde_json::to_vec(&arguments)?.len() <= 32768,
                    "无效的 MCP 请求"
                );
                Mcp(tool, arguments)
            }
        })
    }
}
impl Prepared {
    async fn preview(&self, run: &Run) -> Result<Option<String>> {
        let session = &run.session;
        let w = &session.workspace;
        let preview = match self {
            Self::Read(_) => return Ok(None),
            Self::Change(c) => format!("工作区  {}\n{}\n\n{}", w.root.display(), c.base(), c.diff),
            Self::Command(program, args, env) => process::preview(w, program, args, env)?,
            Self::Mcp(tool, args) => {
                let lock = session.mcp.lock().await;
                let server = lock.as_ref().context("未启用 MCP 服务")?;
                let warning = if server.cordihost {
                    "CordiHost 手机工具。手机目录由宿主授权，本地路径相对于 ~/Share。分享、打开和浏览器操作还需在手机上确认。"
                } else {
                    "外部工具有当前用户的系统权限，可能影响其他文件或网络。"
                };
                format!(
                    "{warning}\n程序  {}\n工具  {}\n参数  {}",
                    server.source,
                    server.target(tool)?,
                    serde_json::to_string_pretty(args)?
                )
            }
        };
        let clean = visible(&preview);
        ensure!(
            serde_json::to_vec(&clean)?.len() <= 200 * 1024,
            "操作预览过长，请拆分"
        );
        Ok(Some(clean))
    }
    async fn execute(self, run: &Run, op: &str) -> Result<Receipt> {
        let session = &run.session;
        let workspace = Arc::clone(&session.workspace);
        if run.cancel.is_cancelled() {
            return Ok(Receipt::error(op, "denied", "已取消，未执行"));
        }
        match self {
            Self::Read(v) => Ok(Receipt::new(op, "ok", v, None)),
            Self::Change(c) => {
                let result = tokio::task::spawn_blocking(move || workspace.apply(c)).await?;
                Ok(match result {
                    Ok(v) => Receipt::new(op, "ok", v, None),
                    Err(e) => {
                        let msg = format!("{e:#}");
                        let status = if msg.contains("已写入") {
                            "unknown"
                        } else {
                            "conflict"
                        };
                        Receipt::error(op, status, msg)
                    }
                })
            }
            Self::Command(program, args, env) => {
                let value = process::run(workspace, &program, &args, env, &run.cancel).await?;
                let ok = value["exit_code"] == 0 && value["reason"] == "";
                Ok(Receipt::new(
                    op,
                    if ok { "ok" } else { "failed" },
                    value,
                    None,
                ))
            }
            Self::Mcp(tool, arguments) => {
                let mut lock = session.mcp.lock().await;
                let server = lock.as_mut().context("本地工具已退出")?;
                let result = tokio::select! {
                    r=server.call(&tool,arguments)=>r,
                    _=run.cancel.cancelled()=>Err(anyhow::anyhow!("工具调用中断")),
                };
                match result {
                    Ok(value) => Ok(Receipt::new(
                        op,
                        if value["isError"] == true {
                            "failed"
                        } else {
                            "ok"
                        },
                        value,
                        None,
                    )),
                    Err(e) => {
                        *lock = None;
                        drop(lock);
                        session.clear_mcp().await;
                        Err(e)
                    }
                }
            }
        }
    }
}
fn summary(label: &str, r: &Receipt) -> String {
    let v = &r.value;
    if let Some(out) = v["stdout"].as_str() {
        let code = if let Some(n) = v["exit_code"].as_i64() {
            format!("退出码 {n}")
        } else if let Some(signal) = v["signal"].as_i64() {
            format!("信号 {signal}")
        } else {
            String::new()
        };
        return format!(
            "{label} · {code}  {}\n{out}{}",
            v["reason"].as_str().unwrap_or_default(),
            v["stderr"].as_str().unwrap_or_default()
        );
    }
    if let Some(rev) = v["revision"].as_str() {
        return format!("{label} · 版本 {rev}");
    }
    if let Some(entries) = v["entries"].as_array() {
        return format!("{label} · {} 项", entries.len());
    }
    if let Some(matches) = v["matches"].as_array() {
        return format!("{label} · {} 处", matches.len());
    }
    if let Some(content) = v.get("content") {
        return format!("{label}\n{content}");
    }
    label.to_string()
}
impl Run {
    pub async fn perform(
        &self,
        worker: &mut Worker,
        key: &str,
        operation: Operation,
    ) -> Result<Receipt> {
        let session = &self.session;
        let store = &session.store;
        let key = match &self.member {
            Some(w) => format!("team:{}:{}:{key}", w.task.number, w.task.attempt),
            None => format!("op:{key}"),
        };
        let fingerprint = io::hash(serde_json::to_vec(&operation)?);
        if let Some(r) = store.lookup(&self.id, &key, &fingerprint).await? {
            return Ok(r);
        }
        let op = id();
        let (cap, label) = operation.info();
        let label = self.tagged(&label);
        // Hold the lane from preparation to the durable receipt, including
        // the revision check. No two agents can overwrite an approval slot.
        let _lane = if cap == "read" {
            None
        } else {
            let lock = tokio::select! {
                biased;
                _=self.cancel.cancelled()=>bail!("排队中的操作已取消"),
                lock=session.effects.lock()=>lock,
            };
            self.controller().await?;
            Some(lock)
        };
        ensure!(label.len() <= 2304, "操作名称过长");
        let mut grant = None;
        let prepared = if !worker.ext.permits(cap)
            || (cap != "read"
                && (self.config.settings.mode == Mode::Plan
                    || self.refused.load(Ordering::Acquire)))
        {
            Err(Receipt::error(
                &op,
                "denied",
                "计划模式、插件权限或本轮先前的拒绝不允许此操作",
            ))
        } else {
            match operation.prepare(self).await {
                Err(e) => Err(Receipt::error(&op, "failed", format!("{e:#}"))),
                Ok(p) => match p.preview(self).await {
                    Err(e) => Err(Receipt::error(&op, "failed", e.to_string())),
                    Ok(None) => Ok(p),
                    Ok(Some(preview)) => {
                        let request = Application {
                            id: &op,
                            title: &visible(&label),
                            preview,
                            action: &p,
                        };
                        match self.authorize(worker, request).await? {
                            Outcome::Allowed(token) => {
                                grant = Some(token);
                                Ok(p)
                            }
                            Outcome::Denied(reason) => {
                                self.refused.store(true, Ordering::Release);
                                Err(Receipt::error(&op, "denied", reason))
                            }
                        }
                    }
                },
            }
        };
        if prepared.is_ok() && cap != "read" {
            session.phase("正在执行").await;
        }
        let intent = if prepared.is_ok() {
            label.clone()
        } else {
            format!("未执行  {label}")
        };
        store
            .intent(&self.id, &key, &fingerprint, &op, &intent)
            .await?;
        session.touch();
        let checkpoint = match &prepared {
            Ok(Prepared::Change(c)) => Some(c.checkpoint()),
            _ => None,
        };
        let receipt = match prepared {
            Err(r) => r,
            Ok(_)
                if cap != "read"
                    && (grant.is_none_or(|t| t.is_cancelled())
                        || worker.child.try_wait()?.is_some()) =>
            {
                Receipt::error(&op, "denied", "授权已失效或 Agent 已退出，未执行")
            }
            Ok(action) => match action.execute(self, &op).await {
                Ok(v) => v,
                Err(e) => Receipt::error(&op, "unknown", format!("结果待核对：{e:#}")),
            },
        };
        store
            .settle(&self.id, &receipt, summary(&label, &receipt), checkpoint)
            .await?;
        if cap != "read" || self.member.is_none() {
            session
                .phase(if self.member.is_some() {
                    "团队协作中"
                } else {
                    "处理中"
                })
                .await;
        } else {
            session.touch();
        }
        if receipt.status == "denied" || (self.action.is_some() && receipt.status != "ok") {
            self.failed.store(true, Ordering::Relaxed);
        }
        if receipt.status == "unknown" {
            if self.member.is_some() {
                session.stop().await;
            }
            bail!("操作结果待核对，停止后续派发")
        }
        Ok(receipt)
    }

    pub async fn infer(&self, conversation: &mut Conversation, input: Value) -> Result<Value> {
        let s = &self.session;
        let op = id();
        let label = format!(
            "请求模型  {} · {}",
            self.config.settings.provider.label(),
            self.config.settings.model
        );
        let label = self.tagged(&label);
        let hash = io::hash(serde_json::to_vec(&input)?);
        s.store
            .intent(&self.id, &format!("model:{op}"), &hash, &op, &label)
            .await?;
        if self.member.is_none() {
            s.phase("模型推理中").await;
        } else {
            s.touch();
        }
        let request = conversation.request(
            &s.core.auth,
            &self.config.settings,
            &self.config.route,
            input,
            |delta| {
                if self.member.is_none() {
                    s.delta(delta)
                }
            },
        );
        let result = tokio::select! {
            biased;
            _=self.cancel.cancelled()=>Err(anyhow::anyhow!("传输已取消，可能已产生用量")),
            result=request=>result,
        };
        if self.member.is_none() {
            s.clear_stream();
        }
        match result {
            Ok((step, usage)) => {
                let r = Receipt::new(&op, "ok", usage, None);
                let msg = format!("模型已完成 · {} 项工具调用", r.value["calls"]);
                s.store
                    .settle(&self.id, &r, self.tagged(&msg), None)
                    .await?;
                if self.member.is_none() {
                    s.phase("处理中").await;
                } else {
                    s.touch();
                }
                Ok(step)
            }
            Err(e) => {
                let r = Receipt::error(&op, "failed", e.to_string());
                s.store.settle(&self.id, &r, label, None).await?;
                s.touch();
                bail!("{e}")
            }
        }
    }
}
