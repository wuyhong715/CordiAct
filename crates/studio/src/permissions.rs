//! Connection-scoped permissions and explicit reviewer selection. None of
//! these controls uses the chat draft or sends text through the Agent.
use super::{Msg, Pane, Studio, design::*};
use cordiact_protocol::{Permission, Provider, visible};
use iced::{
    Alignment::Center,
    Fill,
    widget::{button, column, container, row, space, text_input},
};

impl Studio {
    fn can_change_policy(&self) -> bool {
        self.data.owner && self.data.turn.is_none() && !self.closed
    }
    pub fn permissions_panel(&self) -> Ui<'static> {
        let v = &self.data;
        let level = v.settings.permissions;
        let enabled = self.can_change_policy();
        let narrow = self.content_width() < 650.;
        let state = if !v.owner {
            "观察中，接管会话后可以切换"
        } else if v.turn.is_some() {
            "任务结束后可以切换"
        } else {
            "当前会话"
        };
        let health = if level == Permission::Full {
            RED
        } else if v.sandbox.available {
            GREEN
        } else {
            AMBER
        };
        let heading = row![
            label(state, 14., DIM),
            space::horizontal(),
            icon(Glyph::Dot, 11., health),
            label(level.boundary(), 14., health),
        ]
        .spacing(7)
        .align_y(Center);
        let mut body = column![heading].spacing(7).width(Fill);
        for choice in Permission::ALL {
            let selected = choice == level;
            let danger = choice == Permission::Full;
            let fg = if danger {
                RED
            } else if selected {
                GREEN
            } else {
                INK
            };
            let glyph = match choice {
                Permission::ReadOnly => Glyph::Files,
                Permission::Manual => Glyph::Shield,
                Permission::Workspace => Glyph::Folder,
                Permission::Review => Glyph::Model,
                Permission::Full => Glyph::Terminal,
            };
            let content: Ui<'static> = if narrow {
                column![
                    label(choice.label(), 15., fg),
                    label(choice.description(), 13., BODY).line_height(1.42)
                ]
                .width(Fill)
                .spacing(3)
                .into()
            } else {
                row![
                    label(choice.label(), 15., fg).width(95),
                    label(choice.description(), 14., BODY)
                        .width(Fill)
                        .line_height(1.45)
                ]
                .width(Fill)
                .spacing(8)
                .align_y(Center)
                .into()
            };
            let line = row![
                icon(glyph, 19., if selected || danger { fg } else { DIM }),
                content,
                icon(
                    if selected {
                        Glyph::Check
                    } else {
                        Glyph::Chevron
                    },
                    if selected { 18. } else { 13. },
                    if selected { fg } else { DIM }
                ),
            ]
            .align_y(Center)
            .spacing(12)
            .width(Fill);
            let tone = if selected && danger {
                Tone::Stop
            } else if selected {
                Tone::Active
            } else {
                Tone::Flat
            };
            let mut option = button(line)
                .width(Fill)
                .padding([10, 12])
                .style(style(tone));
            if enabled {
                option = option.on_press(if danger {
                    Msg::Pane(Pane::ConfirmFull)
                } else {
                    Msg::Permission(choice)
                });
            }
            body = body.push(option);
        }
        let reviewer = row![
            icon(Glyph::Model, 18., BLUE),
            column![
                label("独立审批模型", 15., INK),
                label(
                    v.reviewer_label(),
                    14.,
                    if v.reviewer_ready { BODY } else { DIM }
                ),
            ]
            .spacing(3)
            .width(Fill),
            btn("配置模型", Tone::Light, Msg::Pane(Pane::Reviewer)),
        ]
        .align_y(Center)
        .spacing(12);
        let engine = row![
            icon(
                Glyph::Shield,
                18.,
                if v.sandbox.available { GREEN } else { AMBER }
            ),
            column![
                label(
                    v.sandbox.detail.clone(),
                    14.,
                    if v.sandbox.available { BODY } else { AMBER }
                ),
                label(
                    "沙盒仅回写通过复核的文本。MCP 和手机工具始终由你确认。",
                    13.,
                    DIM
                )
                .line_height(1.45),
            ]
            .spacing(4)
            .width(Fill),
        ]
        .spacing(12);
        body.push(rule())
            .push(container(reviewer).padding([6, 12]).width(Fill))
            .push(container(engine).padding([5, 12]).width(Fill))
            .into()
    }

    pub fn full_panel(&self) -> Ui<'static> {
        let v = &self.data;
        let banner = row![
            icon(Glyph::Shield,24.,RED),
            column![
                label("命令将直接在本机运行",18.,RED),
                label("不再隔离项目或逐项询问。命令可以读写你能访问的文件，包括凭据，也可以联网、删除文件或启动其他程序。",15.,BODY).line_height(1.55),
            ].spacing(7).width(Fill),
        ].spacing(12);
        let mut confirm = button(label("确认开启完全访问", 14., RED))
            .padding([10, 14])
            .style(style(Tone::Stop));
        if self.can_change_policy() {
            confirm = confirm.on_press(Msg::Permission(Permission::Full));
        }
        column![
            container(banner)
                .width(Fill)
                .padding(17)
                .style(surface(ROSE, CLEAR, 12.)),
            label(format!("项目    {}", visible(&v.root)), 15., INK),
            label(format!("会话    {}", v.session), 15., INK),
            label(
                "只在当前控制连接有效。切回受限档、移交或断开连接即可撤销。外部工具仍需人工确认。",
                15.,
                BODY
            )
            .line_height(1.55),
            row![
                btn("返回", Tone::Light, Msg::Pane(Pane::Permissions)),
                space::horizontal(),
                confirm
            ]
            .spacing(12)
            .align_y(Center)
        ]
        .spacing(18)
        .width(Fill)
        .into()
    }

    pub fn reviewer_panel(&self) -> Ui<'static> {
        let v = &self.data;
        let enabled = self.can_change_policy();
        let provider = self.reviewer_provider;
        let tab = |p: Provider| {
            btn(
                p.label(),
                if provider == p {
                    Tone::Active
                } else {
                    Tone::Quiet
                },
                Msg::ReviewerProvider(p),
            )
        };
        let mut body = column![
            label(format!("当前设置    {}", v.reviewer_label()),15.,INK),
            label("只在模型审批档使用。每次把当前用户请求和待审差异或命令发给你指定的模型。审批有单独的用量，不会附带历史、记忆或工具。",14.,BODY).line_height(1.55),
            row![tab(Provider::Api), tab(Provider::Chatgpt)].spacing(6),
        ].spacing(14).width(Fill);
        if provider == Provider::Api {
            body = body.push(label(
                format!("API 目的地    {}", visible(&v.endpoint)),
                13.,
                DIM,
            ));
        } else {
            body = body.push(label(
                if v.account.signed_in {
                    format!("ChatGPT 套餐    {}", v.account.name)
                } else {
                    "请先在账号与模型中登录 ChatGPT".into()
                },
                14.,
                DIM,
            ));
        }
        let mut input = text_input("填写模型 ID，请勿输入密钥", &self.reviewer_name)
            .id("reviewer")
            .padding(12)
            .style(input_style)
            .size(15);
        let mut save = button(label("保存审批模型", 14., ON_PRIMARY))
            .padding([9, 13])
            .style(style(Tone::Primary));
        let mut off = button(label("清除设置", 14., DIM))
            .padding([9, 10])
            .style(style(Tone::Quiet));
        if enabled {
            input = input.on_input(Msg::ReviewerName);
            if !self.reviewer_name.trim().is_empty() {
                input = input.on_submit(Msg::SaveReviewer);
                save = save.on_press(Msg::SaveReviewer);
            }
            if v.settings.reviewer.is_some() {
                off = off.on_press(Msg::ClearReviewer);
            }
        }
        body = body.push(input)
            .push(row![save,off].spacing(9).align_y(Center))
            .push(label("模型仅能放行低风险操作。未配置、超时、格式异常或风险较高时转人工，明确拒绝时停止。",14.,DIM).line_height(1.5));
        if provider == Provider::Chatgpt {
            body = body.push(rule()).push(
                row![
                    label("套餐可用模型", 15., INK).width(Fill),
                    btn("更新目录", Tone::Light, Msg::Manage("/models".into())),
                    btn("账号与模型", Tone::Quiet, Msg::Pane(Pane::Account))
                ]
                .spacing(5)
                .align_y(Center),
            );
            for m in &v.account.models {
                body = body.push(
                    btn(
                        format!("{}    {}", m.name, m.slug),
                        if m.slug == self.reviewer_name {
                            Tone::Active
                        } else {
                            Tone::Flat
                        },
                        Msg::ReviewerName(m.slug.clone()),
                    )
                    .width(Fill),
                );
            }
        }
        body.into()
    }
}
