//! The worker ranks notes and proposes new ones. Only native user input can
//! change policy or approve, edit, pin or delete a note. Management operations
//! never put the argument or the resulting page in the event log.
use super::{Store, record};
use crate::io;
use anyhow::{Context, Result, bail, ensure};
use cordiact_protocol::{MemoryStatus, visible};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;

pub const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS memory_policy (
    project TEXT NOT NULL, route TEXT NOT NULL, enabled INTEGER NOT NULL, learn TEXT NOT NULL,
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
    origin TEXT NOT NULL, pending INTEGER NOT NULL, pinned INTEGER NOT NULL,
    changed INTEGER NOT NULL DEFAULT (unixepoch()), hits INTEGER NOT NULL DEFAULT 0,
    used INTEGER NOT NULL DEFAULT 0, UNIQUE(project, route, digest)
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
}

pub use cordiact_protocol::MemoryNote as Note;

#[derive(Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Effect {
    pub recall: Vec<i64>,
    pub learn: Vec<String>,
    pub proposals: Vec<String>,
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
    fn policy(&self, db: &Connection, route: &str) -> Result<MemoryStatus> {
        Ok(db.query_row(
            "SELECT COALESCE(p.enabled,0), COALESCE(p.learn,'off'), COALESCE(c.mode,'default'),
             (SELECT count(*) FROM memories WHERE project=?1 AND route=?2 AND pending=0),
             (SELECT count(*) FROM memories WHERE project=?1 AND route=?2 AND pending=1)
             FROM (SELECT 1) LEFT JOIN memory_policy p ON p.project=?1 AND p.route=?2
             LEFT JOIN memory_chat c ON c.session=?3 AND c.route=?2",
            params![self.project, route, self.session],
            |r| {
                Ok(MemoryStatus {
                    enabled: r.get(0)?,
                    learn: r.get(1)?,
                    chat: r.get(2)?,
                    saved: r.get::<_, u32>(3)? as usize,
                    pending: r.get::<_, u32>(4)? as usize,
                })
            },
        )?)
    }

    pub async fn memory_status(&self, route: &str) -> Result<MemoryStatus> {
        let (store, route) = (self.clone(), route.to_owned());
        self.db.run(move |db| store.policy(db, &route)).await
    }

    fn notes(&self, db: &Connection, route: &str, active: bool) -> Result<Vec<Note>> {
        let mut q=db.prepare("SELECT m.id,m.body,s.name,m.turn,m.origin,m.pending,m.pinned,m.changed,m.hits,m.used
            FROM memories m JOIN sessions s ON s.id=m.source
            WHERE m.project=? AND m.route=? AND (?=0 OR
              (m.pending=0 AND (m.pinned OR m.origin='manual' OR max(m.changed,m.used)>=unixepoch()-90*86400)))
            ORDER BY m.pending DESC,m.pinned DESC,m.changed DESC,m.id DESC")?;
        Ok(q.query_map(params![self.project, route, active], |r| {
            Ok(Note {
                id: r.get(0)?,
                text: r.get(1)?,
                source: r.get(2)?,
                turn: r.get(3)?,
                origin: r.get(4)?,
                pending: r.get(5)?,
                pinned: r.get(6)?,
                changed: r.get(7)?,
                hits: r.get(8)?,
                used: r.get(9)?,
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
            ensure!(db.execute("UPDATE memories SET body=?,digest=?,origin='manual',pending=0,source=?,turn=?,changed=unixepoch()
                WHERE project=? AND route=? AND id=?",params![text,hash,self.session,turn,self.project,route,id])?==1, "此范围没有该记忆");
            id
        } else {
            let status = self.policy(db, route)?;
            ensure!(
                status.saved + status.pending < LIMIT,
                "已达 64 条上限，请先整理记忆"
            );
            db.execute(
                "INSERT INTO memories(project,route,body,digest,source,turn,origin,pending,pinned)
                VALUES (?,?,?,?,?,?,'manual',0,1)",
                params![self.project, route, text, hash, self.session, turn],
            )?;
            db.last_insert_rowid()
        };
        db.execute(
            "DELETE FROM forgotten WHERE project=? AND route=? AND digest=?",
            params![self.project, route, hash],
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
        self.db.run(move |db| {
            let tx=db.transaction()?;
            let (verb,args)=match action.as_str() {
                "memory" | "memories" => parts(&prompt),
                "remember" => ("add",prompt.trim()),
                "forget" => ("forget",prompt.trim()),
                _ => bail!("仅用户记忆动作可管理本地记忆"),
            };
            let mut status=store.policy(&tx,&route)?;
            let mut records=Vec::new();
            let message=match verb {
                "" | "list" | "pending" | "search" | "recall" | "show" => {
                    ensure!(verb!="search" || !args.is_empty(),"用法 /memory search 关键词");
                    let query=if verb=="recall" {String::new()} else {args.to_lowercase()};
                    let id = if verb=="show" {Some(args.parse::<i64>().context("用法 /memory show 编号")?)} else {None};
                    records=store.notes(&tx,&route,false)?.into_iter().filter(|n|
                        (verb!="pending" || n.pending) && id.map_or_else(|| n.text.to_lowercase().contains(&query), |id| n.id == id)
                    ).collect();
                    if records.is_empty() { "没有匹配的记忆。".into() } else { format!("共 {} 条",records.len()) }
                }
                "on" | "off" | "use" | "learn" => {
                    match (verb,args) {
                        ("on","") => {status.enabled=true;status.learn="review".into();}
                        ("off","") => {status.enabled=false;status.learn="off".into();}
                        ("use","on"|"off") => status.enabled=args=="on",
                        ("learn","auto"|"review"|"off") => status.learn=args.into(),
                        _ => bail!("用法 /memory on|off · /memory use on|off · /memory learn off|review|auto"),
                    }
                    tx.execute("INSERT OR REPLACE INTO memory_policy(project,route,enabled,learn) VALUES (?,?,?,?)",
                        params![store.project,route,status.enabled,status.learn])?;
                    "已更新此项目当前推理路线的记忆设置。".into()
                }
                "chat" => {
                    ensure!(matches!(args,"default"|"off"|"read"),"用法 /memory chat default|read|off");
                    tx.execute("INSERT OR REPLACE INTO memory_chat(session,route,mode) VALUES (?,?,?)",params![store.session,route,args])?;
                    "已更新本会话的记忆设置。".into()
                }
                "add" => format!("已保存记忆 #{}。",store.manual(&tx,&route,&turn,args,None)?),
                "edit" => {
                    let (id,text)=parts(args);
                    let n=id.parse().context("用法 /memory edit 编号 内容")?;
                    store.manual(&tx,&route,&turn,text,Some(n))?;
                    format!("已修订记忆 #{n}。")
                }
                "accept" | "pin" | "unpin" | "forget" | "reject" => {
                    let n=args.parse::<i64>().context("请指定一个记忆编号")?;
                    let (sql,msg)=match verb {
                        "pin" => ("UPDATE memories SET pinned=1 WHERE project=? AND route=? AND id=? AND pending=0","已置顶"),
                        "unpin" => ("UPDATE memories SET pinned=0 WHERE project=? AND route=? AND id=? AND pending=0","已取消置顶"),
                        "accept" => ("UPDATE memories SET pending=0,changed=unixepoch() WHERE project=? AND route=? AND id=? AND pending=1","已采纳"),
                        _ => {
                            store.suppress(&tx,&route,Some(n))?;
                            if verb=="reject" {
                                ("DELETE FROM memories WHERE project=? AND route=? AND id=? AND pending=1","已拒绝")
                            } else {
                                ("DELETE FROM memories WHERE project=? AND route=? AND id=?","已遗忘")
                            }
                        },
                    };
                    ensure!(tx.execute(sql,params![store.project,route,n])?==1,"此范围没有符合条件的记忆");
                    format!("{msg}记忆 #{n}。")
                }
                "clear" => {
                    ensure!(args=="--confirm","会删除本项目当前路线的全部记忆和候选。确认请用 /memory clear --confirm");
                    store.suppress(&tx,&route,None)?;
                    let n=tx.execute("DELETE FROM memories WHERE project=? AND route=?", params![store.project,route])?;
                    format!("已清除 {n} 条记忆和候选。会话历史单独保留。")
                }
                "help" => String::new(),
                _ => bail!("没有这项记忆操作。用 /memory help 查看说明"),
            };
            let status=store.policy(&tx,&route)?;
            tx.commit()?;
            Ok(Page{status,records,message})
        }).await
    }

    // Called inside the same transaction that records a successful answer.
    // Nothing can become a memory from a failed, interrupted or denied turn.
    pub(super) fn apply_memory(
        &self,
        db: &Connection,
        route: &str,
        turn: &str,
        effect: Effect,
    ) -> Result<()> {
        let status = self.policy(db, route)?;
        if status.chat == "off" {
            return Ok(());
        }
        if status.enabled {
            let mut ids = vec![];
            for id in effect.recall {
                if db.execute("UPDATE memories SET hits=hits+1,used=unixepoch() WHERE project=? AND route=? AND id=? AND pending=0",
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
        if status.chat != "default"
            || status.learn == "off"
            || status.saved + status.pending >= LIMIT
        {
            return Ok(());
        }
        let unsafe_context: bool=db.query_row("SELECT EXISTS(SELECT 1 FROM operations WHERE turn=? AND
            (label LIKE '%调用本地工具%' OR receipt IS NULL OR json_extract(receipt,'$.status') IN ('unknown','denied')))",
            [turn],|r|r.get(0))?;
        if unsafe_context {
            return Ok(());
        }
        let prompt: String = db.query_row(
            "SELECT body FROM events WHERE turn=? AND kind='user'",
            [turn],
            |r| r.get(0),
        )?;
        if sensitive_prompt(&prompt) {
            return Ok(());
        }
        let input = normalize(&prompt);
        let mut count = status.saved + status.pending;
        for (text, origin) in effect
            .learn
            .into_iter()
            .map(|s| (s, "user"))
            .chain(effect.proposals.into_iter().map(|s| (s, "model")))
        {
            let Ok(text) = clean(&text) else { continue };
            if count >= LIMIT || (origin == "user" && !input.contains(&text)) {
                continue;
            }
            let hash = digest(&text);
            let pending = origin != "user" || status.learn != "auto";
            let added=db.execute("INSERT OR IGNORE INTO memories(project,route,body,digest,source,turn,origin,pending,pinned)
                SELECT ?1,?2,?3,?4,?5,?6,?7,?8,0 WHERE NOT EXISTS
                (SELECT 1 FROM forgotten WHERE project=?1 AND route=?2 AND digest=?4)",
                params![self.project,route,text,hash,self.session,turn,origin,pending])?;
            if added == 1 {
                count += 1;
                let action = if pending {
                    "待审核 · /memory pending"
                } else {
                    "已学习 · /memory"
                };
                record(
                    db,
                    self.session,
                    turn,
                    "memory",
                    &format!("记忆 #{}  {action}", db.last_insert_rowid()),
                )?;
            }
        }
        Ok(())
    }
}

fn sensitive_prompt(s: &str) -> bool {
    s.len() > 4096
        || s.lines()
            .any(|line| !line.trim().is_empty() && clean(line).is_err())
}

impl Page {
    pub fn verify(&self, effect: &Effect) -> Result<()> {
        ensure!(
            effect.recall.len() <= 6 && effect.learn.len() <= 3 && effect.proposals.len() <= 2,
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
