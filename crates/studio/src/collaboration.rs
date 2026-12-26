//! Views only issue the same user commands as the terminal. There is no
//! alternative approval or persistence path in the graphical workbench.
use crate::{Msg, Pane, Studio, design::*};
use iced::{
    Alignment::Center,
    Fill,
    widget::{Column, column, container, row, space},
};

fn card(body: Column<'static, Msg>) -> Ui<'static> {
    container(body.width(Fill).spacing(9))
        .padding(15)
        .width(Fill)
        .style(|_| surface(WHITE, EDGE, 11.))
        .into()
}
fn fill(command: impl Into<String>) -> Msg {
    Msg::Fill(command.into())
}
fn send(command: impl Into<String>) -> Msg {
    Msg::Send(command.into())
}
fn inactive(name: &str) -> Ui<'static> {
    column![
        label(
            format!("{name} 暂不可用。请检查发行插件、依赖和组合权限。"),
            14.,
            DIM
        ),
        btn("检查插件", Tone::Light, Msg::Pane(Pane::Plugins))
    ]
    .spacing(14)
    .into()
}
fn line(value: &str, len: usize) -> String {
    let s = value.replace('\n', " ");
    if s.chars().count() <= len {
        s
    } else {
        format!("{}…", s.chars().take(len).collect::<String>())
    }
}

impl Studio {
    pub fn memory_panel(&self) -> Ui<'static> {
        let v = &self.data;
        let Some(m) = &v.memory else {
            return inactive("memory");
        };
        if !v.allows("memory") {
            return inactive("memory");
        }
        let idle = v.owner && v.turn.is_none();
        let mut body = Column::new().width(Fill).spacing(14);
        let mut status=column![
            row![icon(Glyph::Memory,21.,GREEN),label(m.label(),15.,GREEN)].spacing(9).align_y(Center),
            label(format!("同一项目与推理路线共享  ·  {}",v.billing()),14.,INK),
            label("回忆会把选中的条目交给当前模型。自动学习只收录用户原文，模型建议始终待审。不要记录密钥。",13.,DIM).line_height(1.5),
        ];
        if idle {
            let use_label = if m.enabled {
                "关闭回忆"
            } else {
                "开启回忆"
            };
            let use_cmd = if m.enabled {
                "/memory use off"
            } else {
                "/memory use on"
            };
            status = status.push(
                row![
                    btn(use_label, Tone::Light, send(use_cmd)),
                    btn(
                        "先审核",
                        if m.learn == "review" {
                            Tone::Active
                        } else {
                            Tone::Light
                        },
                        send("/memory learn review")
                    ),
                    btn(
                        "自动学习",
                        if m.learn == "auto" {
                            Tone::Active
                        } else {
                            Tone::Light
                        },
                        send("/memory learn auto")
                    ),
                    btn(
                        "停止学习",
                        if m.learn == "off" {
                            Tone::Active
                        } else {
                            Tone::Light
                        },
                        send("/memory learn off")
                    ),
                ]
                .spacing(6),
            );
            status = status.push(
                row![
                    label("本会话", 13., DIM),
                    btn(
                        "跟随项目",
                        if m.chat == "default" {
                            Tone::Active
                        } else {
                            Tone::Quiet
                        },
                        send("/memory chat default")
                    ),
                    btn(
                        "仅回忆",
                        if m.chat == "read" {
                            Tone::Active
                        } else {
                            Tone::Quiet
                        },
                        send("/memory chat read")
                    ),
                    btn(
                        "停用",
                        if m.chat == "off" {
                            Tone::Active
                        } else {
                            Tone::Quiet
                        },
                        send("/memory chat off")
                    ),
                ]
                .spacing(5)
                .align_y(Center),
            );
        }
        body = body.push(card(status));
        if !idle {
            return body
                .push(label(
                    if v.owner {
                        "正在处理任务…"
                    } else {
                        "接管会话后可查看和管理记忆原文。"
                    },
                    14.,
                    DIM,
                ))
                .into();
        }
        body = body.push(
            row![
                btn("记一条", Tone::Primary, fill("/remember ")),
                btn("搜索", Tone::Light, fill("/memory search ")),
                btn("回忆预览", Tone::Light, fill("/memory recall ")),
                btn("全部记录", Tone::Quiet, send("/memory list"))
            ]
            .spacing(7),
        );
        if v.memory_notes.is_empty() {
            let hint = if m.saved + m.pending == 0 {
                "这里还没有记忆。可先记下本项目的测试命令或交流偏好。"
            } else {
                "点「全部记录」重新读取当前范围的记忆。"
            };
            body = body.push(label(hint, 14., DIM));
        }
        for n in &v.memory_notes {
            let source = match n.origin.as_str() {
                "model" => "模型建议",
                "user" => "用户原文",
                _ => "手动",
            };
            let (tag, color) = if n.pending {
                ("待审核", AMBER)
            } else if n.pinned {
                ("已置顶", GREEN)
            } else {
                ("已保存", DIM)
            };
            let mut actions = if n.pending {
                row![
                    btn(
                        "采纳",
                        Tone::Primary,
                        send(format!("/memory accept {}", n.id))
                    ),
                    btn(
                        "拒绝",
                        Tone::Light,
                        send(format!("/memory reject {}", n.id))
                    )
                ]
            } else {
                row![
                    btn(
                        if n.pinned { "取消置顶" } else { "置顶" },
                        Tone::Light,
                        send(format!(
                            "/memory {} {}",
                            if n.pinned { "unpin" } else { "pin" },
                            n.id
                        ))
                    ),
                    btn("遗忘", Tone::Quiet, fill(format!("/forget {}", n.id)))
                ]
            };
            actions = actions
                .push(btn(
                    if n.pending {
                        "修改后保存"
                    } else {
                        "编辑"
                    },
                    Tone::Quiet,
                    fill(format!("/memory edit {} {}", n.id, n.text)),
                ))
                .push(space::horizontal())
                .push(btn(
                    "来源",
                    Tone::Quiet,
                    send(format!("/memory show {}", n.id)),
                ));
            body = body.push(card(column![
                row![
                    label(format!("#{}  {tag}", n.id), 14., color),
                    label(format!("{source}  ·  {}", line(&n.source, 24)), 13., DIM).width(Fill),
                    label(format!("已用 {} 次", n.hits), 13., DIM)
                ]
                .spacing(11)
                .align_y(Center),
                label(&n.text, 15., INK).line_height(1.5),
                actions.spacing(5)
            ]));
        }
        body.into()
    }

    pub fn team_panel(&self) -> Ui<'static> {
        let v = &self.data;
        if !v.allows("team") {
            return inactive("team");
        }
        let idle = v.owner && v.turn.is_none();
        let mut body = Column::new().spacing(10).width(Fill);
        let Some(b) = &v.team else {
            body=body.push(card(column![
                label("把任务分给独立工作的队友",18.,INK),
                label("每个队友有独立上下文。共享任务板跟踪依赖与结果，最多同时执行两项。写入和命令仍需逐项审批。",14.,DIM).line_height(1.55),
                label("负责人可先提出分工，由你核对后执行。自动协作还会执行任务并汇总，产生多次模型请求。",14.,DIM).line_height(1.55),
                row![btn("规划分工",Tone::Primary,fill("/team plan ")),btn("自动协作",Tone::Light,fill("/team auto ")),
                    btn("手动建队",Tone::Light,fill("/team new "))].spacing(8),
            ])).push(label("离线也可手动试用",16.,INK))
            .push(label("先创建目标，再添加队友和任务。用 /team run 启动。",14.,DIM))
            .push(label("/team new 项目检查\n/team add docs --plan 结构核对\n/team add tests --plan 阅读测试\n/team task docs /inspect\n/team task tests /search test\n/team run",14.,GREEN).line_height(1.6));
            return body.into();
        };
        let mut top = column![
            label(&b.goal, 18., INK),
            label(format!("{}  ·  {}", b.counts(), v.billing()), 14., GREEN),
        ];
        if idle {
            top = top.push(
                row![
                    btn("开始执行", Tone::Primary, send("/team run")),
                    btn("添加队友", Tone::Light, fill("/team add ")),
                    btn("添加任务", Tone::Light, fill("/team task ")),
                    btn("汇总", Tone::Light, send("/team summary")),
                ]
                .spacing(6),
            );
        } else if v.owner {
            top = top.push(
                row![
                    btn("广播消息", Tone::Light, fill("/team msg all ")),
                    btn("停止本轮", Tone::Stop, Msg::Cancel)
                ]
                .spacing(7),
            )
        }
        body = body.push(card(top));
        if !b.members.is_empty() {
            let mut roster = Column::new();
            for m in &b.members {
                let running = b
                    .tasks
                    .iter()
                    .find(|t| t.owner == m.name && t.status == "running");
                let state = if m.stopped {
                    "停用".into()
                } else if let Some(t) = running {
                    format!("执行 #{}", t.number)
                } else {
                    "空闲".into()
                };
                let mut member = row![
                    icon(Glyph::Dot, 12., if running.is_some() { GREEN } else { DIM }),
                    label(&m.name, 15., INK).font(BOLD),
                    label(
                        format!(
                            "{} · {}",
                            if m.plan { "只读" } else { "跟随会话" },
                            line(&m.role, 32)
                        ),
                        13.,
                        DIM
                    )
                    .width(Fill),
                    label(state, 13., if running.is_some() { GREEN } else { DIM })
                ]
                .spacing(9)
                .align_y(Center);
                if v.owner {
                    member = member.push(
                        btn("消息", Tone::Active, fill(format!("/team msg {} ", m.name)))
                            .padding([5, 9]),
                    );
                    if !m.stopped || idle {
                        member = member.push(
                            btn(
                                if m.stopped { "恢复" } else { "停用" },
                                Tone::Quiet,
                                send(format!(
                                    "/team {} {}",
                                    if m.stopped { "start" } else { "stop" },
                                    m.name
                                )),
                            )
                            .padding([5, 9]),
                        );
                    }
                }
                roster = roster.push(member);
            }
            body = body.push(card(roster));
        }
        body = body.push(
            row![
                label("共享任务板", 16., INK),
                space::horizontal(),
                btn("广播", Tone::Quiet, fill("/team msg all "))
            ]
            .align_y(Center),
        );
        for t in &b.tasks {
            let color = match t.status.as_str() {
                "running" | "done" => GREEN,
                "failed" | "interrupted" => RED,
                "blocked" => AMBER,
                _ => DIM,
            };
            let mut top = row![
                label(format!("#{}  {}", t.number, t.label()), 14., color),
                label(
                    if t.owner == "*" {
                        "空闲队友认领"
                    } else {
                        &t.owner
                    },
                    14.,
                    INK
                ),
                space::horizontal()
            ]
            .align_y(Center)
            .spacing(10);
            if !t.after.is_empty() {
                top = top.push(label(format!("依赖 {:?}", t.after), 13., DIM));
            }
            if v.owner && matches!(t.status.as_str(), "pending" | "blocked" | "running") {
                top = top.push(
                    btn(
                        "取消",
                        Tone::Quiet,
                        send(format!("/team cancel {}", t.number)),
                    )
                    .padding([4, 8]),
                );
            }
            if idle && matches!(t.status.as_str(), "failed" | "cancelled" | "interrupted") {
                top = top.push(
                    btn(
                        "重新排队",
                        Tone::Light,
                        send(format!("/team retry {}", t.number)),
                    )
                    .padding([4, 8]),
                );
            }
            if idle && !t.result.is_empty() {
                top = top.push(
                    btn(
                        "结果",
                        Tone::Quiet,
                        send(format!("/team show {}", t.number)),
                    )
                    .padding([4, 8]),
                );
            }
            let mut item = column![top, label(&t.text, 15., INK).line_height(1.45)];
            if !t.result.is_empty() {
                item = item.push(label(line(&t.result, 150), 13., DIM).line_height(1.4));
            }
            body = body.push(card(item));
        }
        if !b.messages.is_empty() {
            body = body.push(label("最近消息", 16., INK));
            for m in b.messages.iter().rev() {
                body = body.push(
                    row![
                        label(format!("{} → {}", m.from, m.to), 13., GREEN),
                        label(&m.text, 14., INK).width(Fill)
                    ]
                    .spacing(12),
                );
            }
        }
        if idle {
            body = body.push(
                row![
                    btn("消息记录", Tone::Light, send("/team messages")),
                    btn("更多命令", Tone::Quiet, send("/team help")),
                    space::horizontal(),
                    btn("关闭团队", Tone::Quiet, fill("/team close --confirm"))
                ]
                .spacing(6),
            );
        }
        body.into()
    }
}
