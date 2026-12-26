//! One bounded board per session and destination. Mutations and claims are
//! read-modify-write transactions on the single SQLite owner thread. A task
//! never survives a restart as a runnable claim.
use super::{Store, record};
use crate::io;
use anyhow::{Context, Result, bail, ensure};
use cordiact_protocol::{Member, TaskView, TeamMessage, TeamSignal, TeamView, id, visible};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};

pub const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS teams (
    session INTEGER NOT NULL REFERENCES sessions(id), route TEXT NOT NULL,
    board TEXT NOT NULL, running INTEGER NOT NULL, PRIMARY KEY(session,route)
);";

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Assignment {
    owner: String,
    text: String,
    #[serde(default)]
    after: Vec<u32>,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "lowercase", deny_unknown_fields)]
pub enum TeamOp {
    Board,
    New {
        goal: String,
        members: Vec<Member>,
        tasks: Vec<Assignment>,
    },
    Add {
        member: Member,
    },
    Task {
        task: Assignment,
    },
    Claim {
        number: u32,
        name: String,
    },
    Retry {
        number: u32,
    },
    Start {
        name: String,
    },
    Signal {
        signal: TeamSignal,
    },
    Run,
    Close,
}

#[derive(Serialize)]
pub struct Work {
    pub team: String,
    pub goal: String,
    pub member: Member,
    pub task: TaskView,
    pub roster: Vec<Member>,
    pub dependencies: Vec<TaskView>,
    pub previous: Vec<TaskView>,
}

fn check(s: &str, max: usize) -> Result<()> {
    ensure!(
        !s.trim().is_empty() && s.len() <= max && visible(s) == s,
        "团队内容为空、含控制字符或超过 {max} 字节"
    );
    Ok(())
}
fn short(s: &str, max: usize) -> String {
    if s.len() <= max {
        s.to_string()
    } else {
        format!("{}…（已截断）", &s[..s.floor_char_boundary(max)])
    }
}
fn task(board: &mut TeamView, number: u32) -> Result<&mut TaskView> {
    board
        .tasks
        .iter_mut()
        .find(|t| t.number == number)
        .context("任务不存在")
}
fn member<'a>(board: &'a mut TeamView, name: &str) -> Result<&'a mut Member> {
    board
        .members
        .iter_mut()
        .find(|m| m.name == name)
        .context("队友不存在")
}
fn add_member(board: &mut TeamView, m: Member) -> Result<()> {
    ensure!(board.members.len() < 6, "一个团队最多 6 名队友");
    ensure!(
        io::name(&m.name)
            && m.name.len() <= 24
            && !matches!(m.name.as_str(), "lead" | "all" | "user")
            && !board.members.iter().any(|v| v.name == m.name)
            && !m.stopped,
        "队友名无效或重复。使用小写字母开头的短名称，保留 user、lead 和 all"
    );
    check(&m.role, 512)?;
    board.members.push(m);
    Ok(())
}
fn add_task(board: &mut TeamView, item: Assignment, planned: bool) -> Result<()> {
    ensure!(board.tasks.len() < 16, "任务板已满，最多 16 项");
    check(&item.text, 2048)?;
    if item.owner != "*" {
        member(board, &item.owner)?;
    }
    if let Some(s) = item.text.trim().strip_prefix('/') {
        let action = s.split_whitespace().next().unwrap_or_default();
        ensure!(
            !planned
                && matches!(
                    action,
                    "inspect" | "read" | "search" | "changes" | "run" | "skills"
                ),
            "队友只能执行明确分配的本地动作，不能嵌套分工"
        );
    }
    let number = board.tasks.len() as u32 + 1;
    let mut after = item.after;
    ensure!(
        after.len() <= 16 && after.iter().all(|n| (1..number).contains(n)),
        "只能依赖任务板上已有的较早任务"
    );
    after.sort_unstable();
    after.dedup();
    board.tasks.push(TaskView {
        number,
        owner: item.owner,
        text: item.text.trim().into(),
        after,
        status: "pending".into(),
        attempt: 0,
        result: String::new(),
    });
    Ok(())
}
fn ready(tasks: &[TaskView], t: &TaskView) -> bool {
    t.after.iter().all(|n| {
        tasks
            .iter()
            .any(|other| other.number == *n && other.status == "done")
    })
}
fn refresh(board: &mut TeamView) {
    let mut done = Vec::new();
    for t in &mut board.tasks {
        if matches!(t.status.as_str(), "pending" | "blocked") {
            t.status = if t.after.iter().all(|id| done.contains(id)) {
                "pending"
            } else {
                "blocked"
            }
            .into();
        }
        if t.status == "done" {
            done.push(t.number);
        }
    }
}
fn signal(board: &mut TeamView, from: &str, s: TeamSignal) -> Result<String> {
    match s {
        TeamSignal::Msg { to, text } => {
            check(&text, 1024)?;
            ensure!(from != to, "不能给自己发送消息");
            if to != "lead" && to != "all" {
                member(board, &to)?;
            }
            let seq = board
                .messages
                .last()
                .map_or(0, |m| m.seq)
                .checked_add(1)
                .context("消息数超限")?;
            if board.messages.len() >= 64 {
                board.messages.remove(0);
            }
            board.messages.push(TeamMessage {
                seq,
                from: from.into(),
                to: to.clone(),
                text,
            });
            Ok(format!("{from} → {to}  ·  消息 #{seq}"))
        }
        TeamSignal::Stop { name } => {
            ensure!(from == "user", "仅用户可停止队友");
            member(board, &name)?.stopped = true;
            Ok(format!("已停用队友 {name}"))
        }
        TeamSignal::Cancel { number } => {
            ensure!(from == "user", "仅用户可取消任务");
            let t = task(board, number)?;
            ensure!(
                matches!(t.status.as_str(), "pending" | "blocked" | "running"),
                "任务已结束"
            );
            if t.status != "running" {
                t.status = "cancelled".into();
            }
            Ok(format!("已请求取消 #{number}"))
        }
    }
}

fn get(db: &Connection, session: i64, route: &str) -> Result<Option<TeamView>> {
    let data: Option<String> = db
        .query_row(
            "SELECT board FROM teams WHERE session=? AND route=?",
            params![session, route],
            |r| r.get(0),
        )
        .optional()?;
    data.map(|s| serde_json::from_str(&s).context("无法读取任务板"))
        .transpose()
}
fn put(db: &Connection, session: i64, route: &str, board: &mut TeamView) -> Result<()> {
    refresh(board);
    let running = board.tasks.iter().any(|t| t.status == "running");
    db.execute(
        "INSERT OR REPLACE INTO teams(session,route,board,running) VALUES (?,?,?,?)",
        params![session, route, serde_json::to_string(board)?, running],
    )?;
    Ok(())
}
pub(super) fn recover(db: &Connection) -> Result<()> {
    let items = db
        .prepare("SELECT session,route FROM teams WHERE running=1")?
        .query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    for (session, route) in items {
        if let Some(mut board) = get(db, session, &route)? {
            interrupt(&mut board);
            put(db, session, &route, &mut board)?;
        }
    }
    Ok(())
}
fn interrupt(board: &mut TeamView) {
    for t in &mut board.tasks {
        if t.status == "running" {
            t.status = "interrupted".into();
            t.result = "执行中断，先核对回执与项目，再决定是否重试。".into();
        }
    }
}

fn project(mut board: TeamView, viewer: Option<&str>, summary: bool) -> TeamView {
    if let Some(name) = viewer {
        board
            .messages
            .retain(|m| m.to == "all" || m.from == name || m.to == name);
        for t in &mut board.tasks {
            // The shared board has descriptions and status. Other workers'
            // private answers are only passed through explicit dependencies.
            if t.owner != name {
                t.result.clear();
            }
        }
    }
    if summary {
        let len = board.messages.len();
        board.messages.drain(..len.saturating_sub(8));
        for t in &mut board.tasks {
            t.text = short(&t.text, 320);
            t.result = short(&t.result, 512);
        }
    }
    board
}

impl Store {
    pub async fn board(
        &self,
        route: &str,
        viewer: Option<&str>,
        summary: bool,
    ) -> Result<Option<TeamView>> {
        let (s, route, viewer) = (self.session, route.to_owned(), viewer.map(str::to_owned));
        self.db
            .run(move |db| Ok(get(db, s, &route)?.map(|b| project(b, viewer.as_deref(), summary))))
            .await
    }

    async fn mutate_board<R: Send + 'static>(
        &self,
        route: &str,
        turn: &str,
        change: impl FnOnce(&mut TeamView) -> Result<(R, String)> + Send + 'static,
    ) -> Result<R> {
        let (s, route, turn) = (self.session, route.to_owned(), turn.to_owned());
        self.db
            .run(move |db| {
                let tx = db.transaction()?;
                let mut b = get(&tx, s, &route)?
                    .context("请先用 /team new 目标 或 /team plan 目标 建队")?;
                let (result, event) = change(&mut b)?;
                if !event.is_empty() {
                    put(&tx, s, &route, &mut b)?;
                    record(&tx, s, &turn, "team", &event)?;
                }
                tx.commit()?;
                Ok(result)
            })
            .await
    }

    pub async fn change_team(
        &self,
        route: &str,
        turn: &str,
        op: TeamOp,
        actor: Option<&str>,
    ) -> Result<()> {
        let (s, dest, id_turn) = (self.session, route.to_owned(), turn.to_owned());
        let actor = actor.unwrap_or("user").to_string();
        ensure!(
            actor == "user"
                || matches!(
                    op,
                    TeamOp::Signal {
                        signal: TeamSignal::Msg { .. }
                    }
                ),
            "队友仅可查看任务板和发送消息"
        );
        match op {
            TeamOp::New {
                goal,
                members,
                tasks,
            } => {
                self.db
                    .run(move |db| {
                        let tx = db.transaction()?;
                        ensure!(
                            get(&tx, s, &dest)?.is_none(),
                            "已有团队。请先核对任务，再用 /team close --confirm 关闭"
                        );
                        check(&goal, 2048)?;
                        let mut board = TeamView {
                            id: id(),
                            goal,
                            members: vec![],
                            tasks: vec![],
                            messages: vec![],
                        };
                        for m in members {
                            add_member(&mut board, m)?;
                        }
                        for item in tasks {
                            add_task(&mut board, item, true)?;
                        }
                        put(&tx, s, &dest, &mut board)?;
                        record(&tx, s, &id_turn, "team", "已创建团队与共享任务板")?;
                        tx.commit()?;
                        Ok(())
                    })
                    .await
            }
            TeamOp::Close => {
                self.db
                    .run(move |db| {
                        let tx = db.transaction()?;
                        ensure!(
                            tx.execute(
                                "DELETE FROM teams WHERE session=? AND route=? AND running=0",
                                params![s, dest]
                            )? == 1,
                            "没有团队或任务仍在运行"
                        );
                        record(
                            &tx,
                            s,
                            &id_turn,
                            "team",
                            "已关闭团队并删除任务板，历史事件与回执单独保留",
                        )?;
                        tx.commit()?;
                        Ok(())
                    })
                    .await
            }
            op => {
                self.mutate_board(route, turn, move |b| {
                    let msg = match op {
                        TeamOp::Add { member: m } => {
                            let event = format!("{} 加入团队", m.name);
                            add_member(b, m)?;
                            event
                        }
                        TeamOp::Task { task: item } => {
                            add_task(b, item, false)?;
                            format!("已添加任务 #{}", b.tasks.len())
                        }
                        TeamOp::Claim { number, name } => {
                            if name != "*" {
                                member(b, &name)?;
                            }
                            let t = task(b, number)?;
                            ensure!(
                                matches!(t.status.as_str(), "pending" | "blocked"),
                                "只能分配尚未开始的任务"
                            );
                            t.owner = name.clone();
                            format!("#{number} 分配给 {name}")
                        }
                        TeamOp::Retry { number } => {
                            let t = task(b, number)?;
                            ensure!(
                                matches!(t.status.as_str(), "failed" | "cancelled" | "interrupted"),
                                "只能重试失败、取消或中断的任务"
                            );
                            t.status = "pending".into();
                            t.result.clear();
                            format!("#{number} 已重新排队，使用 /team run 继续")
                        }
                        TeamOp::Start { name } => {
                            member(b, &name)?.stopped = false;
                            format!("已恢复队友 {name}")
                        }
                        TeamOp::Signal { signal: command } => signal(b, &actor, command)?,
                        _ => bail!("无效的团队操作"),
                    };
                    Ok(((), msg))
                })
                .await
            }
        }
    }

    pub async fn claim(&self, route: &str, turn: &str) -> Result<Option<Work>> {
        self.mutate_board(route, turn, |b| {
            for i in 0..b.tasks.len() {
                let t = &b.tasks[i];
                if t.status != "pending" || !ready(&b.tasks, t) {
                    continue;
                }
                let Some(m) = b
                    .members
                    .iter()
                    .filter(|m| {
                        !m.stopped
                            && (t.owner == "*" || t.owner == m.name)
                            && !b
                                .tasks
                                .iter()
                                .any(|w| w.owner == m.name && w.status == "running")
                    })
                    .min_by_key(|m| b.tasks.iter().filter(|w| w.owner == m.name).count())
                else {
                    continue;
                };
                let previous = b
                    .tasks
                    .iter()
                    .filter(|w| {
                        w.owner == m.name && w.status == "done" && !t.after.contains(&w.number)
                    })
                    .rev()
                    .take(4)
                    .cloned()
                    .collect();
                let dependencies = b
                    .tasks
                    .iter()
                    .filter(|w| t.after.contains(&w.number))
                    .cloned()
                    .collect();
                let t = &mut b.tasks[i];
                t.owner = m.name.clone();
                t.status = "running".into();
                t.attempt = t.attempt.checked_add(1).context("尝试次数超限")?;
                let work = Work {
                    team: b.id.clone(),
                    goal: b.goal.clone(),
                    member: m.clone(),
                    task: t.clone(),
                    roster: b.members.clone(),
                    dependencies,
                    previous,
                };
                return Ok((
                    Some(work),
                    format!("{} 认领 #{} · 第 {} 次", m.name, t.number, t.attempt),
                ));
            }
            Ok((None, String::new()))
        })
        .await
    }

    pub async fn complete_task(
        &self,
        route: &str,
        turn: &str,
        work: &Work,
        status: &str,
        result: &str,
    ) -> Result<()> {
        let (team, number, attempt, name) = (
            work.team.clone(),
            work.task.number,
            work.task.attempt,
            work.member.name.clone(),
        );
        let (status, result) = (status.to_string(), short(&visible(result), 6144));
        self.mutate_board(route, turn, move |b| {
            ensure!(b.id == team, "团队已切换");
            let t = task(b, number)?;
            ensure!(
                t.status == "running" && t.owner == name && t.attempt == attempt,
                "任务已失效"
            );
            t.status = status;
            t.result = result;
            Ok((
                (),
                format!(
                    "{name} · #{number} {}  {}",
                    t.label(),
                    short(&t.result, 360)
                ),
            ))
        })
        .await
    }

    pub async fn interrupt_team(&self, route: &str, turn: &str) -> Result<()> {
        self.mutate_board(route, turn, |b| {
            let mut message = String::new();
            if b.tasks.iter().any(|t| t.status == "running") {
                interrupt(b);
                message = "团队任务中断，未自动重试。".into();
            }
            Ok(((), message))
        })
        .await
    }
}
