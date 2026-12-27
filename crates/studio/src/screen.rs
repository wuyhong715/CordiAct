use super::{Msg, Pane, Studio, design::*};
use cordiact_protocol::{Appearance, PLAN_NOTICE, TAKEOVER_NOTICE};
use iced::{
    Alignment::Center,
    Fill, Length, Padding,
    widget::{Column, Row, button, column, container, row, scrollable, space, text_input},
};

const RAIL: f32 = 208.;
impl Studio {
    pub fn has_sidebar(&self) -> bool {
        let min_width = if self.data.pending.is_some() {
            970.
        } else {
            790.
        };
        !self.collapsed && self.width >= min_width
    }
    pub fn content_width(&self) -> f32 {
        self.width - if self.has_sidebar() { RAIL + 1. } else { 0. }
    }
    pub fn screen(&self) -> Ui<'_> {
        let reviewing = self.data.pending.is_some();
        if !reviewing
            && !self.closed
            && let Some(ticket) = &self.data.account.welcome
        {
            let mut dialog = column![
                icon(Glyph::Account, 30., GREEN),
                label("已授权使用 ChatGPT 套餐", 22., INK),
                label(&self.data.account.name, 14., GREEN),
                label(PLAN_NOTICE, 15., BODY).line_height(1.6),
                label(self.data.account.storage(), 13., DIM)
            ]
            .spacing(12);
            if !self.notice.is_empty() {
                dialog = dialog.push(label(&self.notice, 13., AMBER));
            }
            dialog = dialog.push(row![
                btn("管理用量", Tone::Light, Msg::Usage),
                space::horizontal(),
                btn("知道了", Tone::Primary, Msg::Welcome(ticket.clone()))
            ]);
            return container(
                scrollable(
                    container(dialog)
                        .width(Fill)
                        .padding(24)
                        .style(surface(PANEL, EDGE, 14.)),
                )
                .style(scroll_style)
                .width(480),
            )
            .center(Fill)
            .padding(16)
            .style(block(PAPER))
            .into();
        }
        if self.width < 790. && self.pane == Pane::Navigation && !reviewing {
            return self.navigation(Fill);
        }
        let mut content = column![self.header()].height(Fill);
        if !self.notice.is_empty() {
            let limit = if self.content_width() < 620. || self.height < 470. {
                26
            } else {
                80
            };
            let (fg, bg) = if self.notice == TAKEOVER_NOTICE {
                (GREEN, PALE)
            } else {
                (AMBER, HONEY)
            };
            let mut note =
                row![label(shortened(&self.notice.replace('\n', " "), limit), 13., fg).width(Fill)]
                    .spacing(8)
                    .align_y(Center);
            if self.closed {
                note = note.push(label("请重新连接", 13., DIM));
            } else if self.notice.chars().count() > limit && !reviewing {
                note = note.push(btn(
                    "展开",
                    Tone::Quiet,
                    Msg::Pane(Pane::Text(self.notice.clone())),
                ));
            }
            content = content.push(
                container(note.push(tool(Glyph::Close, "关闭", Msg::Dismiss)))
                    .width(Fill)
                    .padding([1, 16])
                    .style(block(bg)),
            );
        } else {
            // Keep the composer at the same child index while notices change.
            content = content.push(space::horizontal().height(0));
        }
        content = if let Some(pending) = &self.data.pending {
            content.push(self.review(pending))
        } else if self.pane == Pane::Chat {
            content.push(self.conversation())
        } else {
            content.push(self.panel())
        };
        let center = container(content)
            .height(Fill)
            .width(Fill)
            .style(block(PAPER));
        if !self.has_sidebar() {
            return center.into();
        }
        row![
            self.navigation(RAIL),
            container(space()).width(1).height(Fill).style(block(EDGE)),
            center
        ]
        .height(Fill)
        .width(Fill)
        .into()
    }

    fn navigation(&self, width: impl Into<Length>) -> Ui<'_> {
        let v = &self.data;
        let compact = self.height < 518.;
        let head = row![
            icon(Glyph::Mark, 29., GREEN),
            label("CordiAct", 19., INK).font(BOLD),
            space::horizontal(),
            if self.width < 790. {
                tool(Glyph::Close, "返回对话", Msg::Escape)
            } else {
                tool(Glyph::Panel, "收起侧栏   Ctrl+B", Msg::Sidebar)
            }
        ]
        .spacing(7)
        .align_y(Center);
        let open = button(
            row![
                icon(Glyph::Pencil, 17., GREEN),
                label("新建对话", 15., INK).width(Fill),
                icon(Glyph::Plus, 15., DIM)
            ]
            .align_y(Center)
            .spacing(10),
        )
        .style(style(Tone::Light))
        .padding([10, 11])
        .width(Fill)
        .on_press(Msg::New);
        let link = |g: Glyph, name: &str, key: &str, pane: Pane| {
            let tone = if self.pane == pane {
                Tone::Selected
            } else {
                Tone::Nav
            };
            let entry = row![
                icon(g, 18., tone.fg()),
                label(name, 14., tone.fg()).width(Fill),
                label(key, 12., DIM),
            ]
            .spacing(11)
            .align_y(Center);
            button(entry)
                .width(Fill)
                .padding([9, 11])
                .style(style(tone))
                .on_press(Msg::Pane(pane))
        };
        let mut history = Column::new().spacing(3).width(Fill);
        for session in &v.sessions {
            let current = *session == v.session;
            let tone = if current && self.pane == Pane::Chat {
                Tone::Selected
            } else {
                Tone::Nav
            };
            let entry = row![
                icon(Glyph::Chat, 16., tone.fg()),
                label(shortened(session, 16), 14., tone.fg()).width(Fill)
            ]
            .align_y(Center)
            .spacing(10);
            let resume = if current {
                Msg::Pane(Pane::Chat)
            } else {
                Msg::Send(format!("/resume {session}"))
            };
            let session_button = button(entry)
                .width(Fill)
                .padding([9, 13])
                .style(style(tone))
                .on_press(resume);
            history = history.push(hint(session_button, session));
        }
        let history: Ui<'_> = if compact {
            history.into()
        } else {
            scrollable(history).style(scroll_style).height(Fill).into()
        };
        let project = row![
            icon(Glyph::Folder, 16., DIM),
            label(shortened(&self.project_name(), 13), 13., BODY).width(Fill),
            icon(Glyph::Down, 13., DIM)
        ]
        .spacing(10)
        .align_y(Center);
        let nav = column![
            container(head).padding(Padding::ZERO.left(6)),
            space().height(8),
            open,
            space().height(6),
            link(Glyph::Team, "团队协作", "F2", Pane::Team),
            link(Glyph::Memory, "项目记忆", "F3", Pane::Memory),
            link(Glyph::Clock, "任务记录", "F5", Pane::Details),
            link(Glyph::Box, "插件管理", "", Pane::Plugins),
            container(rule()).padding([10, 6]),
            hint(
                button(project)
                    .style(style(Tone::Nav))
                    .width(Fill)
                    .padding([7, 12])
                    .on_press(Msg::Pane(Pane::Open)),
                "切换项目目录"
            ),
            history,
            link(Glyph::Help, "帮助与命令", "F1", Pane::Help),
            container(rule()).padding([5, 6]),
            link(Glyph::Account, "账号与模型", "", Pane::Account),
        ]
        .width(Fill)
        .spacing(4)
        .padding([13, 12])
        .height(if compact { Length::Shrink } else { Fill });
        let nav: Ui<'_> = if compact {
            scrollable(nav).style(scroll_style).height(Fill).into()
        } else {
            nav.into()
        };
        container(nav)
            .width(width)
            .height(Fill)
            .style(block(NAV))
            .into()
    }
    fn header(&self) -> Ui<'_> {
        let v = &self.data;
        let pending = v.pending.is_some();
        let narrow = self.content_width() < 635.;
        let mut bar = Row::new()
            .align_y(Center)
            .spacing(if narrow { 6 } else { 9 });
        if !self.has_sidebar() && (!pending || self.width >= 970.) {
            bar = bar.push(tool(
                if self.width < 790. {
                    Glyph::Menu
                } else {
                    Glyph::Panel
                },
                "打开侧栏   Ctrl+B",
                Msg::Sidebar,
            ));
        }
        if !narrow {
            let path = row![
                icon(Glyph::Folder, 17., DIM),
                label(shortened(&self.project_name(), 15), 14., DIM)
            ]
            .spacing(8)
            .align_y(Center);
            bar = bar
                .push(if pending {
                    path.into()
                } else {
                    hint(
                        button(path)
                            .padding([6, 5])
                            .style(style(Tone::Quiet))
                            .on_press(Msg::Pane(Pane::Open)),
                        &v.root,
                    )
                })
                .push(icon(Glyph::Chevron, 12., DIM));
        }
        // Keep the session's paint area stable when the first snapshot
        // replaces the empty connecting state on compact displays.
        bar = bar.push(
            container(label(
                shortened(&v.session, if narrow { 10 } else { 17 }),
                15.,
                INK,
            ))
            .width(Fill)
            .style(block(PAPER)),
        );
        let (tone, state) = if self.closed {
            (RED, "连接中断")
        } else if v.session.is_empty() {
            (DIM, "正在连接")
        } else if !v.owner {
            (AMBER, "观察中")
        } else if pending {
            (AMBER, "等待审批")
        } else {
            (GREEN, v.phase.as_str())
        };
        bar = bar
            .push(icon(Glyph::Dot, 11., tone))
            .push(label(shortened(state, 9), 13., tone));
        let (g, tip) = if self.appearance == Appearance::Light {
            (Glyph::Moon, "使用深色   F4")
        } else {
            (Glyph::Sun, "使用浅色   F4")
        };
        bar = bar
            .push(
                container(container(space()).height(16).width(1).style(block(EDGE)))
                    .padding([0, 5]),
            )
            .push(tool(g, tip, Msg::Theme));
        if self.closed {
            bar = bar.push(btn("重新连接", Tone::Primary, Msg::Retry));
        } else if !v.owner && !v.session.is_empty() {
            bar = bar.push(btn("接管", Tone::Primary, Msg::Takeover));
        } else if !pending {
            let mut actions = row![icon(Glyph::Tools, 16., BODY), label("命令", 14., BODY)]
                .spacing(8)
                .align_y(Center);
            if !narrow {
                actions = actions.push(label("Ctrl K", 12., DIM));
            }
            bar = bar.push(
                button(actions)
                    .padding([8, 10])
                    .style(style(Tone::Light))
                    .on_press(Msg::Pane(Pane::Actions)),
            );
        } else {
            bar = bar.push(btn("停止任务", Tone::Stop, Msg::Cancel));
        }
        container(bar)
            .padding([6, if narrow { 12 } else { 20 }])
            .height(if self.height < 470. { 46 } else { 56 })
            .align_y(Center)
            .width(Fill)
            .into()
    }
    fn panel(&self) -> Ui<'_> {
        let v = &self.data;
        let mut body = Column::new().spacing(14).width(Fill);
        let title = match &self.pane {
            Pane::Memory => {
                body = body.push(self.memory_panel());
                "项目记忆"
            }
            Pane::Team => {
                body = body.push(self.team_panel());
                "团队协作"
            }
            Pane::Plugins => {
                body = body.push(self.plugin_panel());
                "插件管理"
            }
            Pane::Account => {
                body = body.push(self.account_panel());
                "账号与模型"
            }
            Pane::Permissions => {
                body = body.push(self.permissions_panel());
                "权限与沙盒"
            }
            Pane::ConfirmFull => {
                body = body.push(self.full_panel());
                "确认完全访问"
            }
            Pane::Reviewer => {
                body = body.push(self.reviewer_panel());
                "独立审批模型"
            }
            Pane::Details => {
                body = body.push(
                    row![
                        label(format!("会话计划  ·  第 {} 版", v.plan.revision), 16., INK)
                            .width(Fill),
                        btn(
                            "编辑计划",
                            Tone::Active,
                            Msg::Fill(v.edit_plan(&v.plan.text))
                        )
                    ]
                    .align_y(Center),
                );
                body = body.push(if v.plan.text.is_empty() {
                    label("尚未保存计划", 14., DIM)
                } else {
                    label(&v.plan.text, 14., INK).line_height(1.5)
                });
                let summary = column![
                    row![
                        label("项目", 14., DIM).width(80),
                        label(&v.root, 14., INK).width(Fill)
                    ]
                    .spacing(8),
                    row![
                        label("模式", 14., DIM).width(80),
                        btn(
                            v.settings.permissions.label(),
                            Tone::Active,
                            Msg::Pane(Pane::Permissions)
                        ),
                        space::horizontal(),
                        btn("会话详情", Tone::Light, Msg::Pane(Pane::Text(v.status())))
                    ]
                    .spacing(8)
                    .align_y(Center),
                ]
                .spacing(6);
                let mut recent =
                    row![label("最近活动", 17., INK), space::horizontal()].align_y(Center);
                if v.earlier_cursor(&v.events).is_some() {
                    recent = recent.push(btn("更早的记录", Tone::Quiet, Msg::Earlier));
                }
                body = body
                    .push(
                        container(summary)
                            .width(Fill)
                            .padding(15)
                            .style(surface(NAV, CLEAR, 12.)),
                    )
                    .push(recent);
                for e in v.events.iter().rev() {
                    body = body.push(self.event(e));
                }
                "任务记录"
            }
            Pane::Actions => "命令面板",
            Pane::Help => {
                body = body.push(self.help_panel());
                "帮助与命令"
            }
            Pane::History => {
                if v.earlier_cursor(&self.history).is_some() {
                    body = body.push(btn("更早的记录", Tone::Light, Msg::Earlier));
                }
                for e in &self.history {
                    body = body.push(self.event(e));
                }
                "历史记录"
            }
            Pane::Login => {
                if let Some(url) = self.link.login_link() {
                    body = body
                        .push(label("在与底座同机的浏览器中打开。仅供本次登录，请勿分享。复制的链接可能保留在系统剪贴板历史中。",14.,AMBER))
                        .push(btn(if self.copied("login"){"已复制"}else{"复制授权链接"}, Tone::Light, Msg::CopyLogin))
                        .push(code(url));
                } else {
                    body = body.push(label("请先在此客户端发起登录。", 14., DIM));
                }
                body = body.push(btn("返回账号与模型", Tone::Quiet, Msg::Pane(Pane::Account)));
                "授权链接"
            }
            Pane::Text(s) => {
                body = body.push(item(
                    Glyph::Copy,
                    if self.copied("") {
                        "已复制"
                    } else {
                        "复制内容"
                    },
                    Tone::Light,
                    Msg::Copy(s.clone()),
                ));
                for portion in crate::conversation::pages(s) {
                    body = body.push(code(portion));
                }
                "详情"
            }
            Pane::Open => {
                let submit = Msg::Send(format!("/open {}", self.open));
                body = body
                    .push(label("输入 Linux 项目目录的绝对路径", 14., DIM))
                    .push(
                        text_input("/home/cordi/…", &self.open)
                            .id("workspace")
                            .on_input(Msg::Open)
                            .on_submit(submit.clone())
                            .style(input_style)
                            .padding(13),
                    )
                    .push(btn("打开项目", Tone::Primary, submit))
                    .push(rule())
                    .push(label(
                        "已有会话按项目目录区分。切换项目不会迁移正在执行的任务。",
                        14.,
                        DIM,
                    ));
                "切换工作区"
            }
            _ => "会话",
        };
        let narrow = self.content_width() < 650. || self.height < 480.;
        let head = row![
            label(title, if narrow { 20. } else { 23. }, INK),
            space::horizontal(),
            btn(
                if matches!(self.pane, Pane::ConfirmFull | Pane::Reviewer) {
                    "返回权限    Esc"
                } else {
                    "返回对话    Esc"
                },
                Tone::Quiet,
                Msg::Escape
            )
        ]
        .align_y(Center);
        let pane: Ui<'_> = if self.pane == Pane::Actions {
            self.actions()
        } else {
            // Give the software renderer a full damage rectangle when
            // switching from a sparse conversation to a scrolled panel.
            scrollable(
                container(body)
                    .style(block(PAPER))
                    .width(Fill)
                    .padding(Padding::ZERO.right(12).bottom(16)),
            )
            .style(scroll_style)
            .id("panel")
            .height(Fill)
            .into()
        };
        container(
            column![container(head).width(Fill).style(block(PAPER)), pane]
                .width(Fill)
                .max_width(890)
                .height(Fill)
                .spacing(if narrow { 10 } else { 18 }),
        )
        .center_x(Fill)
        .height(Fill)
        .style(block(PAPER))
        .padding(if narrow { [5, 16] } else { [12, 32] })
        .into()
    }
}
