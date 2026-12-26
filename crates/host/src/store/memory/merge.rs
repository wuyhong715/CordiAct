//! Separate, non-replayed learning jobs. Only the chosen route may see the
//! redacted source; a merge can only supersede unlocked, generated records.
use super::{LIMIT, Note, Store, clean, digest, normalize};
use anyhow::{Result, ensure};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;

#[derive(Serialize)]
pub struct Job {
    pub turn: String,
    pub(super) user: String,
    pub(super) answer: String,
    #[serde(skip)]
    pub model: String,
    #[serde(skip)]
    pub route: String,
    #[serde(skip)]
    pub(super) fallback: Vec<String>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Distilled {
    writes: Vec<Write>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Write {
    text: String,
    replaces: Vec<i64>,
    evidence: Vec<String>,
}

impl Store {
    pub fn memory_scope(&self, route: &str) -> String {
        crate::io::hash(format!("{}\0{route}", self.project))
    }
    pub fn session_id(&self) -> i64 {
        self.session
    }

    pub async fn merge_context(&self, job: &Job) -> Result<Option<Vec<Note>>> {
        let (store, turn, route) = (self.clone(), job.turn.clone(), job.route.clone());
        self.db
            .run(move |db| {
                let status = store.policy(db, &route)?;
                if status.learn != "auto"
                    || status.chat != "default"
                    || !db.query_row(
                        "SELECT EXISTS(SELECT 1 FROM memory_runs WHERE turn=? AND status='queued')",
                        [turn],
                        |r| r.get::<_, bool>(0),
                    )?
                {
                    return Ok(None);
                }
                if !status.enabled {
                    return Ok(Some(vec![]));
                }
                Ok(Some(store.notes(db, &route, true)?))
            })
            .await
    }
    pub async fn generating(&self, turn: &str, phase: &str) -> Result<()> {
        let (turn, phase) = (turn.to_owned(), phase.to_owned());
        self.db
            .run(move |db| {
                let prev = if phase == "extract" {
                    "queued"
                } else {
                    "extract"
                };
                ensure!(
                    db.execute(
                        "UPDATE memory_runs SET status=?,calls=calls+1 WHERE turn=? AND status=?",
                        params![phase, turn, prev]
                    )? == 1,
                    "记忆任务已失效"
                );
                Ok(())
            })
            .await
    }
    pub async fn finish_learning(
        &self,
        job: Job,
        output: Option<Distilled>,
        eligible: HashSet<i64>,
        cancelled: bool,
    ) -> Result<()> {
        let store = self.clone();
        self.db
            .run(move |db| store.commit_learning(db, &job, output, &eligible, cancelled))
            .await
    }

    fn commit_learning(
        &self,
        db: &mut Connection,
        job: &Job,
        output: Option<Distilled>,
        eligible: &HashSet<i64>,
        cancelled: bool,
    ) -> Result<()> {
        let tx = db.transaction()?;
        let active:bool=tx.query_row(
                "SELECT EXISTS(SELECT 1 FROM memory_runs WHERE turn=? AND status IN ('queued','extract','merge'))",
                [&job.turn],|r|r.get(0))?;
        if !active {
            return Ok(());
        }
        let status = self.policy(&tx, &job.route)?;
        let (method, updates) = if cancelled || status.learn != "auto" || status.chat != "default" {
            ("cancelled", 0)
        } else if let Some(output) = output {
            let mut count = 0u32;
            let mut used = HashSet::new();
            let user = normalize(&job.user);
            let answer = normalize(&job.answer);
            for write in output.writes.into_iter().take(6) {
                if write.evidence.is_empty()
                    || write.evidence.len() > 6
                    || !write.evidence.iter().all(|s| {
                        let q = normalize(s);
                        q.chars().count() >= 2
                            && q.len() <= 768
                            && (user.contains(&q) || answer.contains(&q))
                    })
                    || write.replaces.len() > 6
                    || !write
                        .replaces
                        .iter()
                        .all(|n| eligible.contains(n) && !used.contains(n))
                {
                    continue;
                }
                if self.write_note(&tx, job, "model", &write)? {
                    count += 1;
                    used.extend(write.replaces);
                }
            }
            (if count > 0 { "model" } else { "empty" }, count)
        } else {
            ("fallback", self.learn_local(&tx, job)?)
        };
        tx.execute(
            "UPDATE memory_runs SET status=?,updates=? WHERE turn=?",
            params![method, updates, job.turn],
        )?;
        tx.commit()?;
        Ok(())
    }

    pub(super) fn learn_local(&self, db: &Connection, job: &Job) -> Result<u32> {
        let mut added = 0;
        for text in &job.fallback {
            let write = Write {
                text: text.clone(),
                replaces: vec![],
                evidence: vec![],
            };
            if self.write_note(db, job, "user", &write)? {
                added += 1;
            }
        }
        Ok(added)
    }

    fn write_note(&self, db: &Connection, job: &Job, origin: &str, write: &Write) -> Result<bool> {
        let Ok(text) = clean(&write.text) else {
            return Ok(false);
        };
        let hash = digest(&text);
        let route = &job.route;
        if db.query_row(
            "SELECT EXISTS(SELECT 1 FROM forgotten WHERE project=? AND route=? AND digest=?)",
            params![self.project, route, hash],
            |r| r.get::<_, bool>(0),
        )? {
            return Ok(false);
        }
        let mut replace = write.replaces.clone();
        replace.sort_unstable();
        replace.dedup();
        for n in &replace {
            let allowed: bool = db.query_row(
                "SELECT EXISTS(SELECT 1 FROM memories WHERE id=? AND project=? AND route=?
                AND origin IN ('user','model') AND pinned=0)",
                params![n, self.project, route],
                |r| r.get(0),
            )?;
            if !allowed {
                return Ok(false);
            }
        }
        let known: Option<i64> = db
            .query_row(
                "SELECT id FROM memories WHERE project=? AND route=? AND digest=?",
                params![self.project, route, hash],
                |r| r.get(0),
            )
            .optional()?;
        if let Some(known) = known {
            if !replace.contains(&known) {
                return Ok(false);
            }
            // Preserve the existing ID when consolidation keeps its wording.
            if let Some(index) = replace.iter().position(|n| *n == known) {
                replace.swap(0, index);
            }
        }
        let id = if let Some((&id, rest)) = replace.split_first() {
            db.execute("UPDATE memories SET body=?,digest=?,source=?,turn=?,origin=?,changed=unixepoch() WHERE id=?",
                params![text,hash,self.session,job.turn,origin,id])?;
            for n in rest {
                db.execute("INSERT OR IGNORE INTO memory_sources(note,turn) SELECT ?,turn FROM memory_sources WHERE note=?",params![id,n])?;
                db.execute("DELETE FROM memories WHERE id=?", [n])?;
            }
            id
        } else {
            if self.policy(db, route)?.saved >= LIMIT {
                return Ok(false);
            }
            db.execute("INSERT INTO memories(project,route,body,digest,source,turn,origin,pinned) VALUES(?,?,?,?,?,?,?,0)",
                params![self.project,route,text,hash,self.session,job.turn,origin])?;
            db.last_insert_rowid()
        };
        db.execute(
            "INSERT OR IGNORE INTO memory_sources(note,turn) VALUES(?,?)",
            params![id, job.turn],
        )?;
        db.execute(
            "DELETE FROM memory_sources WHERE note=?1 AND rowid NOT IN
            (SELECT rowid FROM memory_sources WHERE note=?1 ORDER BY rowid DESC LIMIT 8)",
            [id],
        )?;
        Ok(true)
    }
}
