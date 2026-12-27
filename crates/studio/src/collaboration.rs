//! Each control issues a normal user command. The server remains the source
//! of truth for permissions, note visibility, queue state, and approval.
use crate::{Msg, Pane, Studio, design::*};
use cordiact_protocol::{Provider, TeamView};
use iced::{
    Alignment::Center,
    Fill, Theme,
    widget::{Column, column, container, progress_bar, row, space, toggler},
};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TeamTab {
    Tasks,
    Members,
    Messages,
}

fn fill(command: impl Into<String>) -> Msg {
    Msg::Fill(command.into())
}
fn send(command: impl Into<String>) -> Msg {
    Msg::Send(command.into())
}
fn manage(command: impl Into<String>) -> Msg {
    Msg::Manage(command.into())
}

fn inactive(name: &str) -> Ui<'static> {
    column![
        label(
            format!("{name} 暂不可用。检查发行插件、依赖和组合权限后再试。"),
            15.,
            DIM
        ),
        item(
            Glyph::Box,
            "检查插件",
            Tone::Light,
            Msg::Pane(Pane::Plugins)
        )
    ]
    .spacing(14)
    .into()
}
fn line(value: &str, len: usize) -> String {
    shortened(&value.replace('\n', " "), len)
}

fn switch(name: &'static str, on: bool, cmd: &'static str, idle: bool) -> Ui<'static> {
    toggler(on)
        .label(name)
        .size(21)
        .text_size(14)
        .spacing(9)
        .on_toggle_maybe(idle.then_some(move |new| {
            manage(format!("/memory {cmd} {}", if new { "on" } else { "off" }))
        }))
        .style(move |theme: &Theme, status| {
            let mut s = toggler::default(theme, status);
            let fill = if matches!(status, toggler::Status::Hovered { .. }) {
                if on { GREEN } else { DIM }
            } else if on {
                PRIMARY
            } else {
                HAIRLINE
            };
            s.background = fill.get(theme).into();
            s.foreground = if on { ON_PRIMARY } else { PAPER }.get(theme).into();
            s.text_color = Some(BODY.get(theme));
            s
        })
        .into()
}

impl Studio {
    pub fn memory_panel(&self) -> Ui<'static> {
        let v = &self.data;
        let Some(m) = v.memory.as_ref().filter(|_| v.allows("memory")) else {
            return inactive("记忆插件");
        };
        let idle = v.owner && v.turn.is_none();
        let active = m.enabled || m.learn == "auto";
        let narrow = self.content_width() < 650.;
        let offline = v.settings.provider == Provider::Offline;
        let model = match m.model.as_str() {
            "current" if offline => "本地提取".to_owned(),
            "current" => "跟随当前模型".into(),
            "local" => "仅本地提取".into(),
            name => line(name, 24),
        };
        let state = if !active {
            "已关闭"
        } else if m.chat == "off" {
            "本会话停用"
        } else if m.chat == "read" {
            "本会话仅回忆"
        } else {
            "已开启"
        };
        let mut header = row![
            icon(Glyph::Memory, 21., if active { GREEN } else { DIM }),
            label(state, 17., INK),
            label(
                format!(
                    "{}  ·  {model}",
                    line(&v.billing(), if narrow { 10 } else { 28 })
                ),
                13.,
                DIM
            )
            .width(Fill)
        ]
        .spacing(10)
        .align_y(Center);
        if idle {
            header = header.push(item(
                Glyph::Settings,
                if self.memory_settings {
                    "收起设置"
                } else {
                    "设置"
                },
                if self.memory_settings {
                    Tone::Active
                } else {
                    Tone::Quiet
                },
                Msg::MemorySettings,
            ));
            header = header.push(if active {
                btn("关闭记忆", Tone::Light, manage("/memory off"))
            } else {
                btn("开启记忆", Tone::Primary, manage("/memory on"))
            });
        }
        let note = if offline {
            "未选择模型时，只从你的原文提取明确偏好和项目约定。切换到在线模型后，记忆单独保存。"
        } else if m.model == "local" {
            "自动生成仅在本地提取原文。开启回忆后，会将相关条目发给当前模型。"
        } else {
            "回忆会将相关条目发给当前模型。自动生成直接保存，每轮最多额外请求两次，可能计费。"
        };
        let mut controls = row![
            switch("回忆", m.enabled, "use", idle),
            switch("自动生成", m.learn == "auto", "learn", idle),
            space::horizontal(),
        ]
        .spacing(22)
        .align_y(Center);
        if !narrow {
            controls = controls.push(label(m.activity(), 13., DIM));
        }
        let mut status = column![header, label(note, 14., BODY).line_height(1.55), controls]
            .width(Fill)
            .spacing(14);
        if narrow {
            status = status.push(label(m.activity(), 13., DIM));
        }
        if self.memory_settings && idle {
            let choice = |name: &str, selected: bool, cmd: &str| {
                btn(
                    name,
                    if selected { Tone::Active } else { Tone::Quiet },
                    manage(cmd),
                )
                .padding([7, 10])
            };
            status = status
                .push(rule())
                .push(
                    row![
                        label("生成方式", 14., DIM).width(76),
                        choice("当前模型", m.model == "current", "/memory model current"),
                        choice("仅本地", m.model == "local", "/memory model local"),
                        if offline {
                            btn("选择模型", Tone::Light, Msg::Pane(Pane::Account))
                        } else {
                            btn("指定模型", Tone::Light, fill("/memory model "))
                        },
                    ]
                    .spacing(6)
                    .align_y(Center),
                )
                .push(
                    row![
                        label("本次对话", 14., DIM).width(76),
                        choice("跟随项目", m.chat == "default", "/memory chat default"),
                        choice("仅回忆", m.chat == "read", "/memory chat read"),
                        choice("停用", m.chat == "off", "/memory chat off"),
                    ]
                    .spacing(6)
                    .align_y(Center),
                )
                .push(
                    label(
                        "记忆按项目目录和推理路线隔离。切换账号或 API 地址后，显示对应范围的记录。",
                        13.,
                        DIM,
                    )
                    .line_height(1.5),
                );
        }
        let mut body = column![
            container(status)
                .width(Fill)
                .padding([16, 18])
                .style(surface(NAV, CLEAR, 14.))
        ]
        .spacing(16)
        .width(Fill);
        if !idle {
            return body
                .push(label(
                    if v.owner {
                        "正在处理，请稍候…"
                    } else {
                        "接管后可查看和管理记忆原文。"
                    },
                    14.,
                    DIM,
                ))
                .into();
        }
        let actions = row![
            label(format!("已保存  {}", m.saved), 17., INK).width(Fill),
            item(Glyph::Search, "搜索", Tone::Quiet, fill("/memory search ")),
            btn("回忆预览", Tone::Quiet, fill("/memory recall ")),
            btn("全部记录", Tone::Quiet, manage("/memory list")),
            item(Glyph::Plus, "记一条", Tone::Light, fill("/remember "))
        ]
        .align_y(Center)
        .spacing(if narrow { 1 } else { 6 });
        body = body.push(actions);
        if v.memory_notes.is_empty() {
            let hint = if m.saved == 0 {
                "还没有记录。可以先记下测试命令，或开启记忆，让新对话沿用项目约定。"
            } else {
                "选择「全部记录」，重新读取这个项目的记忆。"
            };
            body = body
                .push(rule())
                .push(label(hint, 14., DIM).line_height(1.6));
        }
        for n in &v.memory_notes {
            let source = match n.origin.as_str() {
                "model" => "模型生成",
                "user" => "本地提取",
                "legacy" => "旧版草稿，不参与回忆",
                _ => "手动记录",
            };
            let mut meta = row![
                tag(
                    source,
                    if n.origin == "manual" { BLUE } else { GREEN },
                    if n.origin == "manual" { SKY } else { PALE }
                ),
                label(
                    format!(
                        "#{}  ·  {}",
                        n.id,
                        line(&n.source, if narrow { 12 } else { 26 })
                    ),
                    13.,
                    DIM
                )
                .width(Fill),
            ]
            .spacing(8)
            .align_y(Center);
            if !narrow {
                meta = meta.push(label(format!("已用 {} 次", n.hits), 13., DIM));
            }
            if n.origin != "legacy" {
                meta = meta.push(
                    item(
                        Glyph::Pin,
                        if n.pinned { "取消置顶" } else { "置顶" },
                        if n.pinned { Tone::Active } else { Tone::Quiet },
                        manage(format!(
                            "/memory {} {}",
                            if n.pinned { "unpin" } else { "pin" },
                            n.id
                        )),
                    )
                    .padding([6, 8]),
                );
            }
            meta = meta
                .push(tool(
                    Glyph::Pencil,
                    "编辑",
                    fill(format!("/memory edit {} {}", n.id, n.text)),
                ))
                .push(tool(
                    Glyph::Minus,
                    "遗忘这条记忆",
                    fill(format!("/forget {}", n.id)),
                ))
                .push(tool(
                    Glyph::UpRight,
                    "查看来源",
                    send(format!("/memory show {}", n.id)),
                ));
            body = body.push(rule()).push(
                column![label(&n.text, 16., INK).width(Fill).line_height(1.55), meta].spacing(6),
            );
        }
        body.into()
    }

    pub fn team_panel(&self) -> Ui<'static> {
        let v = &self.data;
        if !v.allows("team") {
            return inactive("团队插件");
        }
        let Some(b) = &v.team else {
            return self.create_team();
        };
        let idle = v.owner && v.turn.is_none();
        let narrow = self.content_width() < 650.;
        let mut top = row![label(&b.goal, 18., INK).line_height(1.45).width(Fill)]
            .align_y(Center)
            .spacing(9);
        if idle {
            top = top.push(btn("汇总", Tone::Light, send("/team summary")));
            if b.tasks
                .iter()
                .any(|t| matches!(t.status.as_str(), "pending" | "blocked"))
            {
                top = top.push(item(
                    Glyph::Run,
                    "开始执行",
                    Tone::Primary,
                    manage("/team run"),
                ));
            }
        } else if v.owner {
            top = top.push(item(Glyph::Stop, "停止本轮", Tone::Stop, Msg::Cancel));
        }
        let done = b.tasks.iter().filter(|t| t.status == "done").count();
        let mut summary = column![
            top,
            row![
                label(b.counts(), 14., GREEN),
                space::horizontal(),
                label(
                    shortened(&v.billing(), if narrow { 12 } else { 32 }),
                    13.,
                    DIM
                ),
            ]
            .align_y(Center)
        ]
        .spacing(13)
        .width(Fill);
        if !b.tasks.is_empty() {
            let progress = progress_bar(0.0..=b.tasks.len() as f32, done as f32)
                .girth(5)
                .style(|t: &Theme| progress_bar::Style {
                    background: EDGE.get(t).into(),
                    bar: PRIMARY.get(t).into(),
                    border: outline(iced::Color::TRANSPARENT, 5.),
                });
            summary = summary.push(progress);
        }
        let tab = |name: &str, number: usize, target: TeamTab| {
            btn(
                format!("{name}  {number}"),
                if self.team_tab == target {
                    Tone::Active
                } else {
                    Tone::Quiet
                },
                Msg::TeamTab(target),
            )
            .padding([8, 10])
        };
        let mut tabs = row![
            tab("任务", b.tasks.len(), TeamTab::Tasks),
            tab("队友", b.members.len(), TeamTab::Members),
            tab("消息", b.messages.len(), TeamTab::Messages),
            space::horizontal(),
        ]
        .align_y(Center)
        .spacing(5);
        if v.owner {
            if self.team_tab == TeamTab::Messages || !idle {
                tabs = tabs.push(item(
                    Glyph::Chat,
                    "广播",
                    Tone::Light,
                    fill("/team msg all "),
                ));
            } else if self.team_tab == TeamTab::Tasks {
                tabs = tabs.push(item(
                    Glyph::Plus,
                    "添加任务",
                    Tone::Light,
                    fill("/team task "),
                ));
            } else {
                tabs = tabs.push(item(
                    Glyph::Plus,
                    "添加队友",
                    Tone::Light,
                    fill("/team add "),
                ));
            }
        }
        let content = match self.team_tab {
            TeamTab::Tasks => self.tasks(b, idle),
            TeamTab::Members => self.roster(b, idle),
            TeamTab::Messages => self.messages(b, idle),
        };
        let mut body = column![
            container(summary)
                .padding([16, 18])
                .width(Fill)
                .style(surface(NAV, CLEAR, 14.)),
            tabs,
            content
        ]
        .spacing(14)
        .width(Fill);
        if idle {
            body = body.push(rule()).push(
                row![
                    item(Glyph::Slash, "团队命令", Tone::Quiet, send("/team help")),
                    space::horizontal(),
                    btn("关闭团队", Tone::Quiet, fill("/team close --confirm"))
                ]
                .align_y(Center),
            );
        }
        body.into()
    }
    fn create_team(&self) -> Ui<'static> {
        let offline = self.data.settings.provider == Provider::Offline;
        let info=column![
            row![icon(Glyph::Team,24.,GREEN),label("把目标分给几位队友",19.,INK)].spacing(10).align_y(Center),
            label("每位队友使用独立上下文，任务板跟踪依赖和结果。每次最多并行两项，写文件和执行命令仍需逐项审批。",15.,BODY).line_height(1.6),
            label(if offline{"离线也能手动组队。选择模型后，还可以让负责人规划分工或自动执行并汇总。"}
                else{"规划分工后可以先审阅任务。自动协作会继续执行并汇总，可能产生多次模型费用。"},14.,DIM).line_height(1.6)
        ].width(Fill).spacing(11);
        let mut body = column![
            container(info)
                .width(Fill)
                .padding(19)
                .style(surface(NAV, CLEAR, 14.))
        ]
        .spacing(16);
        if !self.data.owner {
            return body.push(label("接管对话后可创建团队。", 14., DIM)).into();
        }
        let mut actions = row![].spacing(8);
        if offline {
            actions = actions
                .push(item(
                    Glyph::Plus,
                    "手动建队",
                    Tone::Primary,
                    fill("/team new "),
                ))
                .push(item(
                    Glyph::Model,
                    "选择模型",
                    Tone::Light,
                    Msg::Pane(Pane::Account),
                ));
        } else {
            actions = actions
                .push(btn("规划分工", Tone::Primary, fill("/team plan ")))
                .push(btn("自动协作", Tone::Light, fill("/team auto ")))
                .push(btn("手动建队", Tone::Light, fill("/team new ")));
        }
        body = body
            .push(actions)
            .push(rule())
            .push(label("试试这组只读任务", 17., INK))
            .push(label(
                "依次选取命令，按 Enter 提交。你也可以先修改任务。",
                14.,
                DIM,
            ));
        for cmd in [
            "/team new 检查项目结构和测试覆盖",
            "/team add docs --plan 核对项目结构",
            "/team add tests --plan 阅读测试",
            "/team task docs /inspect",
            "/team task tests /search test",
            "/team run",
        ] {
            body = body.push(
                iced::widget::button(
                    row![code(cmd).width(Fill), icon(Glyph::UpRight, 16., GREEN)].align_y(Center),
                )
                .width(Fill)
                .style(style(Tone::Flat))
                .on_press(fill(cmd)),
            );
        }
        body.into()
    }
    fn tasks(&self, b: &TeamView, idle: bool) -> Ui<'static> {
        let mut body = Column::new().width(Fill).spacing(12);
        if b.tasks.is_empty() {
            body = body.push(label(
                if b.members.is_empty() {
                    "先到「队友」里添加成员，再分配任务。"
                } else {
                    "还没有任务，可以指定队友或让空闲队友认领。"
                },
                14.,
                DIM,
            ));
        }
        for t in &b.tasks {
            let (color, bg) = match t.status.as_str() {
                "running" => (BLUE, SKY),
                "done" => (GREEN, PALE),
                "failed" | "interrupted" => (RED, ROSE),
                "blocked" => (AMBER, HONEY),
                _ => (BODY, NAV),
            };
            let mut top = row![
                label(format!("#{}", t.number), 13., DIM).font(MONO),
                label(&t.text, 16., INK).width(Fill).line_height(1.45),
                tag(t.label(), color, bg)
            ]
            .align_y(Center)
            .spacing(11);
            if self.data.owner && matches!(t.status.as_str(), "pending" | "blocked" | "running") {
                top = top.push(
                    btn(
                        "取消",
                        Tone::Quiet,
                        manage(format!("/team cancel {}", t.number)),
                    )
                    .padding([5, 8]),
                );
            }
            if idle && matches!(t.status.as_str(), "failed" | "cancelled" | "interrupted") {
                top = top.push(
                    btn(
                        "重新排队",
                        Tone::Light,
                        manage(format!("/team retry {}", t.number)),
                    )
                    .padding([5, 8]),
                );
            }
            if idle && !t.result.is_empty() {
                top = top.push(
                    btn(
                        "结果",
                        Tone::Quiet,
                        send(format!("/team show {}", t.number)),
                    )
                    .padding([5, 8]),
                );
            }
            let mut detail = row![
                icon(Glyph::Account, 15., DIM),
                label(
                    if t.owner == "*" {
                        "等待认领"
                    } else {
                        &t.owner
                    },
                    13.,
                    BODY
                )
            ]
            .align_y(Center)
            .spacing(8);
            if !t.after.is_empty() {
                let after = t
                    .after
                    .iter()
                    .map(|i| format!("#{i}"))
                    .collect::<Vec<_>>()
                    .join("、");
                detail = detail.push(label(format!("依赖 {after}"), 13., DIM));
            }
            if !t.result.is_empty() {
                detail = detail.push(
                    label(
                        line(&t.result, if self.content_width() < 650. { 13 } else { 35 }),
                        13.,
                        DIM,
                    )
                    .width(Fill),
                );
            }
            body = body.push(rule()).push(column![top, detail].spacing(7));
        }
        body.into()
    }
    fn roster(&self, b: &TeamView, idle: bool) -> Ui<'static> {
        let mut body = Column::new().width(Fill).spacing(14);
        if b.members.is_empty() {
            body = body.push(label(
                "还没有队友。添加一位队友，说明名字和职责。",
                14.,
                DIM,
            ));
        }
        for m in &b.members {
            let running = b
                .tasks
                .iter()
                .find(|t| t.owner == m.name && t.status == "running");
            let (state, fg, bg) = if m.stopped {
                ("停用".into(), DIM, NAV)
            } else if let Some(t) = running {
                (format!("执行 #{}", t.number), GREEN, PALE)
            } else {
                ("空闲".into(), BLUE, SKY)
            };
            let avatar = container(
                label(
                    m.name.chars().take(1).collect::<String>().to_uppercase(),
                    16.,
                    fg,
                )
                .font(BOLD),
            )
            .center(36)
            .style(surface(bg, CLEAR, 18.));
            let mut member = row![
                avatar,
                column![
                    label(&m.name, 16., INK).font(BOLD),
                    label(
                        format!(
                            "{}  ·  {}",
                            if m.plan { "只读" } else { "跟随对话" },
                            line(&m.role, 36)
                        ),
                        13.,
                        DIM
                    )
                    .line_height(1.45)
                ]
                .width(Fill)
                .spacing(4),
                tag(state, fg, bg)
            ]
            .align_y(Center)
            .spacing(12);
            if self.data.owner {
                member = member.push(btn(
                    "私信",
                    Tone::Light,
                    fill(format!("/team msg {} ", m.name)),
                ));
                if !m.stopped || idle {
                    member = member.push(btn(
                        if m.stopped { "恢复" } else { "停用" },
                        Tone::Quiet,
                        manage(format!(
                            "/team {} {}",
                            if m.stopped { "start" } else { "stop" },
                            m.name
                        )),
                    ));
                }
            }
            body = body.push(rule()).push(member);
        }
        body.into()
    }
    fn messages(&self, b: &TeamView, idle: bool) -> Ui<'static> {
        let mut body = Column::new().spacing(14).width(Fill);
        if b.messages.is_empty() {
            body = body.push(label("团队还没有消息。", 14., DIM));
        }
        for m in b.messages.iter().rev() {
            body = body.push(rule()).push(
                column![
                    row![
                        label(&m.from, 14., GREEN),
                        icon(Glyph::Arrow, 14., DIM),
                        label(&m.to, 14., BODY),
                        space::horizontal(),
                        label(format!("#{}", m.seq), 13., DIM)
                    ]
                    .align_y(Center)
                    .spacing(8),
                    label(&m.text, 15., INK).width(Fill).line_height(1.55)
                ]
                .spacing(8),
            );
        }
        if idle {
            body = body.push(item(
                Glyph::Clock,
                "消息记录",
                Tone::Light,
                send("/team messages"),
            ));
        }
        body.into()
    }
}
