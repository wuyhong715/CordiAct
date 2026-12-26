//! Model-backed extraction and consolidation run after a committed answer.
//! Their one low-memory worker never occupies the interactive pool, cannot
//! propose operations and never reuses a conversation or a tool response.
use crate::{
    session::Session,
    store::{
        Config,
        memory::{Distilled, Job},
    },
};
use anyhow::{Result, ensure};
use std::{
    collections::{HashMap, HashSet},
    sync::{Arc, Mutex, atomic::Ordering},
    time::Duration,
};
use tokio::time::timeout;
use tokio_util::sync::CancellationToken;

// Keep room for two bounded inference calls even on a cold start.
const JOB_TIMEOUT: Duration = crate::worker::START_TIMEOUT.saturating_add(Duration::from_secs(60));

struct Active {
    scope: String,
    session: i64,
    cancel: CancellationToken,
}
#[derive(Default)]
pub struct Learning {
    gate: tokio::sync::Mutex<()>,
    active: Mutex<HashMap<String, Active>>,
}
impl Session {
    pub fn cancel_learning(&self) {
        for a in self.core.learning.active.lock().unwrap().values() {
            if a.session == self.store.session_id() {
                a.cancel.cancel();
            }
        }
    }
    pub fn cancel_memory_scope(&self, route: &str) {
        let scope = self.store.memory_scope(route);
        for a in self.core.learning.active.lock().unwrap().values() {
            if a.scope == scope {
                a.cancel.cancel();
            }
        }
    }
    pub fn enqueue_learning(self: &Arc<Self>, job: Job, config: Config, cancel: CancellationToken) {
        let item = Active {
            scope: self.store.memory_scope(&job.route),
            session: self.store.session_id(),
            cancel: cancel.clone(),
        };
        self.core
            .learning
            .active
            .lock()
            .unwrap()
            .insert(job.turn.clone(), item);
        self.core.active.fetch_add(1, Ordering::AcqRel);
        let session = self.clone();
        tokio::spawn(async move {
            let core = &session.core;
            let turn = job.turn.clone();
            let lane = tokio::select! {
                biased;
                _=cancel.cancelled()=>None,
                gate=core.learning.gate.lock()=>Some(gate)
            };
            let mut eligible = HashSet::new();
            let mut aborted = lane.is_none();
            let result = if lane.is_none() {
                None
            } else {
                tokio::select! {
                    biased;
                    _=cancel.cancelled()=>{aborted=true;None}
                    r=timeout(JOB_TIMEOUT,session.generate(&job,config,&mut eligible))=>{
                        // The user already has their answer. Invalid output, a
                        // missing provider or a timeout degrades locally.
                        r.ok().and_then(Result::ok)
                    }
                }
            };
            if session
                .store
                .finish_learning(job, result, eligible, aborted || cancel.is_cancelled())
                .await
                .is_err()
            {
                eprintln!("记忆生成状态保存失败，请检查本地会话库");
            }
            core.learning.active.lock().unwrap().remove(&turn);
            core.active.fetch_sub(1, Ordering::AcqRel);
            core.revision.fetch_add(1, Ordering::Release);
            session.touch();
        });
    }

    async fn generate(
        &self,
        job: &Job,
        mut config: Config,
        eligible: &mut HashSet<i64>,
    ) -> Result<Distilled> {
        let records = self
            .store
            .merge_context(job)
            .await?
            .ok_or_else(|| anyhow::anyhow!("记忆任务失效"))?;
        eligible.extend(
            records
                .iter()
                .filter(|n| !n.pinned && n.origin != "manual")
                .map(|n| n.id),
        );
        let settings = &mut config.settings;
        if job.model != "current" {
            settings.model.clone_from(&job.model);
        }
        let (_, route, _) = self.core.auth.select(settings.provider, &settings.model)?;
        ensure!(
            route == job.route && !route.is_empty(),
            "记忆任务的账号或目的地址已变化"
        );
        let mut worker = self
            .core
            .runtime
            .isolated(&self.core.packages, settings, "memory")
            .await?;
        ensure!(
            worker.catalog == config.catalog
                && worker.ext.permits("model")
                && worker.ext.permits("memory"),
            "记忆任务的插件目录已变化"
        );
        let result = worker.distill(self, job, settings, &records).await;
        worker.dispose().await;
        result
    }
}
