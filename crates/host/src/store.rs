//! A single owner serializes all commits. No executor thread blocks on SQLite.
pub mod memory;
pub mod team;
use anyhow::{Context, Result, ensure};
use cordiact_protocol::{Catalog, Composition, Event, Plan, Settings, id, visible};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{path::Path, thread};
use tokio::sync::{mpsc, oneshot};

type Work = Box<dyn FnOnce(&mut Connection) + Send>;
#[derive(Clone)]
pub struct Database(mpsc::Sender<Work>);
#[derive(Clone)]
pub struct Store {
    db: Database,
    session: i64,
    project: String,
}

/// The complete original stays in Rust. Agents may request a recorded diff
/// or propose a restore, but do not receive the original as an undo token.
pub struct Checkpoint {
    pub path: String,
    pub previous: Option<String>,
    pub revision: String,
    pub diff: String,
}

#[derive(Clone, Default, Serialize, Deserialize)]
pub struct Config {
    pub settings: Settings,
    #[serde(default)]
    pub plan: Plan,
    pub catalog: Catalog,
    pub previous: Option<Previous>,
    // Persist only the fingerprint of the selected model destination.
    pub route: String,
    #[serde(default)]
    pub reviewer_route: String,
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(untagged)]
pub enum Previous {
    Composition(Composition),
    Legacy(Vec<String>),
}
impl Previous {
    pub fn into_composition(self) -> Composition {
        match self {
            Self::Composition(c) => c,
            Self::Legacy(extensions) => Composition {
                extensions,
                ..Default::default()
            },
        }
    }
}

#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct Receipt {
    pub id: String,
    pub status: String,
    pub value: Value,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}
impl Receipt {
    pub fn new(id: &str, status: &str, value: Value, error: Option<String>) -> Self {
        Self {
            id: id.into(),
            status: status.into(),
            value,
            error,
        }
    }
    pub fn error(id: &str, status: &str, error: impl Into<String>) -> Self {
        Self::new(id, status, json!({}), Some(error.into()))
    }
}

fn record(db: &Connection, session: i64, turn: &str, kind: &str, text: &str) -> Result<()> {
    let s = visible(text);
    let body = if s.len() > 144 * 1024 {
        format!("{}\n… 已截断", &s[..s.floor_char_boundary(144 * 1024)])
    } else {
        s
    };
    db.execute(
        "INSERT INTO events(session,turn,kind,body) VALUES (?,?,?,?)",
        params![session, turn, kind, body],
    )?;
    Ok(())
}

impl Database {
    pub fn open(path: &Path, memory: bool) -> Result<Self> {
        let mut db = if memory {
            Connection::open_in_memory()?
        } else {
            Connection::open(path)?
        };
        let version: i64 = db.query_row("PRAGMA user_version", [], |r| r.get(0))?;
        ensure!(
            (0..=3).contains(&version),
            "会话库版本比本程序新，请升级 CordiAct"
        );
        db.execute_batch(
            "PRAGMA journal_mode=DELETE; PRAGMA synchronous=FULL; PRAGMA foreign_keys=ON; PRAGMA secure_delete=ON;",
        )?;
        let tx = db.transaction()?;
        tx.execute_batch(
            "
          CREATE TABLE IF NOT EXISTS sessions (
            id INTEGER PRIMARY KEY, project TEXT NOT NULL, name TEXT NOT NULL, config TEXT NOT NULL,
            UNIQUE(project,name)
          );
          CREATE TABLE IF NOT EXISTS turns (
            turn TEXT PRIMARY KEY, session INTEGER NOT NULL REFERENCES sessions(id),
            submit TEXT NOT NULL, fingerprint TEXT NOT NULL, active INTEGER NOT NULL,
            UNIQUE(session,submit)
          );
          CREATE TABLE IF NOT EXISTS events (
            seq INTEGER PRIMARY KEY AUTOINCREMENT, session INTEGER NOT NULL REFERENCES sessions(id),
            turn TEXT NOT NULL, kind TEXT NOT NULL, body TEXT NOT NULL,
            time INTEGER NOT NULL DEFAULT (unixepoch())
          );
          CREATE INDEX IF NOT EXISTS recent ON events(session,seq);
          CREATE INDEX IF NOT EXISTS by_turn ON events(turn,kind);
          CREATE TABLE IF NOT EXISTS model_turns (
            turn TEXT PRIMARY KEY REFERENCES turns(turn),
            session INTEGER NOT NULL REFERENCES sessions(id), route TEXT NOT NULL
          );
          CREATE INDEX IF NOT EXISTS by_route ON model_turns(session,route);
          CREATE TABLE IF NOT EXISTS operations (
            id TEXT PRIMARY KEY, turn TEXT NOT NULL REFERENCES turns(turn),
            op_key TEXT NOT NULL, fingerprint TEXT NOT NULL, label TEXT NOT NULL,
            receipt TEXT, UNIQUE(turn,op_key)
          );
          CREATE TABLE IF NOT EXISTS checkpoints (
            seq INTEGER PRIMARY KEY, session INTEGER NOT NULL REFERENCES sessions(id),
            operation TEXT NOT NULL UNIQUE REFERENCES operations(id),
            path TEXT NOT NULL, previous TEXT, revision TEXT NOT NULL, diff TEXT NOT NULL
          );
          CREATE INDEX IF NOT EXISTS checkpoint_session ON checkpoints(session, seq);
          PRAGMA user_version=3;",
        )?;
        if version == 2 {
            // The preview used a review queue and had no model-backed learning.
            // Preserve old candidates for inspection without injecting them or
            // turning a local preference into authorization for paid requests.
            tx.execute_batch(
                "UPDATE memories SET origin='legacy' WHERE pending=1;
                ALTER TABLE memories DROP COLUMN pending;
                ALTER TABLE memory_policy ADD COLUMN model TEXT NOT NULL DEFAULT 'current';
                ALTER TABLE memory_policy ADD COLUMN revision INTEGER NOT NULL DEFAULT 0;
                UPDATE memory_policy SET learn='off';",
            )?;
        }
        tx.execute_batch(memory::SCHEMA)?;
        if version == 2 {
            tx.execute(
                "INSERT INTO memory_sources(note, turn) SELECT id, turn FROM memories",
                [],
            )?;
        }
        tx.execute_batch(team::SCHEMA)?;
        team::recover(&tx)?;
        // An uncommitted external effect is never replayed on startup.
        let pending=tx.prepare("SELECT o.id,o.turn,o.label,t.session FROM operations o JOIN turns t USING(turn) WHERE o.receipt IS NULL")?
            .query_map([],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?,r.get::<_,i64>(3)?)))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        for (op, turn, label, session) in pending {
            let msg = format!("{label} · {op}\n运行时中断，结果待核对，未重试。");
            let receipt = Receipt::error(&op, "unknown", msg.clone());
            tx.execute(
                "UPDATE operations SET receipt=? WHERE id=?",
                params![serde_json::to_string(&receipt)?, op],
            )?;
            record(&tx, session, &turn, "unknown", &msg)?;
        }
        tx.execute_batch("INSERT INTO events(session,turn,kind,body)
          SELECT session,turn,'interrupted','上次任务中断。请核对已提交的回执和工作区。' FROM turns WHERE active=1;
          UPDATE turns SET active=0 WHERE active=1;")?;
        tx.commit()?;
        let (tx, mut rx) = mpsc::channel::<Work>(128);
        thread::Builder::new()
            .name("cordiact-store".into())
            .spawn(move || {
                while let Some(work) = rx.blocking_recv() {
                    work(&mut db);
                }
            })?;
        Ok(Self(tx))
    }

    async fn run<R: Send + 'static>(
        &self,
        f: impl FnOnce(&mut Connection) -> Result<R> + Send + 'static,
    ) -> Result<R> {
        let (tx, rx) = oneshot::channel();
        self.0
            .send(Box::new(move |db| {
                let _ = tx.send(f(db));
            }))
            .await
            .map_err(|_| anyhow::anyhow!("会话库已停止"))?;
        rx.await.context("数据库任务中止")?
    }
    pub async fn load(
        &self,
        project: String,
        name: String,
        initial: Config,
    ) -> Result<(Store, Config)> {
        let identity = project.clone();
        let (session, config) = self
            .run(move |db| {
                db.execute(
                    "INSERT OR IGNORE INTO sessions(project,name,config) VALUES(?,?,?)",
                    params![identity, name, serde_json::to_string(&initial)?],
                )?;
                let (session, s): (i64, String) = db.query_row(
                    "SELECT id,config FROM sessions WHERE project=? AND name=?",
                    params![identity, name],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )?;
                Ok((session, serde_json::from_str(&s)?))
            })
            .await?;
        Ok((
            Store {
                db: self.clone(),
                session,
                project,
            },
            config,
        ))
    }
}

impl Store {
    pub async fn revise_plan(&self, config: &Config) -> Result<()> {
        let session = self.session;
        let value = serde_json::to_string(config)?;
        let plan = config.plan.clone();
        self.db
            .run(move |db| {
                let tx = db.transaction()?;
                ensure!(
                    tx.execute(
                        "UPDATE sessions SET config=? WHERE id=?",
                        params![value, session]
                    )? == 1,
                    "会话不存在"
                );
                let message = if plan.text.is_empty() {
                    format!("已清空计划 · 第 {} 版", plan.revision)
                } else {
                    format!("已保存计划 · 第 {} 版\n{}", plan.revision, plan.text)
                };
                record(&tx, session, &id(), "plan", &message)?;
                tx.commit()?;
                Ok(())
            })
            .await
    }
    pub async fn configure(&self, config: &Config) -> Result<()> {
        let s = self.session;
        let value = serde_json::to_string(config)?;
        self.db
            .run(move |db| {
                db.execute("UPDATE sessions SET config=? WHERE id=?", params![value, s])?;
                Ok(())
            })
            .await
    }
    pub async fn sessions(&self) -> Result<Vec<String>> {
        let project = self.project.clone();
        self.db
            .run(move |db| {
                let mut stmt = db.prepare(
                    "SELECT name FROM sessions WHERE project=? ORDER BY id DESC LIMIT 128",
                )?;
                Ok(stmt
                    .query_map([project], |r| r.get(0))?
                    .collect::<rusqlite::Result<_>>()?)
            })
            .await
    }
    pub async fn submitted(&self, key: String, fingerprint: String) -> Result<Option<String>> {
        let s = self.session;
        self.db
            .run(move |db| {
                let prev: Option<(String, String)> = db
                    .query_row(
                        "SELECT turn,fingerprint FROM turns WHERE session=? AND submit=?",
                        params![s, key],
                        |r| Ok((r.get(0)?, r.get(1)?)),
                    )
                    .optional()?;
                if let Some((turn, hash)) = prev {
                    ensure!(hash == fingerprint, "提交 ID 冲突");
                    return Ok(Some(turn));
                }
                Ok(None)
            })
            .await
    }
    pub async fn begin(&self, key: String, fingerprint: String, prompt: String) -> Result<String> {
        let s = self.session;
        self.db
            .run(move |db| {
                let turn = id();
                let tx = db.transaction()?;
                tx.execute(
                    "INSERT INTO turns(turn,session,submit,fingerprint,active) VALUES (?,?,?,?,1)",
                    params![turn, s, key, fingerprint],
                )?;
                record(&tx, s, &turn, "user", &prompt)?;
                tx.commit()?;
                Ok(turn)
            })
            .await
    }
    pub async fn event(&self, turn: &str, kind: &str, text: &str) -> Result<()> {
        let (s, t, k, v) = (
            self.session,
            turn.to_string(),
            kind.to_string(),
            text.to_string(),
        );
        self.db.run(move |db| record(db, s, &t, &k, &v)).await
    }
    pub async fn finish(
        &self,
        turn: &str,
        kind: &str,
        text: String,
        route: &str,
        notes: Option<memory::Effect>,
    ) -> Result<Option<memory::Job>> {
        let store = self.clone();
        let (s, t, k) = (self.session, turn.to_string(), kind.to_string());
        let route = route.to_string();
        self.db
            .run(move |db| {
                let tx = db.transaction()?;
                let job=if k=="assistant" && let Some(notes)=notes {
                    store.apply_memory(&tx,&route,&t,&text,notes)?
                }else{None};
                record(&tx, s, &t, &k, &text)?;
                ensure!(
                    tx.execute(
                        "UPDATE turns SET active=0 WHERE session=? AND turn=? AND active=1",
                        params![s, t]
                    )? == 1,
                    "回合已结束"
                );
                // A direct slash action (including /read, /run and /phone)
                // remains local unless it actually invoked a model. Aborted,
                // failed and legacy turns have no automatic sharing grant.
                if k=="assistant" && !route.is_empty() {
                    tx.execute("INSERT INTO model_turns(turn,session,route) SELECT ?,?,?
                        WHERE EXISTS(SELECT 1 FROM operations WHERE turn=? AND op_key GLOB 'model:*' AND receipt IS NOT NULL)",
                        params![t,s,route,t])?;
                }
                tx.commit()?;
                Ok(job)
            })
            .await
    }
    pub async fn events(&self, before: Option<i64>) -> Result<Vec<Event>> {
        Ok(self.event_page(before).await?.0)
    }

    /// Read the session boundary using the (session, seq) index. The scalar
    /// subquery runs once, independent of the page's row and byte limits.
    pub async fn event_page(&self, before: Option<i64>) -> Result<(Vec<Event>, Option<String>)> {
        let s = self.session;
        self.db
            .run(move |db| {
                let mut stmt = db.prepare(
                    "SELECT seq,kind,turn,body,time,(SELECT MIN(seq) FROM events WHERE session=?1)
                     FROM events WHERE session=?1 AND seq<?2 ORDER BY seq DESC LIMIT 100",
                )?;
                let mut rows = stmt.query(params![s, before.unwrap_or(i64::MAX)])?;
                let mut events = vec![];
                let mut bytes = 0;
                let mut first_seq = None;
                while let Some(row) = rows.next()? {
                    if first_seq.is_none() {
                        first_seq = Some(row.get::<_, i64>(5)?.to_string());
                    }
                    let event = Event {
                        seq: row.get::<_, i64>(0)?.to_string(),
                        kind: row.get(1)?,
                        turn: row.get(2)?,
                        text: row.get(3)?,
                        time: row.get(4)?,
                    };
                    bytes += serde_json::to_vec(&event)?.len();
                    if bytes > 220 * 1024 && !events.is_empty() {
                        break;
                    }
                    events.push(event);
                }
                events.reverse();
                Ok((events, first_seq))
            })
            .await
    }
    pub async fn history(&self, route: &str) -> Result<Vec<Value>> {
        if route.is_empty() {
            return Ok(vec![]);
        }
        let (s, route) = (self.session, route.to_owned());
        self.db
            .run(move |db| {
                let mut stmt = db.prepare(
                    "SELECT u.body,a.body FROM model_turns m
                 JOIN events u ON u.turn=m.turn AND u.kind='user'
                 JOIN events a ON a.turn=m.turn AND a.kind='assistant'
                 WHERE m.session=? AND m.route=? ORDER BY a.seq DESC LIMIT 16",
                )?;
                let mut history = Vec::new();
                let mut remaining = 48 * 1024;
                for row in stmt.query_map(params![s, route], |r| {
                    Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
                })? {
                    let (user, assistant) = row?;
                    let bytes = user.len() + assistant.len();
                    if bytes > remaining {
                        break;
                    }
                    remaining -= bytes;
                    history.push(json!({"role":"assistant","content":assistant}));
                    history.push(json!({"role":"user","content":user}));
                }
                history.reverse();
                Ok(history)
            })
            .await
    }
    pub async fn lookup(
        &self,
        turn: &str,
        key: &str,
        fingerprint: &str,
    ) -> Result<Option<Receipt>> {
        let (t, k, hash) = (turn.to_string(), key.to_string(), fingerprint.to_string());
        self.db
            .run(move |db| {
                let saved: Option<(String, String, Option<String>)> = db
                    .query_row(
                        "SELECT id,fingerprint,receipt FROM operations WHERE turn=? AND op_key=?",
                        params![t, k],
                        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                    )
                    .optional()?;
                if let Some((id, prev, receipt)) = saved {
                    ensure!(prev == hash, "操作键与原内容冲突，禁止重试");
                    return Ok(Some(match receipt {
                        Some(v) => serde_json::from_str(&v)?,
                        None => Receipt::error(&id, "unknown", "尚未确认执行结果"),
                    }));
                }
                Ok(None)
            })
            .await
    }
    pub async fn intent(
        &self,
        turn: &str,
        key: &str,
        hash: &str,
        op: &str,
        label: &str,
    ) -> Result<()> {
        let (s, t, k, h, id, label) = (
            self.session,
            turn.to_string(),
            key.to_string(),
            hash.to_string(),
            op.to_string(),
            label.to_string(),
        );
        self.db
            .run(move |db| {
                let tx = db.transaction()?;
                tx.execute(
                    "INSERT INTO operations(id,turn,op_key,fingerprint,label) VALUES (?,?,?,?,?)",
                    params![id, t, k, h, label],
                )?;
                record(&tx, s, &t, "started", &format!("{label} · {id}"))?;
                tx.commit()?;
                Ok(())
            })
            .await
    }
    pub async fn checkpoints(&self) -> Result<Value> {
        let session = self.session;
        self.db
            .run(move |db| {
                let mut q = db.prepare(
                    "SELECT operation,path,previous IS NOT NULL,revision
                FROM checkpoints WHERE session=? ORDER BY seq DESC LIMIT 24",
                )?;
                let items = q
                    .query_map([session], |row| {
                        Ok(json!({
                            "id":row.get::<_,String>(0)?,
                            "path":row.get::<_,String>(1)?,
                            "can_restore":row.get::<_,bool>(2)?,
                            "revision":row.get::<_,String>(3)?,
                        }))
                    })?
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                Ok(json!({"checkpoints":items}))
            })
            .await
    }
    pub async fn checkpoint(&self, prefix: &str) -> Result<Checkpoint> {
        ensure!(
            (12..=32).contains(&prefix.len()) && prefix.bytes().all(|b| b.is_ascii_hexdigit()),
            "请指定 12 至 32 位变更编号"
        );
        let session = self.session;
        let prefix = prefix.to_lowercase();
        self.db
            .run(move |db| {
                let mut q = db.prepare(
                    "SELECT path,previous,revision,diff FROM checkpoints
                WHERE session=? AND substr(operation,1,length(?))=? LIMIT 2",
                )?;
                let mut matches = q.query_map(params![session, prefix, prefix], |row| {
                    Ok(Checkpoint {
                        path: row.get(0)?,
                        previous: row.get(1)?,
                        revision: row.get(2)?,
                        diff: row.get(3)?,
                    })
                })?;
                let found = matches
                    .next()
                    .context("本会话没有此变更，或已超出保留范围")??;
                ensure!(matches.next().is_none(), "编号不唯一，请使用完整变更编号");
                Ok(found)
            })
            .await
    }
    pub async fn settle(
        &self,
        turn: &str,
        receipt: &Receipt,
        summary: String,
        checkpoint: Option<Checkpoint>,
    ) -> Result<()> {
        let (s, t, r) = (self.session, turn.to_string(), receipt.clone());
        self.db
            .run(move |db| {
                let tx = db.transaction()?;
                ensure!(
                    tx.execute(
                        "UPDATE operations SET receipt=? WHERE id=? AND turn=? AND receipt IS NULL",
                        params![serde_json::to_string(&r)?, r.id, t]
                    )? == 1,
                    "操作未登记或已结清"
                );
                if r.status=="ok" && let Some(c)=checkpoint {
                    ensure!(r.value["revision"]==c.revision && r.value["path"]==c.path,
                        "文件回执与检查点不一致");
                    tx.execute("INSERT INTO checkpoints(session,operation,path,previous,revision,diff) VALUES(?,?,?,?,?,?)",
                        params![s,r.id,c.path,c.previous,c.revision,c.diff])?;
                    tx.execute("DELETE FROM checkpoints WHERE session=? AND seq NOT IN
                      (SELECT seq FROM checkpoints WHERE session=? ORDER BY seq DESC LIMIT 24)",params![s,s])?;
                }
                record(
                    &tx,
                    s,
                    &t,
                    &r.status,
                    format!("{summary} · {}\n{}", r.id, r.error.as_deref().unwrap_or(""))
                        .trim_end(),
                )?;
                tx.commit()?;
                Ok(())
            })
            .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn paging_is_session_local_and_honors_both_limits() -> Result<()> {
        let db = Database::open(Path::new(":memory:"), true)?;
        let (other, _) = db
            .load("p".into(), "other".into(), Config::default())
            .await?;
        other
            .begin("id".into(), "hash".into(), "first".into())
            .await?;
        let (s, _) = db
            .load("p".into(), "main".into(), Config::default())
            .await?;
        let mut view = cordiact_protocol::View::default();
        (view.events, view.first_event_seq) = s.event_page(None).await?;
        assert_eq!(view.earlier_cursor(&view.events), None);
        let turn = s.begin("id".into(), "hash".into(), "second".into()).await?;
        (view.events, view.first_event_seq) = s.event_page(None).await?;
        assert_ne!(view.events[0].seq, "1");
        assert_eq!(view.earlier_cursor(&view.events), None);
        for _ in 1..100 {
            s.event(&turn, "progress", "step").await?;
        }
        (view.events, view.first_event_seq) = s.event_page(None).await?;
        assert_eq!(view.earlier_cursor(&view.events), None);
        s.event(&turn, "progress", "last").await?;
        (view.events, view.first_event_seq) = s.event_page(None).await?;
        assert_eq!(view.events.len(), 100);
        let before = view.earlier_cursor(&view.events).unwrap().parse()?;
        let rest = s.events(Some(before)).await?;
        assert_eq!(rest.len(), 1);
        assert_eq!(rest[0].text, "second");
        assert_eq!(view.earlier_cursor(&rest), None);
        for _ in 0..2 {
            s.event(&turn, "progress", &"x".repeat(115 * 1024)).await?;
        }
        (view.events, view.first_event_seq) = s.event_page(None).await?;
        assert!(view.earlier_cursor(&view.events).is_some());
        assert_eq!(view.events.len(), 1);
        Ok(())
    }

    #[tokio::test]
    async fn uncertain_effect_is_not_replayed() -> Result<()> {
        let temp = tempfile::tempdir()?;
        let file = temp.path().join("state.db");
        for memory in [true, false] {
            let db = Database::open(&file, memory)?;
            let (s, _) = db.load("p".into(), "s".into(), Config::default()).await?;
            let t = s.begin("id".into(), "hash".into(), "task".into()).await?;
            assert_eq!(
                s.submitted("id".into(), "hash".into()).await?,
                Some(t.clone())
            );
            assert!(s.submitted("id".into(), "other".into()).await.is_err());
            s.intent(&t, "tool", "hash", "op", "command").await?;
            assert!(s.lookup(&t, "tool", "other").await.is_err());
            drop(s);
            drop(db);
            if memory {
                continue;
            }
            let db = Database::open(&file, false)?;
            let (s, _) = db.load("p".into(), "s".into(), Config::default()).await?;
            assert_eq!(
                s.lookup(&t, "tool", "hash").await?.unwrap().status,
                "unknown"
            );
            let events = s.events(None).await?;
            assert_eq!(events.last().unwrap().kind, "interrupted");
            assert_eq!(events.iter().filter(|e| e.kind == "started").count(), 1);
        }
        Ok(())
    }
}
