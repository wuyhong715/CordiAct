use super::{Msg, Pane, Studio, design::*};
use cordiact_protocol::{Approval, Event, Mode, PLAN_NOTICE, Provider, event_title};
use iced::{
    Alignment::Center,
    Color, Fill, Font, Length, color,
    keyboard::{Key, key::Named},
    widget::{
        self, Column, Row, button, column, container, row, scrollable, space, text, text_editor,
        text_input,
    },
};

fn shortened(s: &str, count: usize) -> String {
    if s.chars().count() <= count {
        return s.to_owned();
    }
    format!("{}…", s.chars().take(count).collect::<String>())
}
fn code(s: impl Into<String>) -> widget::Text<'static> {
    label(s, 13., INK).font(Font::MONOSPACE).line_height(1.55)
}
fn rule() -> Ui<'static> {
    container(space())
        .width(Fill)
        .height(1)
        .style(|_| block(EDGE))
        .into()
}
fn top_icon(g: Glyph, m: Msg) -> Ui<'static> {
    button(icon(g, 17., DIM))
        .padding(7)
        .style(style(Tone::Quiet))
        .on_press(m)
        .into()
}
fn badge<'a>(s: impl Into<String>, fg: Color, bg: Color) -> Ui<'a> {
    container(label(s, 12., fg))
        .padding([4, 9])
        .style(move |_| surface(bg, Color::TRANSPARENT, 6.))
        .into()
}
fn pane_heading(title: &str) -> Ui<'static> {
    row![
        label(title, 20., INK),
        space::horizontal(),
        btn("返回会话", Tone::Light, Msg::Pane(Pane::Chat))
    ]
    .align_y(Center)
    .into()
}
fn editor_key(k: text_editor::KeyPress) -> Option<text_editor::Binding<Msg>> {
    if matches!(k.status, text_editor::Status::Focused { .. })
        && k.key == Key::Named(Named::Enter)
        && !k.modifiers.shift()
    {
        return Some(text_editor::Binding::Custom(Msg::Submit));
    }
    text_editor::Binding::from_key_press(k)
}

impl Studio {
    pub fn screen(&self) -> Ui<'_> {
        let small = self.width < 790.;
        let reviewing = self.data.pending.is_some();
        if !reviewing
            && !self.closed
            && let Some(ticket) = &self.data.account.welcome
        {
            let mut dialog = column![
                icon(Glyph::Account, 30., GREEN),
                label("已授权使用 ChatGPT 套餐", 22., INK),
                label(&self.data.account.name, 14., GREEN),
                label(PLAN_NOTICE, 15., INK).line_height(1.6),
                label(self.data.account.storage(), 13., DIM)
            ]
            .spacing(12);
            if !self.notice.is_empty() {
                dialog = dialog.push(label(&self.notice, 13., AMBER));
            }
            dialog = dialog.push(row![
                btn("管理用量", Tone::Light, Msg::Usage),
                space::horizontal(),
                btn("知道了", Tone::Primary, Msg::Welcome(ticket.clone())),
            ]);
            return container(
                scrollable(
                    container(dialog)
                        .width(Fill)
                        .padding(24)
                        .style(|_| surface(WHITE, EDGE, 14.)),
                )
                .width(480),
            )
            .center(Fill)
            .padding(16)
            .style(|_| block(PAPER))
            .into();
        }
        let mut content = column![self.header(small), rule()].height(Fill);
        if !self.notice.is_empty() {
            let mut note = row![label(shortened(&self.notice, 135), 13., AMBER).width(Fill)]
                .spacing(9)
                .align_y(Center);
            if self.closed {
                note = note.push(btn("重新连接", Tone::Light, Msg::Retry));
            } else if self.notice.chars().count() > 135 {
                note = note.push(btn(
                    "展开",
                    Tone::Quiet,
                    Msg::Pane(Pane::Text(self.notice.clone())),
                ));
            }
            content = content.push(
                container(note.push(top_icon(Glyph::Close, Msg::Escape)))
                    .width(Fill)
                    .padding([3, 16])
                    .style(|_| block(color!(0xfff3dc))),
            );
        } else {
            // Keep the editor at the same child index when a notice appears.
            content = content.push(space::horizontal().height(0));
        }
        content = if let Some(pending) = &self.data.pending {
            content.push(self.review(pending))
        } else if self.pane == Pane::Chat {
            content.push(self.timeline()).push(self.composer())
        } else {
            content.push(self.panel())
        };
        let center = container(content)
            .height(Fill)
            .width(Fill)
            .style(|_| block(PAPER));
        if small && self.pane == Pane::Navigation && !reviewing {
            return self.navigation(Fill);
        }
        if small || reviewing && self.width < 970. {
            return center.into();
        }
        row![self.navigation(210), center]
            .height(Fill)
            .width(Fill)
            .into()
    }
    fn navigation(&self, width: impl Into<Length>) -> Ui<'_> {
        let v = &self.data;
        let header = row![
            icon(Glyph::Mark, 32., BRAND),
            label("CordiAct", 21., WHITE).font(BOLD)
        ]
        .spacing(9)
        .align_y(Center);
        let mut history = Column::new().spacing(4);
        for session in &v.sessions {
            let tone = if *session == v.session {
                Tone::Selected
            } else {
                Tone::Nav
            };
            history = history.push(
                item(
                    Glyph::Chat,
                    shortened(session, 16),
                    tone,
                    Msg::Send(format!("/resume {session}")),
                )
                .width(Fill),
            );
        }
        let compact = self.height < 535.;
        let history: Ui<'_> = if compact {
            history.into()
        } else {
            scrollable(history).height(Fill).into()
        };
        let mut nav = column![
            container(header).padding([5, 8]),
            space().height(7),
            item(Glyph::Plus, "新建会话", Tone::Outline, Msg::New).width(Fill),
            space().height(7),
            container(label("工作区", 12., NAV_DIM)).padding([0, 10]),
            item(
                Glyph::Folder,
                shortened(&self.project_name(), 16),
                Tone::Nav,
                Msg::Pane(Pane::Open)
            )
            .width(Fill),
            history,
        ]
        .spacing(7)
        .padding([16, 13])
        .height(if compact { Length::Shrink } else { Fill })
        .width(Fill);
        for (glyph, name, pane) in [
            (Glyph::Memory, "项目记忆", Pane::Memory),
            (Glyph::Team, "团队协作", Pane::Team),
            (Glyph::Clock, "任务记录", Pane::Details),
            (Glyph::Box, "插件管理", Pane::Plugins),
            (Glyph::Help, "帮助与命令", Pane::Help),
            (Glyph::Account, "账号与模型", Pane::Account),
        ] {
            let tone = if self.pane == pane {
                Tone::Selected
            } else {
                Tone::Nav
            };
            nav = nav.push(item(glyph, name, tone, Msg::Pane(pane)).width(Fill));
        }
        let nav: Ui<'_> = if compact {
            scrollable(nav).height(Fill).into()
        } else {
            nav.into()
        };
        container(nav)
            .width(width)
            .height(Fill)
            .style(|_| block(NAV))
            .into()
    }
    fn header(&self, small: bool) -> Ui<'_> {
        let v = &self.data;
        let mut bar = Row::new().align_y(Center).spacing(9);
        if small {
            bar = bar.push(top_icon(Glyph::Menu, Msg::Pane(Pane::Navigation)));
        } else {
            bar = bar
                .push(icon(Glyph::Folder, 17., DIM))
                .push(label(shortened(&self.project_name(), 19), 14., DIM))
                .push(icon(Glyph::Chevron, 12., DIM));
        }
        bar = bar
            .push(label(shortened(&v.session, 16), 15., INK))
            .push(space::horizontal());
        let (tone, state) = if self.closed {
            (RED, "连接中断")
        } else if v.session.is_empty() {
            (DIM, "正在连接")
        } else if !v.owner {
            (AMBER, "观察中")
        } else if v.pending.is_some() {
            (AMBER, "等待审批")
        } else {
            (GREEN, v.phase.as_str())
        };
        bar = bar
            .push(icon(Glyph::Dot, 12., tone))
            .push(label(state, 13., tone));
        if !v.owner && !v.session.is_empty() {
            bar = bar.push(btn("接管", Tone::Primary, Msg::Takeover));
        } else if v.pending.is_none() {
            bar = bar.push(item(
                Glyph::Tools,
                "动作",
                Tone::Light,
                Msg::Pane(Pane::Actions),
            ));
        } else {
            bar = bar.push(btn("停止任务", Tone::Stop, Msg::Cancel));
        }
        container(bar)
            .padding([10, 20])
            .height(56)
            .align_y(Center)
            .width(Fill)
            .style(|_| block(WHITE))
            .into()
    }
    fn timeline(&self) -> Ui<'_> {
        let v = &self.data;
        if v.events.is_empty() && v.stream.is_empty() {
            let mut welcome = column![
                icon(Glyph::Mark, 48., GREEN),
                label("从这个项目开始", 26., INK),
                label("描述你想完成的改动，或选择一个本地动作。", 15., DIM),
                space().height(5)
            ]
            .spacing(10)
            .align_x(Center);
            let mut shortcuts = Row::new().spacing(12);
            for (g, title, key) in [
                (Glyph::Folder, "项目概览", "inspect"),
                (Glyph::Search, "搜索代码", "search"),
                (Glyph::Files, "阅读文件", "read"),
            ] {
                if !v.catalog.actions.iter().any(|a| a.id == key) {
                    continue;
                }
                let action = if key == "inspect" {
                    Msg::Send("/inspect".into())
                } else {
                    Msg::Fill(format!("/{key} "))
                };
                let card = column![
                    row![
                        icon(g, 19., GREEN),
                        space::horizontal(),
                        icon(Glyph::Arrow, 15., DIM)
                    ]
                    .align_y(Center),
                    label(title, 15., INK),
                    label(format!("/{key}"), 12., DIM).font(Font::MONOSPACE)
                ]
                .spacing(5);
                shortcuts = shortcuts.push(
                    button(card)
                        .width(Fill)
                        .padding([13, 15])
                        .style(style(Tone::Light))
                        .on_press(action),
                );
            }
            welcome = welcome.push(shortcuts.width(Fill));
            return container(scrollable(
                container(welcome.max_width(546))
                    .width(Fill)
                    .center_x(Fill)
                    .padding(16),
            ))
            .center(Fill)
            .into();
        }
        let mut rows = Column::new().width(Fill).spacing(12);
        if v.events.first().is_some_and(|e| e.seq != "1") {
            rows = rows.push(btn("更早的记录", Tone::Quiet, Msg::Earlier));
        }
        for e in &v.events {
            if e.kind == "started"
                && v.events.iter().any(|next| {
                    next.turn == e.turn
                        && next.seq != e.seq
                        && next
                            .text
                            .contains(e.text.rsplit(" · ").next().unwrap_or(""))
                })
            {
                continue;
            }
            rows = rows.push(self.event(e));
        }
        if !v.stream.is_empty() {
            rows = rows
                .push(label("CordiAct  ·  正在生成", 13., GREEN))
                .push(label(&v.stream, 15., INK).line_height(1.55));
        }
        scrollable(
            container(rows.max_width(920))
                .width(Fill)
                .center_x(Fill)
                .padding([20, 26]),
        )
        .id("chat")
        .height(Fill)
        .on_scroll(|vp| Msg::Scroll(vp.absolute_offset_reversed().y < 18.))
        .into()
    }
    fn event(&self, e: &Event) -> Ui<'static> {
        if e.kind == "user" {
            let body = container(label(shortened(&e.text, 1200), 15., INK).line_height(1.5))
                .padding([11, 15])
                .max_width(640)
                .style(|_| surface(PALE, Color::TRANSPARENT, 12.));
            return container(body).align_right(Fill).into();
        }
        let failed = matches!(
            e.kind.as_str(),
            "failed" | "error" | "unknown" | "conflict" | "interrupted" | "denied"
        );
        let color = if failed {
            RED
        } else if e.kind == "plan" {
            AMBER
        } else {
            GREEN
        };
        if matches!(
            e.kind.as_str(),
            "ok" | "started" | "failed" | "conflict" | "denied" | "unknown"
        ) {
            let plain = e.text.lines().next().unwrap_or_default();
            let title = plain
                .rsplit_once(" · ")
                .filter(|(_, s)| s.len() == 32 || s.starts_with("版本 "))
                .map_or(plain, |(s, _)| s);
            let badge = badge(
                event_title(&e.kind),
                color,
                if failed { color!(0xffefea) } else { PALE },
            );
            let icon_kind = if e.kind == "ok" {
                Glyph::Check
            } else {
                Glyph::Terminal
            };
            let line = row![
                icon(icon_kind, 16., color),
                label(shortened(title, 75), 13., INK).width(Fill),
                badge,
                icon(Glyph::Chevron, 13., DIM)
            ]
            .spacing(10)
            .align_y(Center);
            return button(line)
                .padding([8, 11])
                .style(style(Tone::Light))
                .on_press(Msg::Pane(Pane::Text(e.text.clone())))
                .width(Fill)
                .into();
        }
        let mut body = column![
            row![
                icon(Glyph::Mark, 19., color),
                label(event_title(&e.kind), 14., color).font(if e.kind == "assistant" {
                    BOLD
                } else {
                    Font::DEFAULT
                }),
                space::horizontal(),
                label(format!("#{}", e.seq), 12., DIM)
            ]
            .spacing(7)
            .align_y(Center),
            label(shortened(&e.text, 3000), 15., INK)
                .width(Fill)
                .line_height(1.5)
        ]
        .spacing(6);
        if e.text.chars().count() > 3000 {
            body = body.push(btn(
                "查看全文",
                Tone::Quiet,
                Msg::Pane(Pane::Text(e.text.clone())),
            ));
        }
        if e.kind == "assistant"
            && self.data.owner
            && self.data.settings.mode == Mode::Plan
            && self.data.turn.is_none()
            && self.data.settings.provider != Provider::Offline
            && e.text.len() <= 16 * 1024
            && self
                .data
                .events
                .last()
                .is_some_and(|last| last.seq == e.seq)
        {
            body = body.push(btn(
                "编辑为计划",
                Tone::Active,
                Msg::Fill(self.data.edit_plan(&e.text)),
            ));
        }
        container(body.width(Fill))
            .width(Fill)
            .padding([12, 14])
            .style(|_| surface(WHITE, EDGE, 10.))
            .into()
    }
    fn composer(&self) -> Ui<'_> {
        let v = &self.data;
        let active = v.turn.is_some();
        let editor = text_editor(&self.editor)
            .id("prompt")
            .key_binding(editor_key)
            .placeholder(if active {
                "任务进行中，可在此起草后续问题…"
            } else {
                "输入任务，或输入 /help 查看命令…"
            })
            .on_action(Msg::Edit)
            .size(15)
            .height(64)
            .padding(10)
            .style(|_, _| text_editor::Style {
                background: WHITE.into(),
                border: Default::default(),
                value: INK,
                placeholder: DIM,
                selection: color!(0xb4e5dc),
            });
        let mode = |m: Mode, name: &str| {
            let tone = if v.settings.mode == m {
                Tone::Active
            } else {
                Tone::Quiet
            };
            btn(name, tone, Msg::Mode(m)).padding([7, 11])
        };
        let billing = if v.settings.provider == Provider::Offline {
            "离线 · 选择模型".into()
        } else {
            shortened(&v.billing(), if self.width < 910. { 16 } else { 29 })
        };
        let mut controls = row![
            mode(Mode::Plan, "计划"),
            mode(Mode::Code, "执行"),
            item(
                Glyph::Account,
                billing,
                Tone::Quiet,
                Msg::Pane(Pane::Account)
            )
            .padding([7, 9]),
            space::horizontal()
        ]
        .align_y(Center)
        .spacing(3);
        if v.settings.provider == Provider::Chatgpt {
            controls = controls.push(btn("管理用量", Tone::Active, Msg::Usage).padding([7, 8]));
        }
        if !v.owner {
            controls = controls.push(btn("接管会话", Tone::Primary, Msg::Takeover));
        } else if active {
            if self.editor.text().trim().starts_with("/team ") && v.team.is_some() {
                controls = controls.push(btn("发送", Tone::Primary, Msg::Submit));
            }
            controls = controls.push(item(Glyph::Stop, "停止", Tone::Stop, Msg::Cancel));
        } else {
            if self.width > 920. && v.settings.provider != Provider::Chatgpt {
                controls = controls.push(label("Shift + Enter 换行  ", 12., DIM));
            }
            controls = controls
                .push(item(Glyph::Send, "发送", Tone::Primary, Msg::Submit).padding([8, 16]));
        }
        let field = container(column![editor, controls].width(Fill))
            .padding(9)
            .width(Fill)
            .max_width(920)
            .style(|_| surface(WHITE, color!(0xc9d8da), 14.));
        container(field).padding([14, 22]).center_x(Fill).into()
    }
    fn review(&self, a: &Approval) -> Ui<'_> {
        let p = pages(&a.preview);
        let index = self.page.min(p.len() - 1);
        let mut content = Column::new().width(Fill);
        for l in p[index].split('\n') {
            let (fg, bg) = if l.starts_with('+') {
                (GREEN, PALE)
            } else if l.starts_with('-') {
                (RED, color!(0xffeeeb))
            } else if l.starts_with("@@") {
                (color!(0x365c92), color!(0xeef4fd))
            } else {
                (INK, WHITE)
            };
            content = content.push(
                container(
                    code(if l.is_empty() { " " } else { l })
                        .color(fg)
                        .width(Fill),
                )
                .width(Fill)
                .padding([2, 10])
                .style(move |_| block(bg)),
            );
        }
        let detail = scrollable(content).id("review").height(Fill);
        let mut controls = Row::new().align_y(Center).spacing(8);
        if p.len() > 1 {
            if index > 0 {
                controls = controls.push(btn("上一页", Tone::Light, Msg::Page(index - 1)));
            }
            controls = controls.push(label(format!("{} / {}", index + 1, p.len()), 13., DIM));
            if index + 1 < p.len() {
                controls = controls.push(btn("下一页", Tone::Light, Msg::Page(index + 1)));
            }
        }
        controls = controls.push(space::horizontal());
        if self.data.owner {
            controls = controls.push(btn(
                "拒绝",
                Tone::Stop,
                Msg::Decide(a.ticket.clone(), false),
            ));
            let yes = button(text("批准一次").size(14))
                .style(style(Tone::Primary))
                .padding([9, 17])
                .on_press_maybe(
                    (index + 1 == p.len() && self.review_started.is_none())
                        .then(|| Msg::Decide(a.ticket.clone(), true)),
                );
            controls = controls.push(yes);
        } else {
            controls = controls.push(label("观察中，使用右上角的「接管」开始审阅", 13., DIM));
        }
        let pane = column![
            container(
                row![
                    badge("操作审批", AMBER, color!(0xffefdc)),
                    label(shortened(&a.title, 58), 16., INK).width(Fill)
                ]
                .align_y(Center)
                .spacing(10)
            )
            .width(Fill)
            .style(|_| block(PAPER)),
            container(detail)
                .style(|_| surface(WHITE, EDGE, 6.))
                .padding(8)
                .width(Fill)
                .height(Fill),
            controls,
        ]
        .spacing(14);
        container(pane)
            .width(Fill)
            .height(Fill)
            .padding([18, 22])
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
                body = body
                    .push(label("当前组合", 16., INK))
                    .push(code(v.catalog.plugins.join("  ·  ")))
                    .push(label(
                        "启用插件将运行本机代码，插件及依赖可接触会话数据。请先核对来源与权限。",
                        14.,
                        AMBER,
                    ))
                    .push(
                        row![
                            btn("导入插件", Tone::Light, Msg::Fill("/install ".into())),
                            btn("重新加载", Tone::Light, Msg::Send("/reload".into())),
                            btn("恢复默认组合", Tone::Light, Msg::Send("/disable".into()))
                        ]
                        .spacing(7),
                    );
                for p in &v.installed {
                    let enabled = v.settings.composition.extensions.contains(&p.key());
                    let action = if enabled {
                        btn("停用", Tone::Stop, Msg::Send(format!("/disable {}", p.id)))
                    } else {
                        btn(
                            "核对并启用",
                            Tone::Active,
                            Msg::Fill(format!("/enable --trust {}", p.key())),
                        )
                    };
                    let desc = column![
                        row![label(&p.name, 15., INK).width(Fill), action].align_y(Center),
                        code(p.key()),
                        label(
                            format!("来源  {}     权限  {}", p.origin, p.capabilities.join(", ")),
                            14.,
                            DIM
                        ),
                        code(format!("SHA-256  {}", p.digest))
                    ]
                    .spacing(6);
                    body = body.push(
                        container(desc)
                            .width(Fill)
                            .padding(15)
                            .style(|_| surface(WHITE, EDGE, 10.)),
                    );
                }
                body = body
                    .push(label("本地 MCP 服务", 16., INK))
                    .push(code(if v.mcp.is_empty() {
                        "尚未连接".to_string()
                    } else {
                        v.mcp.join("\n")
                    }))
                    .push(label(
                        "启动的外部程序将获得当前 Linux 用户的权限。",
                        14.,
                        AMBER,
                    ))
                    .push(
                        row![
                            btn("连接 CordiHost", Tone::Active, Msg::Fill("/cordihost --trust".into())),
                            btn("指定程序", Tone::Light, Msg::Fill("/mcp --trust ".into())),
                            btn("关闭服务", Tone::Light, Msg::Send("/mcp-stop".into()))
                        ]
                        .spacing(7),
                    )
                    .push(label("在 CordiHost 的 Debian 来宾中启用后，用 /phone 查看工具。手机授权在宿主的「Agent 与目录」中管理。",13.,DIM));
                body = body.push(rule()).push(label("发行插件", 16., INK));
                for plugin in &v.builtins {
                    let disabled = v.settings.composition.disabled.contains(plugin);
                    let (state, tone, command) = if disabled {
                        ("启用", Tone::Active, "enable")
                    } else {
                        ("停用", Tone::Light, "disable")
                    };
                    let detail = if disabled {
                        "已停用"
                    } else if v.catalog.plugins.contains(plugin) {
                        "已加载"
                    } else {
                        "已替代或缺少依赖"
                    };
                    body = body.push(
                        row![
                            code(plugin).width(Fill),
                            label(detail, 13., DIM),
                            btn(
                                state,
                                tone,
                                Msg::Send(format!("/{command} builtin:{plugin}"))
                            )
                        ]
                        .spacing(12)
                        .align_y(Center),
                    );
                }
                "插件管理"
            }
            Pane::Account => {
                let account = &v.account;
                body = body
                    .push(label(format!("费用来源  ·  {}", v.billing()), 15., INK))
                    .push(label(account.storage(), 13., DIM))
                    .push(label(
                        "选择 ChatGPT 模型会使用已授权账号的套餐与额度。",
                        14.,
                        DIM,
                    ));
                if !account.status.is_empty() {
                    body = body.push(label(&account.status, 14., GREEN));
                }
                if self.link.login_link().is_some() {
                    body = body.push(btn(
                        "查看本次授权链接",
                        Tone::Active,
                        Msg::Pane(Pane::Login),
                    ));
                }
                body = body.push(
                    row![
                        btn(
                            "Continue with ChatGPT",
                            Tone::Primary,
                            Msg::Send("/login".into())
                        ),
                        btn("管理用量", Tone::Light, Msg::Usage),
                        btn("取消登录", Tone::Quiet, Msg::Send("/login-cancel".into()))
                    ]
                    .spacing(8),
                );
                for (index, profile) in account.profiles.iter().enumerate() {
                    body = body.push(
                        row![
                            label(
                                if account.signed_in && *profile == account.name {
                                    format!("{profile}   ·   当前账号")
                                } else {
                                    profile.to_owned()
                                },
                                14.,
                                INK
                            )
                            .width(Fill),
                            btn(
                                "重新登录",
                                Tone::Light,
                                Msg::Send(format!("/login {}", index + 1))
                            )
                        ]
                        .align_y(Center),
                    );
                }
                if account.signed_in {
                    body = body.push(
                        row![
                            label(&account.name, 14., INK).width(Fill),
                            btn("刷新模型", Tone::Light, Msg::Send("/models".into())),
                            btn("退出账号", Tone::Quiet, Msg::Send("/logout".into()))
                        ]
                        .spacing(7)
                        .align_y(Center),
                    );
                }
                for m in &account.models {
                    body = body.push(
                        row![
                            label(&m.name, 15., INK).width(Fill),
                            code(&m.slug),
                            btn(
                                "选择",
                                Tone::Active,
                                Msg::Send(format!("/model chatgpt {}", m.slug))
                            )
                        ]
                        .align_y(Center)
                        .spacing(10),
                    );
                }
                body = body
                    .push(rule())
                    .push(label("独立 API", 16., INK))
                    .push(code(&v.endpoint))
                    .push(label(
                        "任务与所需项目上下文将发送到上述地址，费用由对应服务商收取。",
                        14.,
                        DIM,
                    ))
                    .push(
                        row![
                            btn(
                                "指定 API 模型",
                                Tone::Light,
                                Msg::Fill("/model api ".into())
                            ),
                            btn(
                                "切换到离线",
                                Tone::Light,
                                Msg::Send("/model offline".into())
                            )
                        ]
                        .spacing(8),
                    );
                "账号与模型"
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
                body = body.push(code(v.status())).push(rule()).push(btn(
                    "更早的记录",
                    Tone::Light,
                    Msg::Earlier,
                ));
                for e in v.events.iter().rev() {
                    body = body.push(self.event(e));
                }
                "任务记录"
            }
            Pane::Actions => {
                for a in &v.catalog.actions {
                    let action = row![
                        column![label(&a.title, 15., INK), label(&a.description, 13., DIM)]
                            .spacing(5)
                            .width(Fill),
                        code(format!("/{}", a.id)),
                        icon(Glyph::Arrow, 17., GREEN)
                    ]
                    .align_y(Center)
                    .spacing(10);
                    body = body.push(
                        button(action)
                            .width(Fill)
                            .padding(15)
                            .style(style(Tone::Light))
                            .on_press(Msg::Fill(format!("/{} ", a.id))),
                    );
                }
                "可用动作"
            }
            Pane::Help => {
                body = body
                    .push(code(v.help()))
                    .push(rule())
                    .push(code(v.plugins()));
                "帮助与命令"
            }
            Pane::History => {
                body = body.push(btn("更早的记录", Tone::Light, Msg::Earlier));
                for e in &self.history {
                    body = body.push(self.event(e));
                }
                "历史记录"
            }
            Pane::Login => {
                if let Some(url) = self.link.login_link() {
                    body = body
                        .push(label("在与底座同机的浏览器中打开。仅供本次登录，请勿分享。复制的链接可能保留在系统剪贴板历史中。",14.,AMBER))
                        .push(btn("复制授权链接", Tone::Light, Msg::CopyLogin))
                        .push(code(url));
                } else {
                    body = body.push(label("请先在此客户端发起登录。", 14., DIM));
                }
                body = body.push(btn("返回账号与模型", Tone::Quiet, Msg::Pane(Pane::Account)));
                "授权链接"
            }
            Pane::Text(s) => {
                body = body.push(btn("复制内容", Tone::Light, Msg::Copy(s.clone())));
                for portion in pages(s) {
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
        let panel = column![
            pane_heading(title),
            scrollable(container(body).width(Fill).padding([0, 10]))
                .id("panel")
                .height(Fill)
        ]
        .spacing(18);
        container(panel).width(Fill).height(Fill).padding(23).into()
    }
}

/// Break big text on line boundaries where possible, retaining every byte.
fn pages(mut value: &str) -> Vec<&str> {
    let mut result = Vec::new();
    while !value.is_empty() {
        let end = value.floor_char_boundary(8 * 1024);
        let part = &value[..end];
        let mut count = part.match_indices('\n');
        let len = count.nth(63).map(|(n, _)| n + 1).unwrap_or_else(|| {
            if end < value.len() {
                part.rfind('\n').map_or(end, |n| n + 1)
            } else {
                end
            }
        });
        result.push(&value[..len]);
        value = &value[len..];
    }
    if result.is_empty() {
        result.push("");
    }
    result
}
#[cfg(test)]
mod tests {
    #[test]
    fn preview_traversal_preserves_every_byte() {
        let content = format!(
            "{}{}\n{}",
            "长字符串".repeat(6000),
            "a\n".repeat(4096),
            "末行"
        );
        let pages = super::pages(&content);
        assert_eq!(pages.concat(), content);
        assert!(pages.iter().all(|s| s.len() <= 8192));
    }
}
