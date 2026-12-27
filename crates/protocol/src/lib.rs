#![forbid(unsafe_code)]
//! The client protocol is distinct from the private agent channel.
mod appearance;
mod client;
mod collaboration;
mod commands;
mod paths;
mod permissions;
pub use permissions::{
    ApprovalPolicy, Approver, Permission, Policy, Reviewer, Sandbox, SandboxStatus,
};
mod timeline;
pub use appearance::Appearance;
pub use client::{Client, Link, Notice, input, open_browser};
pub use collaboration::{
    Member, MemoryNote, MemoryStatus, TaskView, TeamMessage, TeamSignal, TeamView,
};
pub use commands::{command_prefix, match_actions};
pub use paths::{Paths, private_dir, sibling};
pub use timeline::{Activity, timeline};

use clap::{Args, ValueEnum};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;

// v1 clients label all code sessions as manually approved. They cannot
// safely operate persistent workspace or independent-review sessions.
pub const VERSION: u16 = 2;
pub const FRAME: usize = 1_048_576;
pub const CORDI: &str = "/usr/local/bin/cordi";
pub fn id() -> String {
    uuid::Uuid::new_v4().simple().to_string()
}

/// Never pass terminal escape sequences, bidi overrides or invisible delimiters
/// from project or model text to a terminal, title or trusted approval prompt.
pub fn visible(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '\n' => out.push('\n'),
            '\t' => out.push_str("    "),
            '\u{061c}'
            | '\u{200b}'..='\u{200f}'
            | '\u{2028}'..='\u{202e}'
            | '\u{2060}'..='\u{206f}'
            | '\u{feff}' => out.extend(c.escape_unicode()),
            c if c.is_control() => out.extend(c.escape_unicode()),
            _ => out.push(c),
        }
    }
    out
}

#[derive(Debug, Args, Clone)]
pub struct Project {
    /// 项目目录
    #[arg(short = 'C', long, default_value = ".", global = true)]
    pub workspace: PathBuf,
    /// 在此项目内打开或新建一个具名会话
    #[arg(short = 's', long, default_value = "main", global = true)]
    pub session: String,
    /// 只观察当前会话
    #[arg(long, global = true)]
    pub observe: bool,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ValueEnum)]
#[serde(rename_all = "lowercase")]
pub enum Mode {
    #[default]
    Plan,
    Code,
}
impl Mode {
    pub fn label(self) -> &'static str {
        match self {
            Self::Plan => "只读计划",
            Self::Code => "允许提议修改",
        }
    }
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ValueEnum)]
#[serde(rename_all = "lowercase")]
pub enum Provider {
    #[default]
    Offline,
    Api,
    Chatgpt,
}
impl Provider {
    pub fn label(self) -> &'static str {
        match self {
            Self::Offline => "离线",
            Self::Api => "API Key",
            Self::Chatgpt => "ChatGPT 套餐",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Action {
    pub id: String,
    pub title: String,
    pub description: String,
}
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
pub struct Catalog {
    pub plugins: Vec<String>,
    #[serde(default)]
    pub services: Vec<String>,
    pub actions: Vec<Action>,
    pub tools: Vec<String>,
    #[serde(rename = "loop")]
    pub has_loop: bool,
}

#[derive(Debug, Default, Clone, Serialize, Deserialize)]
pub struct Account {
    pub signed_in: bool,
    /// Only the client which initiated the still-active login sees this flag.
    #[serde(default)]
    pub login_pending: bool,
    pub plan: bool,
    #[serde(default)]
    pub remember: bool,
    /// Only the initiating client receives a handle for the first-use notice.
    #[serde(default)]
    pub welcome: Option<String>,
    pub name: String,
    pub profiles: Vec<String>,
    pub models: Vec<Model>,
    pub status: String,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Model {
    pub slug: String,
    pub name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Event {
    pub seq: String,
    pub kind: String,
    pub turn: String,
    pub text: String,
    pub time: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct Plan {
    pub revision: String,
    pub text: String,
}
impl Default for Plan {
    fn default() -> Self {
        Self {
            revision: "0".into(),
            text: String::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Approval {
    pub ticket: String,
    pub operation: String,
    pub title: String,
    pub preview: String,
}

#[derive(Debug, Default, Clone, Serialize, Deserialize)]
pub struct Settings {
    pub mode: Mode,
    #[serde(default)]
    pub permissions: Permission,
    #[serde(default)]
    pub reviewer: Option<Reviewer>,
    pub provider: Provider,
    pub model: String,
    #[serde(flatten)]
    pub composition: Composition,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Composition {
    pub extensions: Vec<String>,
    #[serde(default)]
    pub disabled: Vec<String>,
    pub no_loop: bool,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct View {
    pub revision: String,
    pub session: String,
    pub root: String,
    pub owner: bool,
    pub controller: Option<String>,
    pub epoch: String,
    pub turn: Option<String>,
    pub phase: String,
    pub settings: Settings,
    #[serde(default)]
    pub sandbox: SandboxStatus,
    #[serde(default)]
    pub reviewer_ready: bool,
    #[serde(default)]
    pub plan: Plan,
    pub account: Account,
    pub endpoint: String,
    pub generation: String,
    pub catalog: Catalog,
    #[serde(default)]
    pub builtins: Vec<String>,
    pub installed: Vec<Package>,
    pub pending: Option<Approval>,
    pub events: Vec<Event>,
    /// The oldest event in this session, even when it is outside the snapshot.
    #[serde(default)]
    pub first_event_seq: Option<String>,
    pub stream: String,
    pub sessions: Vec<String>,
    pub worker: Option<u32>,
    pub mcp: Vec<String>,
    #[serde(default)]
    pub memory: Option<MemoryStatus>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub memory_notes: Vec<MemoryNote>,
    #[serde(default)]
    pub team: Option<TeamView>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Package {
    pub id: String,
    pub version: String,
    pub digest: String,
    pub name: String,
    pub origin: String,
    pub capabilities: Vec<String>,
    pub provides: Vec<String>,
}
impl Package {
    pub fn key(&self) -> String {
        format!(
            "{}@{}-{}",
            self.id,
            self.version,
            self.digest.get(..16).unwrap_or(&self.digest)
        )
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "method", content = "params", deny_unknown_fields)]
pub enum Request {
    #[serde(rename = "session.attach")]
    Attach {
        version: u16,
        root: PathBuf,
        session: String,
        client: String,
        observe: bool,
    },
    #[serde(rename = "session.snapshot")]
    Snapshot { revision: String },
    #[serde(rename = "session.history")]
    History { before: String },
    #[serde(rename = "session.takeover")]
    Takeover { epoch: String },
    #[serde(rename = "session.control")]
    Control { epoch: String, command: Command },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
pub enum Command {
    Submit {
        key: String,
        prompt: String,
        action: Option<String>,
        generation: String,
        #[serde(default)]
        plan_revision: Option<String>,
    },
    TeamSignal {
        turn: String,
        team: String,
        signal: TeamSignal,
    },
    SetPlan {
        base: String,
        text: String,
    },
    Cancel {
        turn: String,
    },
    Decide {
        ticket: String,
        allow: bool,
    },
    Mode {
        mode: Mode,
    },
    Permissions {
        level: Permission,
        #[serde(default)]
        confirm: bool,
    },
    Reviewer {
        provider: Provider,
        model: String,
    },
    Model {
        provider: Provider,
        model: String,
    },
    Login {
        profile: Option<usize>,
    },
    LoginCancel,
    AcknowledgePlan {
        ticket: String,
    },
    Logout,
    RefreshModels,
    Install {
        source: String,
    },
    Enable {
        package: String,
        trust: bool,
    },
    Disable {
        package: Option<String>,
    },
    Rollback {
        trust: bool,
    },
    NoLoop,
    Reload,
    Mcp {
        program: String,
        args: Vec<String>,
        trust: bool,
    },
    McpStop,
}
impl View {
    /// Show a successful handoff in the same frame as the new controls.
    /// Opening a different session or receiving another snapshot is not a handoff.
    pub fn sync_takeover_notice(&self, previous: &Self, notice: &mut String) {
        let same = self.root == previous.root && self.session == previous.session;
        if same && self.owner && !previous.owner {
            *notice = TAKEOVER_NOTICE.into();
        } else if (!same || !self.owner) && notice == TAKEOVER_NOTICE {
            notice.clear();
        }
    }

    /// Event IDs are global, but the first event of a session is stable across
    /// pages. Older daemons omit the boundary, so keep navigation available.
    pub fn earlier_cursor<'a>(&self, page: &'a [Event]) -> Option<&'a str> {
        let seq = page.first()?.seq.as_str();
        (seq != self.first_event_seq.as_deref().unwrap_or("1")).then_some(seq)
    }
    pub fn submit(&self, prompt: impl Into<String>, action: Option<String>) -> Command {
        Command::Submit {
            key: id(),
            prompt: prompt.into(),
            action,
            generation: self.generation.clone(),
            plan_revision: Some(self.plan.revision.clone()),
        }
    }
    pub fn decide(&self, allow: bool) -> anyhow::Result<Command> {
        let a = self
            .pending
            .as_ref()
            .ok_or_else(|| anyhow::anyhow!("没有待审操作"))?;
        Ok(Command::Decide {
            ticket: a.ticket.clone(),
            allow,
        })
    }
    pub fn cancel(&self) -> anyhow::Result<Command> {
        Ok(Command::Cancel {
            turn: self
                .turn
                .clone()
                .ok_or_else(|| anyhow::anyhow!("当前没有任务"))?,
        })
    }
    pub fn control(&self, command: Command) -> Request {
        Request::Control {
            epoch: self.epoch.clone(),
            command,
        }
    }
    pub fn takeover(&self) -> Request {
        Request::Takeover {
            epoch: self.epoch.clone(),
        }
    }
}

pub const TAKEOVER_NOTICE: &str = "已接管会话";
pub const USAGE: &str = "https://chatgpt.com/settings/usage";
pub const PLAN_NOTICE: &str = "选择 ChatGPT 模型后，CordiAct 的推理请求将使用此账号的 ChatGPT 套餐或可用额度。你可以在 ChatGPT 设置中查看用量和调整限制。独立 API 另行计费。";

pub fn event_title(kind: &str) -> &'static str {
    match kind {
        "user" => "你",
        "team" => "团队",
        "memory" => "项目记忆",
        "assistant" => "CordiAct",
        "progress" => "进度",
        "review" => "权限审批",
        "plan" => "计划",
        "started" => "记录",
        "ok" => "完成",
        "denied" => "已拒绝",
        "error" => "已停止",
        "failed" => "失败",
        "unknown" => "待核对",
        "interrupted" => "中断",
        "cancelled" => "已取消",
        "conflict" => "冲突",
        _ => "事件",
    }
}
impl View {
    pub fn help(&self) -> String {
        let mut lines = vec![
            "输入任务，或使用下面的命令。".to_string(),
            "/plan   只读计划     /code   逐项确认".into(),
            "/permissions   分档权限、命令沙盒和独立审批模型     F6".into(),
            "/permissions workspace|review     /reviewer api|chatgpt 模型名".into(),
            "/set-plan 计划内容     /edit-plan   编辑     /clear-plan   清空".into(),
            "/cancel   停止     /takeover   接管".into(),
            "/open 绝对路径     /resume 会话名".into(),
            "/status   会话详情     /history   更早的记录".into(),
            "/board   共享任务板     /team msg 队友 消息     /team cancel 编号".into(),
            "/plugins   插件与权限     /account   账号与模型".into(),
            "/cordihost --trust   连接 Debian 来宾内的手机工具".into(),
            "/login [账号序号]   Continue with ChatGPT".into(),
            "/login-link   手动查看本次授权链接，仅发起端可用".into(),
            "/login-cancel   取消授权     /logout   退出账号".into(),
            "/models   更新模型目录     /usage   管理用量".into(),
            "/model chatgpt 模型名     /model api 模型名".into(),
            "/model offline   离线模式".into(),
            "\n当前组合提供的动作".into(),
        ];
        for a in &self.catalog.actions {
            lines.push(format!("/{}    {} · {}", a.id, a.title, a.description));
        }
        lines.join("\n")
    }
    pub fn edit_plan(&self, text: &str) -> String {
        format!("/set-plan --base={} {text}", self.plan.revision)
    }
    pub fn plugins(&self) -> String {
        let mut lines = vec![
            format!("活动插件  {}", self.catalog.plugins.join(" · ")),
            format!("发行插件  {}", self.builtins.join(" · ")),
            format!("已停用  {}", self.settings.composition.disabled.join(" · ")),
            format!("工具  {}", self.catalog.tools.join(" · ")),
            format!(
                "MCP  {}",
                if self.mcp.is_empty() {
                    "未启用".into()
                } else {
                    self.mcp.join(" · ")
                }
            ),
            "\n启用扩展或启动 MCP 将执行本机代码。共享进程的插件可接触会话数据，请核对来源与依赖。"
                .into(),
            "/install 文件.tgz 或 npm:包名@版本".into(),
            "/enable --trust 包标识     /disable [插件 ID]".into(),
            "/disable builtin:skills     /enable builtin:skills".into(),
            "/rollback --trust     /reload     /no-loop".into(),
            "/mcp --trust [\"/绝对路径\",\"参数\"]     /mcp-stop".into(),
            "/cordihost --trust   连接 /usr/local/bin/cordi mcp\n/phone   查看手机工具。相对本地路径以 ~/Share 为准。".into(),
        ];
        for p in &self.installed {
            let active = if self.settings.composition.extensions.contains(&p.key()) {
                "已启用"
            } else {
                "已安装"
            };
            lines.push(format!(
                "\n{active}  {}\n{} · {}\n权限  {}\n服务  {}\nSHA-256  {}",
                p.key(),
                p.name,
                p.origin,
                p.capabilities.join(", "),
                p.provides.join(", "),
                p.digest
            ));
        }
        lines.join("\n")
    }
    pub fn billing(&self) -> String {
        let s = &self.settings;
        match s.provider {
            Provider::Offline => "离线".into(),
            Provider::Chatgpt => format!("ChatGPT 套餐 · {} · {}", s.model, self.account.name),
            Provider::Api => format!("独立 API · {}", s.model),
        }
    }
    pub fn status(&self) -> String {
        format!(
            "项目  {}\n会话  {}\n可用会话  {}\n控制端  {}\n任务  {}\n状态  {}\n费用来源  {}\n模式  {} · {}\n沙盒  {}\n审批模型  {}\nAgent  {}\nMCP  {}\n项目记忆  {}\n团队协作  {}",
            visible(&self.root),
            self.session,
            self.sessions.join(" · "),
            self.controller.as_deref().unwrap_or("空闲"),
            self.turn.as_deref().unwrap_or("无"),
            self.phase,
            self.billing(),
            self.settings.mode.label(),
            self.settings.permissions.label(),
            self.settings.permissions.boundary(),
            self.reviewer_label(),
            self.worker.map_or("未加载".into(), |p| format!("PID {p}")),
            self.mcp.join(" · "),
            self.memory
                .as_ref()
                .map_or("未启用".into(), MemoryStatus::label),
            self.team
                .as_ref()
                .map_or("暂无团队".into(), TeamView::counts)
        )
    }
    pub fn account_info(&self) -> String {
        let a = &self.account;
        let identity = if a.signed_in {
            a.name.as_str()
        } else {
            "尚未登录"
        };
        let mut lines = vec![
            format!(
                "当前账号  {identity}\n{}\n费用来源  {}",
                a.status,
                self.billing()
            ),
            a.storage().into(),
            "Continue with ChatGPT   /login [序号]".into(),
            "/login-link   在同机浏览器手动打开本次授权链接".into(),
            "/login-cancel   /logout   /models   /usage".into(),
        ];
        lines.extend(a.profiles.clone());
        for m in &a.models {
            lines.push(format!("{}     /model chatgpt {}", m.name, m.slug));
        }
        lines.push(format!("\n独立 API 将向以下地址发送所选上下文，并按服务商规则计费。\n{}\n/model api 模型名\n/model offline",self.endpoint));
        lines.join("\n")
    }
    pub fn allows(&self, capability: &str) -> bool {
        self.catalog.services.iter().any(|p| p == capability)
            && self.settings.composition.extensions.iter().all(|k| {
                self.installed
                    .iter()
                    .any(|p| p.key() == *k && p.capabilities.iter().any(|c| c == capability))
            })
    }
    pub fn board_info(&self) -> String {
        match &self.team {
            Some(board)=>format!("团队协作  ·  /team msg 队友 消息  ·  /team show 编号\n\n{}",board.board()),
            None if self.allows("team")=>"暂无团队。\n\n/team plan 目标    先审核模型分工\n/team new 目标    手动建队\n/team help    更多命令".into(),
            _=>"团队插件未启用。用 /plugins 检查当前组合。".into(),
        }
    }
    pub fn info(&self, line: &str) -> Option<String> {
        Some(match line.trim() {
            "/board" => self.board_info(),
            "/team" if self.turn.is_some() => self.board_info(),
            "/status" => self.status(),
            "/permissions" | "/sandbox" | "/reviewer" => self.permissions_info(),
            "/account" => self.account_info(),
            "/plugins" => self.plugins(),
            "/help" => self.help(),
            "/diff" => self
                .pending
                .as_ref()
                .map(|a| a.preview.clone())
                .unwrap_or_else(|| "没有待审操作".into()),
            _ => return None,
        })
    }
}

impl Account {
    pub fn storage(&self) -> &'static str {
        if self.remember {
            "令牌保存在此用户的本地文件，使用 cordiactd --forget 可清除。"
        } else {
            "令牌只保留到本次底座退出，账号注册信息会保留。"
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn quotes_control_codes() {
        assert_eq!(
            visible("中文\n\x1b]0;bad\x07\u{202e}"),
            "中文\n\\u{1b}]0;bad\\u{7}\\u{202e}"
        );
    }
    #[test]
    fn takeover_notice_tracks_ownership_without_returning_after_dismissal() {
        let observer = View {
            root: "/project".into(),
            session: "main".into(),
            ..View::default()
        };
        let owner = View {
            owner: true,
            ..observer.clone()
        };
        let mut notice = String::new();
        owner.sync_takeover_notice(&View::default(), &mut notice);
        assert!(notice.is_empty());
        owner.sync_takeover_notice(&observer, &mut notice);
        assert_eq!(notice, TAKEOVER_NOTICE);
        observer.sync_takeover_notice(&owner, &mut notice);
        assert!(notice.is_empty());
        owner.sync_takeover_notice(&owner, &mut notice);
        assert!(notice.is_empty());
        notice = "请核对计划".into();
        observer.sync_takeover_notice(&owner, &mut notice);
        assert_eq!(notice, "请核对计划");
    }
    #[test]
    fn unknown_control_fields_are_rejected() {
        let request = r#"{"method":"session.control","params":{"epoch":"1","command":{"type":"decide","ticket":"a","allow":true,"automatic":true}}}"#;
        assert!(serde_json::from_str::<Request>(request).is_err());
    }
}
