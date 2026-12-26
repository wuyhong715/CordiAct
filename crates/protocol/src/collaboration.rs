//! Small summaries for native views. Memory text never travels with a snapshot
//! unless the controller explicitly opened it. A teammate gets a different,
//! filtered input on the private worker channel.
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MemoryNote {
    pub id: i64,
    pub text: String,
    pub source: String,
    pub turn: String,
    pub origin: String,
    pub pinned: bool,
    pub changed: i64,
    pub hits: i64,
    pub used: i64,
    #[serde(default)]
    pub sources: Vec<String>,
}

#[derive(Debug, Default, Clone, Serialize, Deserialize)]
pub struct MemoryStatus {
    pub enabled: bool,
    pub learn: String,
    pub chat: String,
    pub saved: usize,
    pub model: String,
    pub running: usize,
    pub last: String,
    pub calls: u32,
    pub updates: u32,
}

impl MemoryStatus {
    pub fn label(&self) -> String {
        let state = if self.chat == "off" {
            "本会话停用"
        } else if self.enabled {
            "可回忆"
        } else {
            "不回忆"
        };
        let learn = if self.chat == "default" && self.learn == "auto" {
            "自动生成"
        } else {
            "不生成"
        };
        format!("{state} · {learn} · 已存 {} 条", self.saved)
    }
    pub fn activity(&self) -> String {
        if self.running > 0 {
            return format!("正在整理记忆 · {} 个回合", self.running);
        }
        let tag = match self.last.as_str() {
            "model" => "已抽取并合并",
            "empty" => "没有新记忆",
            "local" => "本地提取",
            "fallback" => "模型不可用，已降级为本地提取",
            "interrupted" => "上次整理已中断",
            "cancelled" => "已取消整理",
            "excluded" => "已跳过含外部工具或敏感内容的回合",
            _ => return "尚无生成记录".into(),
        };
        format!("{tag} · {} 次请求 · 更新 {} 条", self.calls, self.updates)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TeamView {
    pub id: String,
    pub goal: String,
    pub members: Vec<Member>,
    pub tasks: Vec<TaskView>,
    pub messages: Vec<TeamMessage>,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Member {
    pub name: String,
    pub role: String,
    #[serde(default)]
    pub plan: bool,
    #[serde(default)]
    pub stopped: bool,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TeamMessage {
    pub seq: u32,
    pub from: String,
    pub to: String,
    pub text: String,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TaskView {
    pub number: u32,
    pub owner: String,
    pub text: String,
    pub status: String,
    pub after: Vec<u32>,
    pub attempt: u32,
    pub result: String,
}
impl TaskView {
    pub fn label(&self) -> &str {
        match self.status.as_str() {
            "pending" if self.owner == "*" => "待认领",
            "pending" => "待执行",
            "running" => "执行中",
            "blocked" => "等依赖",
            "done" => "已完成",
            "failed" => "失败",
            "cancelled" => "已取消",
            "interrupted" => "已中断",
            _ => "待核对",
        }
    }
}
impl TeamView {
    pub fn counts(&self) -> String {
        let count = |status| self.tasks.iter().filter(|t| t.status == status).count();
        format!(
            "{} 人 · {} 执行中 · {}/{} 完成",
            self.members.len(),
            count("running"),
            count("done"),
            self.tasks.len()
        )
    }
    pub fn board(&self) -> String {
        let mut lines = vec![self.goal.clone(), self.counts(), String::new()];
        for m in &self.members {
            let mode = if m.stopped {
                "已停用"
            } else if m.plan {
                "只读"
            } else {
                "跟随会话"
            };
            lines.push(format!("{}  ·  {}  ·  {}", m.name, mode, m.role));
        }
        for t in &self.tasks {
            let after = if t.after.is_empty() {
                String::new()
            } else {
                format!("  依赖 {:?}", t.after)
            };
            lines.push(format!(
                "\n#{}  {}  {}{}\n{}",
                t.number,
                t.label(),
                t.owner,
                after,
                t.text
            ));
            if !t.result.is_empty() {
                lines.push(t.result.clone());
            }
        }
        if !self.messages.is_empty() {
            lines.push("\n最近消息".to_owned());
            for m in &self.messages {
                lines.push(format!("{} → {}  {}", m.from, m.to, m.text));
            }
        }
        lines.join("\n")
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "lowercase", deny_unknown_fields)]
pub enum TeamSignal {
    Msg { to: String, text: String },
    Stop { name: String },
    Cancel { number: u32 },
}
