//! Conversation, streaming replies, editor, and single-operation review.
use crate::{Msg, Pane, Studio, companion::companion, design::*};
use cordiact_protocol::{
    Activity, Approval, Event, Mode, Permission, Provider, event_title, timeline,
};
use iced::{
    Alignment::Center,
    Fill, Padding,
    keyboard::{Key, key::Named},
    widget::{Column, Row, button, column, container, row, scrollable, space, text, text_editor},
};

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
    pub fn conversation(&self) -> Ui<'_> {
        let v = &self.data;
        let empty = v.events.is_empty() && v.stream.is_empty() && v.turn.is_none();
        let compact = self.height < 490. || (!self.notice.is_empty() && self.height < 550.);
        let narrow = self.content_width() < 630.;
        let width = if empty { 660. } else { 836. };
        let top: Ui<'_> = if empty {
            let mut intro = Column::new()
                .align_x(Center)
                .spacing(if compact { 8 } else { 14 })
                .width(Fill);
            if !compact || (self.height >= 406. && self.notice.is_empty()) {
                intro = intro.push(companion(if compact {
                    2
                } else if self.height < 550. {
                    3
                } else {
                    4
                }));
            }
            let heading = if v.owner || v.session.is_empty() {
                "想在这个项目里做什么？"
            } else {
                "正在观察这个项目"
            };
            intro
                .push(label(heading, if compact { 22. } else { 28. }, INK))
                .into()
        } else {
            self.timeline()
        };
        let bottom: Ui<'_> = if empty {
            self.shortcuts(narrow)
        } else {
            space().height(2).into()
        };
        let content = column![top, self.composer(empty), bottom]
            .width(Fill)
            .max_width(width)
            .spacing(if compact {
                12
            } else if empty {
                22
            } else {
                14
            });
        // A notice moves the centered editor and title together. A solid
        // background gives tiny-skia their full old and new paint bounds.
        container(content)
            .center(Fill)
            .style(block(PAPER))
            .padding(if narrow {
                [2, 18]
            } else if empty {
                [4, 36]
            } else {
                [2, 30]
            })
            .into()
    }
    fn shortcuts(&self, narrow: bool) -> Ui<'static> {
        let v = &self.data;
        let mut shortcuts = Row::new()
            .spacing(if narrow { 5 } else { 12 })
            .align_y(Center);
        for (g, title, key) in [
            (Glyph::Folder, "项目概览", "inspect"),
            (Glyph::Search, "搜索代码", "search"),
            (Glyph::Files, "阅读文件", "read"),
            (Glyph::Branch, "文件变更", "changes"),
        ] {
            if narrow && key == "changes" {
                continue;
            }
            if !v.catalog.actions.iter().any(|a| a.id == key) {
                continue;
            }
            let msg = if key == "inspect" || key == "changes" {
                Msg::Send(format!("/{key}"))
            } else {
                Msg::Fill(format!("/{key} "))
            };
            shortcuts = shortcuts.push(hint(
                item(g, title, Tone::Nav, msg).padding([8, 11]),
                format!("/{key}"),
            ));
        }
        container(shortcuts).center_x(Fill).into()
    }
    fn composer(&self, empty: bool) -> Ui<'_> {
        let v = &self.data;
        let active = v.turn.is_some();
        let narrow = self.content_width() < 630.;
        let compact = self.height < 490.;
        let lines = self
            .editor
            .line_count()
            .clamp(2, if compact || empty { 2 } else { 5 }) as f32;
        let editor = text_editor(&self.editor)
            .id("prompt")
            .key_binding(editor_key)
            .placeholder(if !v.owner && !v.session.is_empty() {
                "接管后可继续对话…"
            } else if active {
                "正在处理，可以先写下一个问题…"
            } else {
                "描述你的任务，或按 Ctrl+K 查找命令…"
            })
            .on_action(Msg::Edit)
            .size(16)
            .line_height(1.45)
            .height(if compact {
                57.
            } else if empty {
                74.
            } else {
                lines * 24. + 14.
            })
            .padding([7, 8])
            .style(|t, _| text_editor::Style {
                background: PANEL.get(t).into(),
                border: Default::default(),
                value: INK.get(t),
                placeholder: DIM.get(t),
                selection: SELECTION.get(t),
            });
        let level = v.settings.permissions;
        let tone = if level == Permission::Full {
            Tone::Stop
        } else {
            Tone::Active
        };
        let modes = hint(
            button(
                row![
                    icon(Glyph::Shield, 17., tone.fg()),
                    label(level.label(), 14., tone.fg()),
                    icon(Glyph::Down, 13., tone.fg())
                ]
                .spacing(6)
                .align_y(Center),
            )
            .padding([9, 10])
            .style(style(tone))
            .on_press(Msg::Pane(Pane::Permissions)),
            format!("权限与沙盒    F6    ·    {}", level.boundary()),
        );
        let billing = if v.settings.provider == Provider::Offline {
            "离线 · 选择模型".into()
        } else {
            shortened(
                &v.billing(),
                if narrow {
                    12
                } else if v.settings.provider == Provider::Chatgpt {
                    19
                } else {
                    28
                },
            )
        };
        let model = button(
            row![
                icon(Glyph::Model, 17., DIM),
                label(billing, 14., BODY),
                icon(Glyph::Down, 13., DIM)
            ]
            .spacing(7)
            .align_y(Center),
        )
        .padding([8, 7])
        .style(style(Tone::Quiet))
        .on_press(Msg::Pane(Pane::Account));
        let mut controls = row![
            modes,
            hint(model, format!("账号与模型    {}", v.billing())),
            space::horizontal()
        ]
        .align_y(Center)
        .spacing(if narrow { 4 } else { 9 });
        if v.settings.provider == Provider::Chatgpt && !(narrow && active) {
            controls = controls.push(btn("管理用量", Tone::Quiet, Msg::Usage).padding([7, 6]));
        }
        if !v.owner && !v.session.is_empty() {
            controls = controls.push(btn("接管会话", Tone::Primary, Msg::Takeover));
        } else if active {
            if self.editor.text().trim().starts_with("/team ") && v.team.is_some() {
                controls = controls.push(btn("发送", Tone::Primary, Msg::Submit));
            }
            controls = controls.push(item(Glyph::Stop, "停止", Tone::Stop, Msg::Cancel));
        } else {
            if !narrow && v.settings.provider == Provider::Offline {
                controls = controls.push(label("Shift + Enter 换行", 12., DIM));
            }
            let send = button(icon(Glyph::Send, 21., ON_PRIMARY))
                .padding(9)
                .style(|t, state| {
                    let mut s = style(Tone::Primary)(t, state);
                    s.border.radius = 20.into();
                    s
                })
                .on_press(Msg::Submit);
            controls = controls.push(hint(send, "发送   Enter"));
        }
        container(column![editor, controls].width(Fill).spacing(4))
            .padding(if compact { 8 } else { 12 })
            .width(Fill)
            .style(surface(PANEL, HAIRLINE, 17.))
            .into()
    }
    fn timeline(&self) -> Ui<'_> {
        let v = &self.data;
        let mut rows = Column::new().width(Fill).spacing(12);
        if v.earlier_cursor(&v.events).is_some() {
            rows = rows.push(btn("更早的记录", Tone::Quiet, Msg::Earlier));
        }
        for activity in timeline(&v.events) {
            rows = rows.push(match activity {
                Activity::Event(e) => self.event(e),
                Activity::ModelCalls(calls) => {
                    let detail = calls
                        .iter()
                        .map(|e| format!("#{}  {}", e.seq, e.text))
                        .collect::<Vec<_>>()
                        .join("\n\n");
                    item(
                        Glyph::Model,
                        format!("查看 {} 次模型调用", calls.len()),
                        Tone::Quiet,
                        Msg::Pane(Pane::Text(detail)),
                    )
                    .padding([5, 9])
                    .into()
                }
            });
        }
        if !v.stream.is_empty() {
            rows = rows
                .push(
                    row![
                        icon(Glyph::Mark, 20., GREEN),
                        label("CordiAct", 14., INK).font(BOLD),
                        label("正在生成", 13., GREEN)
                    ]
                    .spacing(8)
                    .align_y(Center),
                )
                .push(label(&v.stream, 16., INK).line_height(1.58));
        }
        let feed = scrollable(
            container(rows)
                .width(Fill)
                .padding(Padding::ZERO.top(15).bottom(8).right(12)),
        )
        .id("chat")
        .height(Fill)
        .style(scroll_style)
        .on_scroll(|vp| Msg::Scroll(vp.absolute_offset_reversed().y < 18.));
        if self.follow {
            column![feed].height(Fill).into()
        } else {
            column![
                feed,
                container(item(Glyph::Down, "回到最新", Tone::Light, Msg::Latest).padding([6, 10]))
                    .center_x(Fill)
            ]
            .height(Fill)
            .into()
        }
    }
    pub fn event(&self, e: &Event) -> Ui<'static> {
        if e.kind == "user" {
            let mut body =
                column![label(shortened(&e.text, 1200), 15., INK).line_height(1.55)].spacing(5);
            if e.text.chars().count() > 1200 {
                body = body.push(btn(
                    "查看全文",
                    Tone::Quiet,
                    Msg::Pane(Pane::Text(e.text.clone())),
                ));
            }
            let bubble = container(body)
                .padding([11, 16])
                .max_width(614)
                .style(surface(PALE, CLEAR, 14.));
            return container(bubble).align_right(Fill).into();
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
            "ok" | "started" | "failed" | "conflict" | "denied" | "unknown" | "review"
        ) {
            let plain = e.text.lines().next().unwrap_or_default();
            let title = plain
                .rsplit_once(" · ")
                .filter(|(_, s)| s.len() == 32 || s.starts_with("版本 "))
                .map_or(plain, |(s, _)| s);
            let title = title
                .rsplit_once(" · 版本 ")
                .filter(|(_, v)| v.len() >= 32 && v.chars().all(|c| c.is_ascii_hexdigit()))
                .map_or(title, |(s, _)| s);
            let line = row![
                icon(
                    if e.kind == "review" {
                        Glyph::Shield
                    } else if e.kind == "ok" {
                        Glyph::Check
                    } else {
                        Glyph::Terminal
                    },
                    17.,
                    color
                ),
                label(shortened(title, 75), 14., BODY).width(Fill),
                tag(
                    event_title(&e.kind),
                    color,
                    if failed { ROSE } else { PALE }
                ),
                icon(Glyph::Chevron, 13., DIM)
            ]
            .spacing(10)
            .align_y(Center);
            return button(line)
                .padding([5, 9])
                .style(style(Tone::Flat))
                .on_press(Msg::Pane(Pane::Text(e.text.clone())))
                .width(Fill)
                .into();
        }
        let (icon_kind, face) = match e.kind.as_str() {
            "assistant" => (Glyph::Mark, BOLD),
            "memory" => (Glyph::Memory, UI_FONT),
            "team" => (Glyph::Team, UI_FONT),
            "plan" => (Glyph::Files, UI_FONT),
            _ => (Glyph::Terminal, UI_FONT),
        };
        let copied = self.copied(&e.seq);
        let mut body = column![
            row![
                icon(icon_kind, 20., color),
                label(
                    event_title(&e.kind),
                    14.,
                    if e.kind == "assistant" { INK } else { color }
                )
                .font(face),
                space::horizontal(),
                label(
                    if copied {
                        "已复制".to_owned()
                    } else {
                        format!("#{}", e.seq)
                    },
                    12.,
                    DIM
                ),
                tool(
                    if copied { Glyph::Check } else { Glyph::Copy },
                    "复制内容",
                    Msg::Copied(e.seq.clone(), e.text.clone())
                )
            ]
            .spacing(7)
            .align_y(Center)
        ]
        .spacing(5)
        .width(Fill);
        let content = shortened(&e.text, 3000);
        if e.kind == "assistant" {
            // Local file reads have no Markdown envelope. Treat file content as
            // literal source, including any fences inside it.
            let file = self
                .data
                .events
                .iter()
                .chain(&self.history)
                .find(|r| r.turn == e.turn && r.kind == "user")
                .and_then(|u| u.text.strip_prefix("/read "));
            body = if let Some(path) = file {
                body.push(
                    container(
                        column![
                            row![
                                icon(Glyph::Files, 16., DIM),
                                label(shortened(path, 70), 13., DIM)
                            ]
                            .spacing(8)
                            .align_y(Center),
                            code(content),
                        ]
                        .spacing(12),
                    )
                    .width(Fill)
                    .padding(16)
                    .style(surface(NAV, CLEAR, 12.)),
                )
            } else {
                body.push(reply(self, &e.seq, &content))
            };
        } else {
            body = body.push(label(content, 15., BODY).width(Fill).line_height(1.55));
        }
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
            body = body.push(item(
                Glyph::Pencil,
                "编辑为计划",
                Tone::Active,
                Msg::Fill(self.data.edit_plan(&e.text)),
            ));
        }
        container(body).padding([3, 4]).width(Fill).into()
    }
    pub fn review(&self, a: &Approval) -> Ui<'_> {
        let p = pages(&a.preview);
        let index = self.page.min(p.len() - 1);
        let mut content = Column::new().width(Fill);
        let compact = self.height < 490. || self.content_width() < 640.;
        for l in p[index].split('\n') {
            let (fg, bg) = if l.starts_with('+') {
                (GREEN, PALE)
            } else if l.starts_with('-') {
                (RED, ROSE)
            } else if l.starts_with("@@") {
                (BLUE, SKY)
            } else {
                (INK, PANEL)
            };
            let line = label(
                if l.is_empty() { " " } else { l },
                if compact { 13. } else { 14. },
                fg,
            )
            .font(MONO)
            .width(Fill)
            .line_height(1.55);
            content = content.push(
                container(line)
                    .width(Fill)
                    .padding([2, 14])
                    .style(block(bg)),
            );
        }
        let detail = scrollable(content)
            .style(scroll_style)
            .id("review")
            .height(Fill);
        let mut controls = Row::new().align_y(Center).spacing(8);
        if p.len() > 1 {
            if index > 0 {
                controls = controls.push(btn("上一页", Tone::Light, Msg::Page(index - 1)));
            }
            controls = controls.push(label(format!("{} / {}", index + 1, p.len()), 13., DIM));
            if index + 1 < p.len() {
                controls = controls.push(btn("下一页", Tone::Light, Msg::Page(index + 1)));
            }
        } else if !compact && self.data.owner {
            controls = controls.push(icon(Glyph::Shield, 18., DIM)).push(label(
                "仅授权本次操作",
                13.,
                DIM,
            ));
        }
        controls = controls.push(space::horizontal());
        if self.data.owner {
            controls = controls.push(
                btn("拒绝", Tone::Stop, Msg::Decide(a.ticket.clone(), false)).padding([10, 19]),
            );
            let yes = button(text("批准一次").size(15))
                .style(style(Tone::Primary))
                .padding([10, 20])
                .on_press_maybe(
                    (index + 1 == p.len() && self.review_started.is_none())
                        .then(|| Msg::Decide(a.ticket.clone(), true)),
                );
            controls = controls.push(yes);
        } else {
            controls = controls.push(label(
                if compact {
                    "接管后可审批"
                } else {
                    "当前为观察模式，接管后可审批"
                },
                13.,
                DIM,
            ));
        }
        let title = row![
            icon(Glyph::Shield, 23., AMBER),
            label(
                shortened(&a.title, if compact { 30 } else { 58 }),
                if compact { 17. } else { 20. },
                INK
            )
            .width(Fill),
            tag("操作审批", AMBER, HONEY),
        ]
        .align_y(Center)
        .spacing(10);
        let pane = column![
            title,
            container(detail)
                .style(surface(PANEL, EDGE, 12.))
                .padding([12, 1])
                .width(Fill)
                .height(Fill),
            controls
        ]
        .spacing(if compact { 10 } else { 18 })
        .width(Fill)
        .height(Fill)
        .max_width(1000);
        container(pane)
            .center_x(Fill)
            .height(Fill)
            .padding(if compact { [10, 15] } else { [16, 24] })
            .into()
    }
}

/// Keep plain text literal. Complete fenced code blocks can also be copied
/// separately. Malformed fences fall back to displaying their source.
fn reply(studio: &Studio, seq: &str, mut value: &str) -> Ui<'static> {
    let mut body = Column::new().spacing(10).width(Fill);
    let prose = |s: &str| {
        label(s.trim_matches('\n'), 16., INK)
            .line_height(1.58)
            .width(Fill)
    };
    while let Some((before, language, code_text, after)) = fence(value) {
        if !before.trim().is_empty() {
            body = body.push(prose(before));
        }
        let key = format!("{seq}/{}", value.len());
        let copied = studio.copied(&key);
        let head = row![
            icon(Glyph::Terminal, 16., DIM),
            label(
                if language.is_empty() {
                    "代码"
                } else {
                    language
                },
                13.,
                DIM
            )
            .width(Fill),
            item(
                if copied { Glyph::Check } else { Glyph::Copy },
                if copied { "已复制" } else { "复制" },
                Tone::Quiet,
                Msg::Copied(key, code_text.into())
            )
            .padding([5, 7])
        ]
        .spacing(7)
        .align_y(Center);
        body = body.push(
            container(column![head, code(code_text.trim_end_matches('\n'))].spacing(7))
                .width(Fill)
                .padding([10, 15])
                .style(surface(NAV, CLEAR, 12.)),
        );
        value = after;
    }
    if !value.is_empty() {
        body = body.push(prose(value));
    }
    body.into()
}
fn fence(value: &str) -> Option<(&str, &str, &str, &str)> {
    let start = if value.starts_with("```") {
        0
    } else {
        value.find("\n```")? + 1
    };
    let (language, rest) = value[start + 3..].split_once('\n')?;
    if language.len() > 30 || language.contains('`') {
        return None;
    }
    let mut offset = 0;
    for line in rest.split_inclusive('\n') {
        if line.trim_end() == "```" {
            return Some((
                &value[..start],
                language.trim(),
                &rest[..offset],
                &rest[offset + line.len()..],
            ));
        }
        offset += line.len();
    }
    None
}
/// Break big text on line boundaries where possible, retaining every byte.
pub(crate) fn pages(mut value: &str) -> Vec<&str> {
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
    fn fenced_code_retains_whitespace_and_never_truncates_plain_text() {
        assert_eq!(
            super::fence("a\n```rs\n  let x=2;\n\n```\nb"),
            Some(("a\n", "rs", "  let x=2;\n\n", "b"))
        );
        assert_eq!(super::fence("a\n```rs\nfoo"), None);
        assert_eq!(super::fence("foo ```bar```"), None);
    }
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
