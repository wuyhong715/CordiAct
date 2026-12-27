//! Public presets. Only the host resolves a proposal into an actual grant.
use super::{Mode, Provider, View};
use clap::ValueEnum;
use serde::{Deserialize, Serialize};

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ValueEnum)]
#[serde(rename_all = "kebab-case")]
pub enum Permission {
    #[default]
    ReadOnly,
    Manual,
    Workspace,
    Review,
    Full,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "kebab-case")]
pub enum Sandbox {
    ReadOnly,
    WorkspaceWrite,
    DangerFullAccess,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "kebab-case")]
pub enum ApprovalPolicy {
    Deny,
    Always,
    OnRequest,
    Never,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "kebab-case")]
pub enum Approver {
    User,
    Model,
}

#[derive(Debug, Clone, Copy, Serialize)]
pub struct Policy {
    pub sandbox: Sandbox,
    pub approval: ApprovalPolicy,
    pub approver: Approver,
}

impl Permission {
    pub const ALL: [Self; 5] = [
        Self::ReadOnly,
        Self::Manual,
        Self::Workspace,
        Self::Review,
        Self::Full,
    ];

    pub fn mode(self) -> Mode {
        if self == Self::ReadOnly {
            Mode::Plan
        } else {
            Mode::Code
        }
    }
    pub fn policy(self) -> Policy {
        use ApprovalPolicy::*;
        use Sandbox::*;
        let (sandbox, approval, approver) = match self {
            Self::ReadOnly => (ReadOnly, Deny, Approver::User),
            Self::Manual => (WorkspaceWrite, Always, Approver::User),
            Self::Workspace => (WorkspaceWrite, OnRequest, Approver::User),
            Self::Review => (WorkspaceWrite, Always, Approver::Model),
            Self::Full => (DangerFullAccess, Never, Approver::User),
        };
        Policy {
            sandbox,
            approval,
            approver,
        }
    }
    pub fn label(self) -> &'static str {
        match self {
            Self::ReadOnly => "只读计划",
            Self::Manual => "逐项确认",
            Self::Workspace => "工作区自动",
            Self::Review => "模型审批",
            Self::Full => "完全访问",
        }
    }
    pub fn description(self) -> &'static str {
        match self {
            Self::ReadOnly => "仅阅读项目和制定计划，禁止修改、命令和外部工具。",
            Self::Manual => "每次写入和运行沙盒命令前，由你确认。",
            Self::Workspace => "自动写入项目、运行离线沙盒命令。越界时询问你。",
            Self::Review => "独立模型逐项审批写入和沙盒命令。高风险或无法判断时询问你。",
            Self::Full => "以当前用户权限运行命令，可读写项目外文件并联网。仅本次连接有效。",
        }
    }
    pub fn command(self) -> &'static str {
        match self {
            Self::ReadOnly => "read-only",
            Self::Manual => "manual",
            Self::Workspace => "workspace",
            Self::Review => "review",
            Self::Full => "full --confirm",
        }
    }
    pub fn boundary(self) -> &'static str {
        match self.policy().sandbox {
            Sandbox::ReadOnly => "只读 · 禁止命令",
            Sandbox::WorkspaceWrite => "工作区沙盒 · 命令断网",
            Sandbox::DangerFullAccess => "无命令沙盒 · 可联网",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Reviewer {
    pub provider: Provider,
    pub model: String,
}

#[derive(Debug, Default, Clone, Serialize, Deserialize)]
pub struct SandboxStatus {
    pub available: bool,
    pub detail: String,
}

impl View {
    pub fn reviewer_label(&self) -> String {
        self.settings.reviewer.as_ref().map_or_else(
            || "未设置，转人工".into(),
            |r| {
                format!(
                    "{} · {}{}",
                    r.provider.label(),
                    r.model,
                    if self.reviewer_ready {
                        ""
                    } else {
                        " · 不可用，转人工"
                    }
                )
            },
        )
    }
    pub fn permissions_info(&self) -> String {
        let selected = self.settings.permissions;
        let mut lines = vec![
            format!("权限  {}    {}", selected.label(), selected.boundary()),
            format!("命令沙盒  {}", self.sandbox.detail),
            format!("审批模型  {}", self.reviewer_label()),
            String::new(),
        ];
        for p in Permission::ALL {
            lines.push(format!(
                "{}  /permissions {}\n  {}",
                p.label(),
                p.command(),
                p.description()
            ));
        }
        lines.extend([
            "\n/reviewer api|chatgpt 模型名    /reviewer off".into(),
            "审批可能产生额外用量，会向所选模型发送本次请求与操作内容。拒绝后停止该操作。".into(),
            "/run --read-only 命令  仅在副本中读取    /run --host 命令  单次申请本机访问".into(),
            "沙盒成功后只回写合规的文本变更。MCP 和手机工具始终单独确认。".into(),
        ]);
        lines.join("\n")
    }
}
