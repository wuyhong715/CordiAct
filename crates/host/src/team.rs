//! A lead retains its normal pool slot. Its bounded children never acquire
//! that lock, and cannot spawn children of their own. Only inference and reads
//! overlap. Mutating operations share the session's single approval lane.
use crate::{
    session::{Run, Session},
    store::team::TeamOp,
};
use anyhow::{Context, Result, bail, ensure};
use cordiact_protocol::{Mode, Provider, TeamSignal, TeamView};
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    future::Future,
    pin::Pin,
    sync::{
        Arc, OnceLock,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
};
use tokio::{sync::Mutex, task::JoinSet};
use tokio_util::sync::CancellationToken;

const LANES: usize = 2;
pub const CHILD_STEPS: usize = 8;

#[derive(Default)]
pub struct Budget {
    models: AtomicUsize,
    reserve_summary: bool,
    operations: AtomicUsize,
    reviews: AtomicUsize,
    ran: AtomicBool,
}
impl Budget {
    pub fn new(reserve_summary: bool) -> Self {
        Self {
            reserve_summary,
            ..Self::default()
        }
    }
    pub fn model(&self, teammate: bool) -> Result<()> {
        // A rejected request must not consume the lead's final summary.
        let limit = 24 - usize::from(teammate && self.reserve_summary);
        ensure!(
            self.models
                .try_update(Ordering::Relaxed, Ordering::Relaxed, |n| (n < limit)
                    .then_some(n + 1))
                .is_ok(),
            "已用完本轮可分配的模型请求额度"
        );
        Ok(())
    }
    pub fn review(&self) -> bool {
        self.reviews
            .try_update(Ordering::Relaxed, Ordering::Relaxed, |n| {
                (n < 12).then_some(n + 1)
            })
            .is_ok()
    }
    pub fn operation(&self) -> Result<()> {
        ensure!(
            self.operations.fetch_add(1, Ordering::Relaxed) < 96,
            "已达本轮 96 次工具提议上限"
        );
        Ok(())
    }
}

#[derive(Default)]
pub struct Hub {
    running: Mutex<HashMap<u32, (String, CancellationToken)>>,
}
impl Session {
    // Hold the same lock for claim + registration, stop + cancellation and
    // result + removal. A stop cannot land between a claim and its token.
    pub async fn signal_team(
        &self,
        route: &str,
        turn: &str,
        team: &str,
        signal: TeamSignal,
    ) -> Result<()> {
        let running = self.hub.running.lock().await;
        let board = self
            .store
            .board(route, None, true)
            .await?
            .context("没有团队")?;
        ensure!(board.id == team, "任务板已切换，请刷新");
        self.store
            .change_team(
                route,
                turn,
                TeamOp::Signal {
                    signal: signal.clone(),
                },
                None,
            )
            .await?;
        match signal {
            TeamSignal::Cancel { number } => {
                if let Some((_, token)) = running.get(&number) {
                    token.cancel();
                }
            }
            TeamSignal::Stop { name } => {
                for (owner, token) in running.values() {
                    if *owner == name {
                        token.cancel();
                    }
                }
            }
            TeamSignal::Msg { .. } => {}
        }
        self.touch();
        Ok(())
    }
}
impl Run {
    pub fn tagged(&self, text: &str) -> String {
        match &self.member {
            Some(w) => format!("[{} · #{}] {text}", w.member.name, w.task.number),
            None => text.to_owned(),
        }
    }
    pub fn team_verb(&self) -> Option<&str> {
        (self.member.is_none() && self.action.as_deref() == Some("team"))
            .then(|| self.prompt.split_whitespace().next().unwrap_or("board"))
    }
    pub fn team_model_limit(&self) -> Option<usize> {
        if self.member.is_some() {
            return Some(CHILD_STEPS);
        }
        self.team_verb().map(|verb| match verb {
            "plan" | "summary" => 1,
            "auto" => 2,
            _ => 0,
        })
    }
    pub fn team_request(
        &self,
        op: TeamOp,
    ) -> Pin<Box<dyn Future<Output = Result<Value>> + Send + '_>> {
        // Box this one edge of the worker -> scheduler -> worker call graph.
        Box::pin(async move {
            let s = &self.session;
            let route = &self.config.route;
            let viewer = self.member.as_ref().map(|m| m.member.name.as_str());
            let verb = self.team_verb();
            if viewer.is_none() {
                let allowed = match &op {
                    TeamOp::Board => true,
                    TeamOp::New { .. } => matches!(verb, Some("new" | "plan" | "auto")),
                    TeamOp::Run => matches!(verb, Some("run" | "auto")),
                    TeamOp::Add { .. } => verb == Some("add"),
                    TeamOp::Task { .. } => verb == Some("task"),
                    TeamOp::Claim { .. } => verb == Some("claim"),
                    TeamOp::Retry { .. } => verb == Some("retry"),
                    TeamOp::Start { .. } => verb == Some("start"),
                    TeamOp::Signal { signal } => matches!(
                        (verb, signal),
                        (Some("msg"), TeamSignal::Msg { .. })
                            | (Some("stop"), TeamSignal::Stop { .. })
                            | (Some("cancel"), TeamSignal::Cancel { .. })
                    ),
                    TeamOp::Close => self.prompt.trim() == "close --confirm",
                };
                ensure!(
                    verb.is_some() && allowed,
                    "仅明确提交相应团队动作时才可执行此操作"
                );
            } else {
                ensure!(
                    matches!(
                        op,
                        TeamOp::Board
                            | TeamOp::Signal {
                                signal: TeamSignal::Msg { .. }
                            }
                    ),
                    "队友不可嵌套创建或调度团队"
                );
            }
            match op {
                TeamOp::Board => {}
                TeamOp::Run => {
                    ensure!(
                        !self.budget.ran.swap(true, Ordering::AcqRel),
                        "每个回合只允许运行一次任务板"
                    );
                    self.schedule().await?;
                }
                op => {
                    s.store.change_team(route, &self.id, op, viewer).await?;
                    s.touch();
                }
            }
            let board = s.store.board(route, viewer, false).await?;
            Ok(json!(board))
        })
    }
    async fn schedule(&self) -> Result<()> {
        let s = &self.session;
        let route = &self.config.route;
        let board: TeamView = s
            .store
            .board(route, None, true)
            .await?
            .context("请先建队")?;
        ensure!(
            !board.members.is_empty() && !board.tasks.is_empty(),
            "请先添加队友和任务"
        );
        s.phase("团队协作中").await;
        let mut jobs = JoinSet::new();
        let mut failure = None;
        loop {
            while jobs.len() < LANES && !self.cancel.is_cancelled() && failure.is_none() {
                let mut running = s.hub.running.lock().await;
                let work = match s.store.claim(route, &self.id).await {
                    Ok(Some(work)) => work,
                    Ok(None) => break,
                    Err(e) => {
                        failure = Some(e);
                        break;
                    }
                };
                let cancel = self.cancel.child_token();
                running.insert(work.task.number, (work.member.name.clone(), cancel.clone()));
                let mut config = self.config.clone();
                if work.member.plan {
                    config.settings.mode = Mode::Plan;
                    config.settings.permissions = cordiact_protocol::Permission::ReadOnly;
                }
                // No private parent plan or transcript is inherited.
                config.plan = Default::default();
                let (action, prompt) = if let Some(raw) = work.task.text.strip_prefix('/') {
                    let (a, p) = raw.split_once(char::is_whitespace).unwrap_or((raw, ""));
                    (Some(a.to_string()), p.trim().to_owned())
                } else {
                    (None, work.task.text.clone())
                };
                let child = Run {
                    session: s.clone(),
                    config,
                    id: self.id.clone(),
                    cancel,
                    user_request: self.user_request.clone(),
                    refused: AtomicBool::new(false),
                    prompt,
                    action,
                    generation: self.generation.clone(),
                    member: Some(work),
                    notes: OnceLock::new(),
                    listed_notes: OnceLock::new(),
                    budget: Arc::clone(&self.budget),
                    failed: AtomicBool::new(false),
                };
                jobs.spawn(child.run_member());
                s.touch();
            }
            let Some(result) = jobs.join_next().await else {
                break;
            };
            if let Err(error) = result.context("队友执行中止").and_then(|v| v) {
                failure = Some(error);
            }
            if failure.is_some() {
                for (_, token) in s.hub.running.lock().await.values() {
                    token.cancel();
                }
            }
        }
        s.hub.running.lock().await.clear();
        s.store.interrupt_team(route, &self.id).await?;
        s.touch();
        if let Some(err) = failure {
            return Err(err);
        }
        ensure!(!self.cancel.is_cancelled(), "已取消团队运行");
        Ok(())
    }
    async fn run_member(self) -> Result<()> {
        let s = &self.session;
        let w = self.member.as_ref().context("缺少队友任务")?;
        let result = self.drive_member().await;
        let mut running = s.hub.running.lock().await;
        let (status, answer) = if self.cancel.is_cancelled() {
            ("cancelled", "已停止，已执行的操作请核对回执。".to_owned())
        } else {
            match result {
                Ok(text) if !self.failed.load(Ordering::Relaxed) => ("done", text),
                Ok(text) => ("failed", text),
                Err(e) => ("failed", format!("{e:#}")),
            }
        };
        s.store
            .complete_task(&self.config.route, &self.id, w, status, &answer)
            .await?;
        running.remove(&w.task.number);
        s.touch();
        Ok(())
    }
    async fn drive_member(&self) -> Result<String> {
        self.controller().await?;
        if let Some(action) = &self.action {
            ensure!(
                self.config.catalog.actions.iter().any(|a| &a.id == action),
                "指定的队友动作未启用"
            );
            ensure!(
                action != "run"
                    || (self.config.settings.mode == Mode::Code && !self.prompt.is_empty()),
                "队友执行命令需要可执行的会话权限、非只读角色和命令内容"
            );
        } else if self.config.settings.provider == Provider::Offline
            && self.config.catalog.plugins.iter().any(|p| p == "coding")
        {
            bail!(
                "离线时请明确分配 /inspect、/read 文件、/search 关键词等本地动作，或选择模型后重新建队"
            )
        }
        let core = &self.session.core;
        let mut worker = tokio::select! {
            biased;
            _ = self.cancel.cancelled() => bail!("已取消队友启动"),
            result = core.runtime.isolated(
                &core.packages, &self.config.settings, &self.generation,
            ) => result?,
        };
        let answer = worker.execute(self).await;
        worker.dispose().await;
        answer
    }
}

#[cfg(test)]
mod tests {
    use super::Budget;
    #[test]
    fn reviews_share_a_separate_limited_budget() {
        let budget = Budget::new(true);
        for _ in 0..12 {
            assert!(budget.review());
        }
        assert!(!budget.review());
        for _ in 0..23 {
            budget.model(true).unwrap();
        }
        assert!(!budget.review());
        budget.model(false).unwrap();
    }

    #[test]
    fn auto_reserves_the_last_request_for_the_lead() {
        for auto in [false, true] {
            let budget = Budget::new(auto);
            budget.model(false).unwrap();
            for _ in 0..22 {
                budget.model(true).unwrap();
            }
            assert_eq!(budget.model(true).is_err(), auto);
            assert!(budget.model(true).is_err());
            assert_eq!(budget.model(false).is_ok(), auto);
            assert!(budget.model(false).is_err());
        }
    }
}
