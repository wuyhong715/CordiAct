//! Model-backed automatic memory is opt-in. Only native user input can
//! change policy, edit, pin or delete a note. Management operations never
//! put the argument or the resulting page in the event log.
use super::{Store, record};
mod merge;
use crate::io;
use anyhow::{Context, Result, bail, ensure};
use cordiact_protocol::{MemoryStatus, visible};
pub use merge::{Distilled, Job};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;

pub const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS memory_policy (
    project TEXT NOT NULL, route TEXT NOT NULL, enabled INTEGER NOT NULL, learn TEXT NOT NULL,
    model TEXT NOT NULL DEFAULT 'current', revision INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(project, route)
);
CREATE TABLE IF NOT EXISTS memory_chat (
    session INTEGER NOT NULL REFERENCES sessions(id), route TEXT NOT NULL, mode TEXT NOT NULL,
    PRIMARY KEY(session, route)
);
CREATE TABLE IF NOT EXISTS memories (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    project TEXT NOT NULL, route TEXT NOT NULL, body TEXT NOT NULL, digest TEXT NOT NULL,
    source INTEGER NOT NULL REFERENCES sessions(id), turn TEXT NOT NULL REFERENCES turns(turn),
    origin TEXT NOT NULL, pinned INTEGER NOT NULL,
    changed INTEGER NOT NULL DEFAULT (unixepoch()), hits INTEGER NOT NULL DEFAULT 0,
    used INTEGER NOT NULL DEFAULT 0, UNIQUE(project, route, digest)
);
CREATE TABLE IF NOT EXISTS memory_runs (
    seq INTEGER PRIMARY KEY AUTOINCREMENT, turn TEXT NOT NULL UNIQUE REFERENCES turns(turn),
    project TEXT NOT NULL, route TEXT NOT NULL, session INTEGER NOT NULL REFERENCES sessions(id),
    status TEXT NOT NULL, calls INTEGER NOT NULL DEFAULT 0, updates INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS memory_runs_scope ON memory_runs(project,route,seq);
UPDATE memory_runs SET status='interrupted' WHERE status IN ('queued','extract','merge');
CREATE TABLE IF NOT EXISTS memory_sources (
    note INTEGER NOT NULL REFERENCES memories(id) ON DELETE CASCADE, turn TEXT NOT NULL REFERENCES turns(turn),
    PRIMARY KEY(note,turn)
);
CREATE TABLE IF NOT EXISTS forgotten (
    seq INTEGER PRIMARY KEY AUTOINCREMENT, project TEXT NOT NULL, route TEXT NOT NULL,
    digest TEXT NOT NULL, UNIQUE(project, route, digest)
);";
const LIMIT: usize = 64;
const MAX_BYTES: usize = 768;
pub fn management(action: Option<&str>) -> bool {
    matches!(action, Some("memory" | "memories" | "remember" | "forget"))
}

#[derive(Serialize)]
pub struct Page {
    pub status: MemoryStatus,
    pub records: Vec<Note>,
    pub message: String,
    #[serde(skip)]
    pub changed: bool,
    #[serde(skip)]
    revision: i64,
}

pub use cordiact_protocol::MemoryNote as Note;

#[derive(Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Effect {
    pub recall: Vec<i64>,
    pub learn: Vec<String>,
    pub generate: bool,
    #[serde(skip)]
    pub used_mcp: bool,
    #[serde(skip)]
    revision: i64,
}

fn normalize(text: &str) -> String {
    text.split_whitespace().collect::<Vec<_>>().join(" ")
}
fn digest(text: &str) -> String {
    io::hash(normalize(text).to_lowercase())
}

// This is a backstop, not a credential classifier. Reject even manually
// submitted values if they look sensitive. Never include the value in errors.
fn clean(text: &str) -> Result<String> {
    ensure!(
        text.len() <= MAX_BYTES && visible(text) == text,
        "记忆须为 768 字节以内的普通文字"
    );
    let text = normalize(text);
    ensure!(!text.is_empty(), "记忆内容为空");
    let lower = text.to_lowercase();
    let compact = lower.replace([' ', '-', '_'], "");
    let marker = [
        "password",
        "passwd",
        "passphrase",
        "apikey",
        "secret",
        "credential",
        "privatekey",
        "authorization",
        "bearer",
        "accesskey",
        "accesstoken",
        "refreshtoken",
        "idtoken",
        "token=",
        "token:",
        "cookie",
        "sshkey",
        "密钥",
        "密码",
        "令牌",
        "口令",
        "验证码",
    ]
    .iter()
    .any(|word| compact.contains(word))
        || [
            "sk-",
            "ghp_",
            "gho_",
            "github_pat_",
            "xoxb-",
            "xoxp-",
            "akia",
            "-----begin",
            "://",
        ]
        .iter()
        .any(|word| lower.contains(word))
        || text
            .split(|c: char| !(c.is_ascii_alphanumeric() || "+/=_-".contains(c)))
            .any(|word| word.len() >= 32);
    ensure!(
        !marker,
        "疑似包含敏感内容，未保存。请移除密钥、凭据或长标识符"
    );
    Ok(text)
}

fn parts(s: &str) -> (&str, &str) {
    s.trim()
        .split_once(char::is_whitespace)
        .map_or((s.trim(), ""), |(a, b)| (a, b.trim()))
}

impl Store {
    fn memory_revision(&self, db: &Connection, route: &str) -> Result<i64> {
        Ok(db
            .query_row(
                "SELECT revision FROM memory_policy WHERE project=? AND route=?",
                params![self.project, route],
                |r| r.get(0),
            )
            .optional()?
            .unwrap_or_default())
    }

    fn policy(&self, db: &Connection, route: &str) -> Result<MemoryStatus> {
        Ok(db.query_row(
            "SELECT COALESCE(p.enabled,0), COALESCE(p.learn,'off'), COALESCE(c.mode,'default'),
             (SELECT count(*) FROM memories WHERE project=?1 AND route=?2),
             COALESCE(p.model,'current'),
             (SELECT count(*) FROM memory_runs WHERE project=?1 AND route=?2 AND status IN ('queued','extract','merge')),
             COALESCE(r.status,''), COALESCE(r.calls,0),COALESCE(r.updates,0)
             FROM (SELECT 1) LEFT JOIN memory_policy p ON p.project=?1 AND p.route=?2
             LEFT JOIN memory_chat c ON c.session=?3 AND c.route=?2
             LEFT JOIN memory_runs r ON r.seq=(SELECT max(seq) FROM memory_runs WHERE project=?1 AND route=?2)",
             params![self.project,route,self.session],
             |r|Ok(MemoryStatus{enabled:r.get(0)?,learn:r.get(1)?,chat:r.get(2)?,saved:r.get::<_,u32>(3)? as usize,
               model:r.get(4)?,running:r.get::<_,u32>(5)? as usize,last:r.get(6)?,calls:r.get(7)?,updates:r.get(8)?})
        )?)
    }

    pub async fn memory_status(&self, route: &str) -> Result<MemoryStatus> {
        let (store, route) = (self.clone(), route.to_owned());
        self.db.run(move |db| store.policy(db, &route)).await
    }

    fn notes(&self, db: &Connection, route: &str, active: bool) -> Result<Vec<Note>> {
        let mut q=db.prepare("SELECT m.id,m.body,s.name,m.turn,m.origin,m.pinned,m.changed,m.hits,m.used,
                 (SELECT group_concat(turn,',') FROM (SELECT turn FROM memory_sources WHERE note=m.id ORDER BY rowid DESC LIMIT 8))
            FROM memories m JOIN sessions s ON s.id=m.source
            WHERE m.project=? AND m.route=? AND (?=0 OR
              (m.origin!='legacy' AND (m.pinned OR m.origin='manual' OR max(m.changed,m.used)>=unixepoch()-90*86400)))
            ORDER BY m.pinned DESC,m.changed DESC,m.id DESC")?;
        Ok(q.query_map(params![self.project, route, active], |r| {
            Ok(Note {
                id: r.get(0)?,
                text: r.get(1)?,
                source: r.get(2)?,
                turn: r.get(3)?,
                origin: r.get(4)?,
                pinned: r.get(5)?,
                changed: r.get(6)?,
                hits: r.get(7)?,
                used: r.get(8)?,
                sources: r
                    .get::<_, Option<String>>(9)?
                    .map(|v| v.split(',').map(str::to_owned).collect())
                    .unwrap_or_default(),
            })
        })?
        .collect::<rusqlite::Result<_>>()?)
    }

    pub async fn memory_context(&self, route: &str) -> Result<Option<Page>> {
        let (store, route) = (self.clone(), route.to_string());
        self.db
            .run(move |db| {
                let status = store.policy(db, &route)?;
                if status.chat == "off"
                    || (!status.enabled && (status.learn == "off" || status.chat == "read"))
                {
                    return Ok(None);
                }
                let records = if status.enabled {
                    store.notes(db, &route, true)?
                } else {
                    vec![]
                };
                Ok(Some(Page {
                    status,
                    records,
                    message: String::new(),
                    changed: false,
                    revision: store.memory_revision(db, &route)?,
                }))
            })
            .await
    }

    fn suppress(&self, db: &Connection, route: &str, id: Option<i64>) -> Result<()> {
        db.execute("INSERT OR REPLACE INTO forgotten(project,route,digest)
            SELECT project,route,digest FROM memories WHERE project=? AND route=? AND (? IS NULL OR id=?)",
            params![self.project, route, id, id])?;
        db.execute(
            "DELETE FROM forgotten WHERE project=?1 AND route=?2 AND seq NOT IN
            (SELECT seq FROM forgotten WHERE project=?1 AND route=?2 ORDER BY seq DESC LIMIT 256)",
            params![self.project, route],
        )?;
        Ok(())
    }

    fn manual(
        &self,
        db: &Connection,
        route: &str,
        turn: &str,
        text: &str,
        edit: Option<i64>,
    ) -> Result<i64> {
        let text = clean(text)?;
        let hash = digest(&text);
        let known: Option<i64> = db
            .query_row(
                "SELECT id FROM memories WHERE project=? AND route=? AND digest=?",
                params![self.project, route, hash],
                |r| r.get(0),
            )
            .optional()?;
        let number = if let Some(id) = edit.or(known) {
            ensure!(known.is_none_or(|other| other == id), "已有相同记忆");
            self.suppress(db, route, Some(id))?;
            ensure!(db.execute("UPDATE memories SET body=?,digest=?,origin='manual',source=?,turn=?,changed=unixepoch()
                WHERE project=? AND route=? AND id=?",params![text,hash,self.session,turn,self.project,route,id])?==1, "此范围没有该记忆");
            id
        } else {
            let status = self.policy(db, route)?;
            ensure!(status.saved < LIMIT, "已达 64 条上限，请先整理记忆");
            db.execute(
                "INSERT INTO memories(project,route,body,digest,source,turn,origin,pinned)
                VALUES (?,?,?,?,?,?,'manual',1)",
                params![self.project, route, text, hash, self.session, turn],
            )?;
            db.last_insert_rowid()
        };
        db.execute(
            "DELETE FROM forgotten WHERE project=? AND route=? AND digest=?",
            params![self.project, route, hash],
        )?;
        db.execute("DELETE FROM memory_sources WHERE note=?", [number])?;
        db.execute(
            "INSERT INTO memory_sources(note,turn) VALUES(?,?)",
            params![number, turn],
        )?;
        Ok(number)
    }

    pub async fn manage_memory(
        &self,
        route: &str,
        turn: &str,
        action: &str,
        prompt: &str,
    ) -> Result<Page> {
        let (store, route, turn, action, prompt) = (
            self.clone(),
            route.to_string(),
            turn.to_string(),
            action.to_string(),
            prompt.to_owned(),
        );
        self.db
            .run(move |db| store.manage(db, &route, &turn, &action, &prompt))
            .await
    }

    fn manage(
        &self,
        db: &mut Connection,
        route: &str,
        turn: &str,
        action: &str,
        prompt: &str,
    ) -> Result<Page> {
        let tx = db.transaction()?;
        let (verb, args) = match action {
            "memory" | "memories" => parts(prompt),
            "remember" => ("add", prompt.trim()),
            "forget" => ("forget", prompt.trim()),
            _ => bail!("仅用户记忆动作可管理本地记忆"),
        };
        let mut status = self.policy(&tx, route)?;
        let mut records = Vec::new();
        let changed = !matches!(
            verb,
            "" | "list" | "search" | "recall" | "show" | "help" | "status"
        );
        let message = match verb {
            "" | "list" | "search" | "recall" | "show" => {
                ensure!(
                    verb != "search" || !args.is_empty(),
                    "用法 /memory search 关键词"
                );
                let query = if verb == "recall" {
                    String::new()
                } else {
                    args.to_lowercase()
                };
                let id = if verb == "show" {
                    Some(args.parse::<i64>().context("用法 /memory show 编号")?)
                } else {
                    None
                };
                records = self
                    .notes(&tx, route, verb == "recall")?
                    .into_iter()
                    .filter(|n| {
                        id.map_or_else(|| n.text.to_lowercase().contains(&query), |id| n.id == id)
                    })
                    .collect();
                if records.is_empty() {
                    "没有匹配的记忆。".into()
                } else {
                    format!("共 {} 条", records.len())
                }
            }
            "on" | "off" | "use" | "learn" | "model" => {
                match (verb, args) {
                    ("on", "") => {
                        status.enabled = true;
                        status.learn = "auto".into();
                    }
                    ("off", "") => {
                        status.enabled = false;
                        status.learn = "off".into();
                    }
                    ("use", "on" | "off") => status.enabled = args == "on",
                    ("learn", "auto" | "on") => status.learn = "auto".into(),
                    ("learn", "off") => status.learn = "off".into(),
                    ("model", name)
                        if !name.is_empty()
                            && name.len() <= 160
                            && !name.chars().any(char::is_whitespace)
                            && visible(name) == name =>
                    {
                        ensure!(
                            !route.is_empty() || matches!(name, "local" | "current"),
                            "离线时只能用本地提取。请先选择推理路线"
                        );
                        status.model = name.into();
                    }
                    _ => bail!(
                        "用法 /memory on|off · /memory use on|off · /memory learn on|off · /memory model current|local|模型名"
                    ),
                }
                tx.execute("INSERT INTO memory_policy(project,route,enabled,learn,model) VALUES (?,?,?,?,?)
                        ON CONFLICT(project,route) DO UPDATE SET enabled=excluded.enabled, learn=excluded.learn, model=excluded.model",
                        params![self.project,route,status.enabled,status.learn,status.model])?;
                "已更新此项目当前推理路线的记忆设置。".into()
            }
            "chat" => {
                ensure!(
                    matches!(args, "default" | "off" | "read"),
                    "用法 /memory chat default|read|off"
                );
                tx.execute(
                    "INSERT OR REPLACE INTO memory_chat(session,route,mode) VALUES (?,?,?)",
                    params![self.session, route, args],
                )?;
                "已更新本会话的记忆设置。".into()
            }
            "add" => format!(
                "已保存记忆 #{}。",
                self.manual(&tx, route, turn, args, None)?
            ),
            "edit" => {
                let (id, text) = parts(args);
                let n = id.parse().context("用法 /memory edit 编号 内容")?;
                self.manual(&tx, route, turn, text, Some(n))?;
                format!("已修订记忆 #{n}。")
            }
            "pin" | "unpin" | "forget" => {
                let n = args.parse::<i64>().context("请指定一个记忆编号")?;
                let (sql, msg) = match verb {
                    "pin" => (
                        "UPDATE memories SET pinned=1 WHERE project=? AND route=? AND id=? AND origin!='legacy'",
                        "已置顶",
                    ),
                    "unpin" => (
                        "UPDATE memories SET pinned=0 WHERE project=? AND route=? AND id=? AND origin!='legacy'",
                        "已取消置顶",
                    ),
                    _ => {
                        self.suppress(&tx, route, Some(n))?;
                        (
                            "DELETE FROM memories WHERE project=? AND route=? AND id=?",
                            "已遗忘",
                        )
                    }
                };
                ensure!(
                    tx.execute(sql, params![self.project, route, n])? == 1,
                    "此范围没有符合条件的记忆"
                );
                format!("{msg}记忆 #{n}。")
            }
            "clear" => {
                ensure!(
                    args == "--confirm",
                    "会删除本项目当前路线的全部记忆。确认请用 /memory clear --confirm"
                );
                self.suppress(&tx, route, None)?;
                let n = tx.execute(
                    "DELETE FROM memories WHERE project=? AND route=?",
                    params![self.project, route],
                )?;
                format!("已清除 {n} 条记忆。会话历史单独保留。")
            }
            "status" | "help" => String::new(),
            _ => bail!("没有这项记忆操作。用 /memory help 查看说明"),
        };
        if changed {
            // Invalidate both foreground turns with a stale snapshot and
            // queued jobs, even when cancellation crosses a response.
            if verb != "chat" {
                tx.execute(
                    "UPDATE memory_policy SET revision=revision+1 WHERE project=? AND route=?",
                    params![self.project, route],
                )?;
            }
            tx.execute(
                "UPDATE memory_runs SET status='cancelled' WHERE project=? AND route=?
                 AND status IN ('queued','extract','merge') AND (?!='chat' OR session=?)",
                params![self.project, route, verb, self.session],
            )?;
        }
        let status = self.policy(&tx, route)?;
        tx.commit()?;
        Ok(Page {
            status,
            records,
            message,
            changed,
            revision: 0,
        })
    }

    pub(super) fn apply_memory(
        &self,
        db: &Connection,
        route: &str,
        turn: &str,
        answer: &str,
        effect: Effect,
    ) -> Result<Option<Job>> {
        let status = self.policy(db, route)?;
        if status.chat == "off" || self.memory_revision(db, route)? != effect.revision {
            return Ok(None);
        }
        if status.enabled {
            let mut ids = vec![];
            for id in effect.recall {
                if db.execute("UPDATE memories SET hits=hits+1,used=unixepoch() WHERE project=? AND route=? AND id=? AND origin!='legacy'",
                    params![self.project,route,id])?==1 {ids.push(format!("#{id}"))}
            }
            if !ids.is_empty() {
                record(
                    db,
                    self.session,
                    turn,
                    "memory",
                    &format!("本轮参考  {}", ids.join(" · ")),
                )?;
            }
        }
        if !effect.generate || status.chat != "default" || status.learn != "auto" {
            return Ok(None);
        }
        let (unsafe_context,modeled):(bool,bool)=db.query_row("SELECT EXISTS(SELECT 1 FROM operations WHERE turn=?1 AND
            (receipt IS NULL OR json_extract(receipt,'$.status') IN ('unknown','denied'))),
            EXISTS(SELECT 1 FROM operations WHERE turn=?1 AND op_key GLOB 'model:*' AND json_extract(receipt,'$.status')='ok')",
            [turn],|r|Ok((r.get(0)?,r.get(1)?)))?;
        let user: String = db.query_row(
            "SELECT body FROM events WHERE turn=? AND kind='user'",
            [turn],
            |r| r.get(0),
        )?;
        let skip = effect.used_mcp || unsafe_context || sensitive_prompt(&user);
        let online = modeled && !route.is_empty() && status.model != "local" && status.running < 8;
        let method = if skip {
            "excluded"
        } else if online {
            "queued"
        } else {
            "local"
        };
        db.execute(
            "INSERT INTO memory_runs(turn,project,route,session,status) VALUES(?,?,?,?,?)",
            params![turn, self.project, route, self.session, method],
        )?;
        db.execute("DELETE FROM memory_runs WHERE project=?1 AND route=?2 AND status NOT IN ('queued','extract','merge')
             AND seq NOT IN (SELECT seq FROM memory_runs WHERE project=?1 AND route=?2 ORDER BY seq DESC LIMIT 64)",
             params![self.project,route])?;
        if skip {
            return Ok(None);
        }
        let input = normalize(&user);
        let fallback = effect
            .learn
            .into_iter()
            .filter_map(|line| clean(&line).ok())
            .filter(|line| input.contains(line))
            .collect();
        let answer = if modeled {
            excerpt(answer)
        } else {
            String::new()
        };
        let job = Job {
            turn: turn.into(),
            user,
            answer,
            model: status.model,
            fallback,
            route: route.into(),
        };
        if online {
            return Ok(Some(job));
        }
        let updates = self.learn_local(db, &job)?;
        db.execute(
            "UPDATE memory_runs SET updates=? WHERE turn=?",
            params![updates, turn],
        )?;
        if updates > 0 {
            record(
                db,
                self.session,
                turn,
                "memory",
                &format!("已自动记住 {updates} 条 · 本地提取"),
            )?;
        }
        Ok(None)
    }
}

fn excerpt(answer: &str) -> String {
    let mut body = String::new();
    for line in answer.lines().take(120) {
        if let Ok(line) = clean(line) {
            if body.len() + line.len() + 1 > 8192 {
                break;
            }
            body.push_str(&line);
            body.push('\n');
        }
    }
    body
}
pub(crate) fn sensitive_prompt(s: &str) -> bool {
    s.len() > 4096
        || s.lines()
            .any(|line| !line.trim().is_empty() && clean(line).is_err())
}

impl Page {
    pub fn verify(&self, effect: &mut Effect) -> Result<()> {
        effect.revision = self.revision;
        effect.generate &= self.status.learn == "auto" && self.status.chat == "default";
        ensure!(
            effect.recall.len() <= 6 && effect.learn.len() <= 3,
            "记忆选择超出上限"
        );
        let mut bytes = 0;
        let mut unique = HashSet::new();
        for id in &effect.recall {
            let note = self
                .records
                .iter()
                .find(|n| n.id == *id)
                .context("记忆不可用")?;
            bytes += note.text.len();
            ensure!(unique.insert(id) && bytes <= 3072, "记忆重复或过长");
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn clear_in_another_chat_invalidates_a_turn_that_has_not_finished() -> Result<()> {
        use crate::store::{Config, Database};
        let db = Database::open(std::path::Path::new(":memory:"), true)?;
        let (first, _) = db
            .load("project".into(), "first".into(), Config::default())
            .await?;
        let (second, _) = db
            .load("project".into(), "second".into(), Config::default())
            .await?;
        let t = first
            .begin("on".into(), "on".into(), "/memory".into())
            .await?;
        first.manage_memory("", &t, "memory", "on").await?;
        first.finish(&t, "assistant", "ok".into(), "", None).await?;
        let text = "我偏好简体中文";
        let turn = first.begin("ask".into(), "ask".into(), text.into()).await?;
        let page = first.memory_context("").await?.unwrap();
        let clear = second
            .begin("clear".into(), "clear".into(), "/memory".into())
            .await?;
        second
            .manage_memory("", &clear, "memory", "clear --confirm")
            .await?;
        second
            .finish(&clear, "assistant", "ok".into(), "", None)
            .await?;
        let mut effect = Effect {
            generate: true,
            learn: vec![text.into()],
            ..Effect::default()
        };
        page.verify(&mut effect)?;
        first
            .finish(&turn, "assistant", "ok".into(), "", Some(effect))
            .await?;
        let policy = first.memory_status("").await?;
        assert_eq!(policy.saved, 0);
        assert_eq!(policy.last, "");
        Ok(())
    }
    #[test]
    fn obvious_secrets_stay_out() {
        for s in [
            "password = a",
            "API_KEY: redacted",
            "请记住我的密钥",
            "Bearer nope",
            "ghp_dummy",
            "sk-xxx",
            "https://sample.invalid/",
        ] {
            assert!(clean(s).is_err());
        }
        assert_eq!(clean("保留   中文 输出").unwrap(), "保留 中文 输出");
    }
}
