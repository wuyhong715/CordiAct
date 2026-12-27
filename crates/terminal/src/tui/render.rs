//! Rendering only. Keys, ownership and the approval gate live in tui.rs.
use super::{App, Appearance, Picker, match_actions, visible, wrap};
use cordiact_protocol::{
    Activity, Event, PLAN_NOTICE, Permission, Provider, View, event_title, timeline,
};
use ratatui::{
    Frame,
    layout::{Position, Rect},
    style::{Color, Stylize},
    text::Line,
    widgets::{Block, Paragraph},
};
use std::path::Path;
use unicode_segmentation::UnicodeSegmentation;
use unicode_width::UnicodeWidthStr;

#[derive(Clone, Copy)]
struct Palette {
    paper: Color,
    panel: Color,
    text: Color,
    dim: Color,
    green: Color,
    mint: Color,
    blue: Color,
    sky: Color,
    amber: Color,
    red: Color,
    rose: Color,
    outline: Color,
}
impl Palette {
    fn new(theme: Appearance) -> Self {
        use Color::Rgb;
        match theme {
            Appearance::Light => Self {
                paper: Rgb(253, 253, 251),
                panel: Rgb(238, 242, 237),
                text: Rgb(28, 43, 39),
                dim: Rgb(87, 103, 96),
                green: Rgb(9, 104, 78),
                mint: Rgb(219, 244, 232),
                blue: Rgb(52, 85, 148),
                sky: Rgb(234, 241, 253),
                amber: Rgb(146, 78, 12),
                red: Rgb(168, 49, 45),
                rose: Rgb(255, 234, 231),
                outline: Rgb(22, 73, 62),
            },
            Appearance::Dark => Self {
                paper: Rgb(24, 27, 28),
                panel: Rgb(38, 44, 44),
                text: Rgb(243, 246, 244),
                dim: Rgb(164, 176, 172),
                green: Rgb(125, 224, 183),
                mint: Rgb(32, 63, 54),
                blue: Rgb(154, 191, 251),
                sky: Rgb(34, 52, 73),
                amber: Rgb(255, 199, 133),
                red: Rgb(255, 155, 150),
                rose: Rgb(72, 41, 41),
                outline: Rgb(66, 148, 120),
            },
        }
    }
}

fn add<'a>(rows: &mut Vec<Line<'a>>, s: &'a str, width: usize, color: Color) {
    rows.extend(
        wrap(s, width)
            .into_iter()
            .map(|part| Line::from(part.fg(color))),
    );
}
fn truncate(s: &str, width: usize) -> String {
    if s.width() <= width {
        return s.to_owned();
    }
    if width == 0 {
        return String::new();
    }
    let mut result = String::new();
    let mut used = 1;
    for g in s.graphemes(true) {
        used += g.width();
        if used > width {
            break;
        }
        result.push_str(g);
    }
    result.push('…');
    result
}
fn line(area: Rect, y: u16) -> Rect {
    Rect::new(area.x, y, area.width, 1)
}
fn inset(area: Rect, margin: u16) -> Rect {
    Rect::new(
        area.x + margin,
        area.y,
        area.width.saturating_sub(margin * 2),
        area.height,
    )
}

/// Draw the right text only when it fits, keeping the left status readable.
fn split(f: &mut Frame, area: Rect, left: Line<'_>, right: Line<'_>) {
    if left.width() + right.width() + 2 <= area.width as usize {
        f.render_widget(right.right_aligned(), area);
    }
    f.render_widget(left, area);
}

fn header(f: &mut Frame, area: Rect, v: &View, closed: bool, p: Palette) {
    let (state, color) = if closed {
        ("连接中断", p.red)
    } else if v.session.is_empty() {
        ("连接中", p.dim)
    } else if !v.owner {
        ("观察", p.amber)
    } else if v.pending.is_some() {
        ("等待审批", p.amber)
    } else {
        (v.phase.as_str(), p.green)
    };
    f.render_widget(Block::default().bg(p.panel), area);
    let mut left = vec!["CordiAct".fg(p.green).bold(), "   ".into(), state.fg(color)];
    if area.width >= 32 {
        let project = Path::new(&v.root)
            .file_name()
            .and_then(|s| s.to_str())
            .map(visible)
            .unwrap_or_default();
        let budget = usize::from(area.width).saturating_sub(15 + state.width());
        left.push("   ".into());
        if budget > 17 {
            left.push(truncate(&project, (budget / 2).min(28)).fg(p.dim));
            left.push(" / ".fg(p.dim));
        }
        left.push(
            truncate(
                &v.session,
                if budget > 17 {
                    (budget / 2).saturating_sub(3)
                } else {
                    budget
                },
            )
            .fg(p.text),
        );
    }
    let right = if v.pending.is_some() {
        Line::from("操作审批".fg(p.amber).bold())
    } else if !v.owner && !v.session.is_empty() {
        Line::from("/takeover  接管".fg(p.amber))
    } else {
        Line::from("F4  切换主题".fg(p.dim))
    };
    split(f, inset(area, 1), Line::from(left), right);
}

fn detail<'a>(rows: &mut Vec<Line<'a>>, e: &'a Event, width: usize, p: Palette) {
    let color = match e.kind.as_str() {
        "user" => p.blue,
        "assistant" | "ok" | "memory" | "team" => p.green,
        "error" | "failed" | "conflict" | "denied" => p.red,
        "unknown" | "interrupted" | "plan" => p.amber,
        _ => p.dim,
    };
    if matches!(e.kind.as_str(), "started" | "ok" | "review") && !e.text.contains('\n') {
        let title = e
            .text
            .rsplit_once(" · ")
            .map_or(e.text.as_str(), |(title, _)| title);
        let title = title
            .rsplit_once(" · 版本 ")
            .filter(|(_, v)| v.len() >= 32 && v.chars().all(|c| c.is_ascii_hexdigit()))
            .map_or(title, |(s, _)| s);
        let marker = if e.kind == "ok" { "  ✓ " } else { "  · " };
        for (i, part) in wrap(title, width - 4).iter().enumerate() {
            rows.push(Line::from(vec![
                if i == 0 { marker } else { "    " }.fg(color),
                (*part).fg(p.dim),
            ]));
        }
        return;
    }
    if !rows.is_empty() {
        rows.push(Line::raw(""));
    }
    rows.push(Line::from(vec![
        event_title(&e.kind).fg(color).bold(),
        format!("  #{}", e.seq).fg(p.dim),
    ]));
    let mut fenced = false;
    for source in e.text.split('\n') {
        let delimiter = e.kind == "assistant" && source.starts_with("```");
        let (fg, bg) = if delimiter {
            (p.green, p.panel)
        } else if fenced {
            (p.text, p.panel)
        } else if e.kind == "user" {
            (p.text, p.mint)
        } else {
            (p.text, p.paper)
        };
        if delimiter {
            fenced = !fenced;
        }
        for part in wrap(source, width) {
            rows.push(Line::from(part.fg(fg)).bg(bg));
        }
    }
}

fn information<'a>(rows: &mut Vec<Line<'a>>, page: &'a str, w: usize, p: Palette) {
    for (i, source) in page.split('\n').enumerate() {
        let color = if i == 0 {
            p.green
        } else if source.starts_with('#') {
            p.blue
        } else {
            p.text
        };
        for part in wrap(source, w) {
            let row = if i == 0 {
                Line::from(part.fg(color).bold())
            } else if let Some((name, desc)) = part
                .split_once("  ")
                .filter(|(name, _)| name.starts_with('/'))
            {
                Line::from(vec![name.fg(p.green), "  ".into(), desc.fg(p.text)])
            } else {
                Line::from(part.fg(color))
            };
            rows.push(row);
        }
    }
}

fn fill_line(mut line: Line<'_>, width: usize, bg: Color) -> Line<'_> {
    let pad = width.saturating_sub(line.width());
    line.spans.push(" ".repeat(pad).into());
    line.bg(bg)
}

fn approval<'a>(
    rows: &mut Vec<Line<'a>>,
    a: &'a cordiact_protocol::Approval,
    w: usize,
    p: Palette,
) {
    rows.extend(
        wrap(&a.title, w)
            .into_iter()
            .map(|s| Line::from(s.fg(p.amber).bold())),
    );
    rows.push(Line::raw(""));
    for source in a.preview.split('\n') {
        let (fg, bg) = if source.starts_with('+') {
            (p.green, p.mint)
        } else if source.starts_with('-') {
            (p.red, p.rose)
        } else if source.starts_with("@@") {
            (p.blue, p.sky)
        } else {
            (p.text, p.paper)
        };
        for part in wrap(source, w) {
            let line = Line::from(part.fg(fg));
            rows.push(if bg == p.paper {
                line
            } else {
                fill_line(line, w, bg)
            });
        }
    }
}

fn welcome(f: &mut Frame, area: Rect, v: &View, p: Palette) {
    let roomy = area.width >= 80 && area.height >= 13;
    let x = if roomy {
        let left = area.x + (area.width - 78) / 2;
        cat(f, left, area.y + (area.height - 11) / 2, p);
        left + 48
    } else {
        area.x + area.width.saturating_sub(32) / 2
    };
    let mut rows = vec![
        Line::from("想在这个项目里做什么？".fg(p.text).bold()),
        Line::raw(""),
    ];
    for (cmd, title) in [
        ("inspect", "项目概览"),
        ("search", "搜索代码"),
        ("read", "阅读文件"),
        ("changes", "文件变更"),
        ("login", "登录 ChatGPT"),
    ] {
        if cmd != "login" && !v.catalog.actions.iter().any(|a| a.id == cmd) {
            continue;
        }
        if area.height < 9 && rows.len() + 1 >= area.height as usize {
            break;
        }
        rows.push(Line::from(vec![
            format!("/{cmd:<11}").fg(p.green),
            title.fg(p.text),
        ]));
    }
    if area.height >= 9 {
        rows.push(Line::raw(""));
        rows.push(Line::from(vec![
            "Ctrl+K      ".fg(p.dim),
            "查找命令".fg(p.dim),
        ]));
    }
    let y = area.y + area.height.saturating_sub(rows.len() as u16) / 2;
    f.render_widget(
        Paragraph::new(rows),
        Rect::new(x, y, area.right() - x, area.bottom() - y),
    );
}

// Two pixels per cell. The terminal and graphical workbench share one sprite.
fn cat(f: &mut Frame, x: u16, y: u16, p: Palette) {
    use Color::Rgb;
    let color = |c: u8| match c {
        b'k' => p.outline,
        b's' => Rgb(66, 189, 144),
        b'm' => Rgb(117, 226, 183),
        b'h' => Rgb(204, 251, 226),
        b'o' => Rgb(255, 182, 87),
        b'a' => Rgb(34, 146, 115),
        b'b' => Rgb(18, 57, 50),
        b'f' => Rgb(190, 250, 213),
        _ => p.paper,
    };
    let mut lines = include_str!("../../../../assets/companion.txt").lines();
    for dy in 0..11 {
        let Some((top, bottom)) = lines.next().zip(lines.next()) else {
            break;
        };
        for (dx, (a, b)) in top.bytes().zip(bottom.bytes()).enumerate() {
            let cell = &mut f.buffer_mut()[(x + dx as u16, y + dy)];
            if a == b {
                cell.set_char(' ').set_bg(color(b));
            } else if a == b'.' {
                cell.set_char('▄').set_fg(color(b)).set_bg(p.paper);
            } else {
                cell.set_char('▀').set_fg(color(a)).set_bg(color(b));
            }
        }
    }
}

fn command_picker(f: &mut Frame, area: Rect, v: &View, picker: &Picker, p: Palette) {
    let choices = match_actions(&v.catalog.actions, &picker.query);
    let selected = picker.selected.min(choices.len().saturating_sub(1));
    let w = usize::from(area.width);
    let roomy = area.height >= 14;
    let top = area.y + if roomy { 2 } else { 1 };
    let count = usize::from(area.bottom() - top - if roomy { 6 } else { 4 }).max(1);
    let first = (selected.saturating_sub(count / 2)).min(choices.len().saturating_sub(count));
    let title = if w < 38 { "命令" } else { "查找命令" };
    let input = Line::from(vec![
        title.fg(p.green).bold(),
        "  ".into(),
        truncate(&picker.query, w.saturating_sub(12)).fg(p.text),
    ]);
    let col = (input.width() as u16).min(area.width - 1);
    f.render_widget(Paragraph::new(input).bg(p.panel), line(area, top));
    f.set_cursor_position(Position::new(area.x + col, top));
    let mut rows = vec![];
    for (i, a) in choices.iter().enumerate().skip(first).take(count) {
        let active = i == selected;
        let bg = if active { p.mint } else { p.paper };
        let id_width = if w >= 54 {
            20
        } else if w >= 32 {
            16
        } else {
            12
        };
        let command = format!("/{}", truncate(&a.id, id_width - 2));
        let title = truncate(&a.title, if w >= 68 { 19 } else { w - id_width - 3 });
        let mut entry = vec![
            if active { " › " } else { "   " }.fg(p.green),
            format!("{command:<id_width$}").fg(p.green),
            title.clone().fg(p.text),
        ];
        if w >= 68 {
            entry.push(" ".repeat(21usize.saturating_sub(title.width())).into());
            entry.push(truncate(&a.description, w - 24 - id_width).fg(p.dim));
        }
        rows.push(fill_line(Line::from(entry), w, bg));
    }
    if choices.is_empty() {
        rows.push(Line::from("没有匹配的命令".fg(p.dim)));
    }
    f.render_widget(
        Paragraph::new(rows),
        Rect::new(area.x, top + 2, area.width, count as u16),
    );
    if roomy && let Some(action) = choices.get(selected) {
        let details = wrap(&action.description, w)
            .into_iter()
            .take(2)
            .map(|part| Line::from(part.fg(p.text)))
            .collect::<Vec<_>>();
        f.render_widget(
            Paragraph::new(details),
            Rect::new(area.x, area.bottom() - 3, area.width, 2),
        );
    }
    let hint = if w >= 40 {
        "↑ ↓  选择    Enter  填入    Esc  返回"
    } else {
        "↑↓ 选择  Enter 填入  Esc"
    };
    split(
        f,
        line(area, area.bottom() - 1),
        Line::from(hint.fg(p.dim)),
        Line::from(format!("共 {} 个", choices.len()).fg(p.dim)),
    );
}

impl App {
    fn permission_screen(
        &mut self,
        f: &mut Frame,
        area: Rect,
        p: Palette,
        menu: super::PermissionMenu,
    ) {
        let w = usize::from(area.width);
        let h = area.height;
        let v = &self.view;
        if menu.confirming {
            let mut rows = vec![Line::from("确认完全访问".fg(p.red).bold()), Line::raw("")];
            add(
                &mut rows,
                "接下来，命令将以你的 Linux 用户权限运行。可读写项目外的文件、访问凭据和网络，修改前不再逐项询问。",
                w,
                p.text,
            );
            rows.push(Line::raw(""));
            add(
                &mut rows,
                "只对本次控制连接有效。切档、退出或移交控制权即可撤销。MCP 和手机工具仍需单独确认。",
                w,
                p.text,
            );
            self.step = usize::from(h - 3);
            self.limit = rows.len().saturating_sub(self.step);
            self.offset = self.limit.min(self.offset);
            f.render_widget(
                Paragraph::new(
                    rows.into_iter()
                        .skip(self.offset)
                        .take(self.step)
                        .collect::<Vec<_>>(),
                ),
                Rect::new(area.x, 2, area.width, h - 3),
            );
            let hint = if self.offset == self.limit {
                "f 确认开启  Esc 取消"
            } else {
                "n 下一页  Esc 取消"
            };
            f.render_widget(Line::from(hint.fg(p.red).bold()), line(area, h - 1));
            return;
        }
        let top = if h >= 18 { 4 } else { 2 };
        f.render_widget(
            Line::from("分档权限  ·  F6".fg(p.green).bold()),
            line(area, top - 1),
        );
        for (i, level) in Permission::ALL.into_iter().enumerate() {
            let selected = i == menu.index;
            let active = level == v.settings.permissions;
            let fg = if level == Permission::Full {
                p.red
            } else if selected {
                p.green
            } else {
                p.text
            };
            let mark = if active { "  当前" } else { "" };
            let name = format!(
                " {} {}  {}{}",
                if selected { "›" } else { " " },
                i + 1,
                level.label(),
                mark
            );
            let row = Line::from(name.fg(fg).bold()).bg(if selected { p.mint } else { p.paper });
            f.render_widget(row, line(area, top + i as u16));
        }
        let level = Permission::ALL[menu.index];
        let mut rows = Vec::new();
        let reviewer = format!("审批模型  {}", v.reviewer_label());
        let current = format!("{}  ·  {}", level.boundary(), v.sandbox.detail);
        if h >= 17 {
            rows.push(Line::raw(""));
        }
        add(
            &mut rows,
            level.description(),
            w,
            if level == Permission::Full {
                p.red
            } else {
                p.text
            },
        );
        if h >= 17 {
            rows.push(Line::raw(""));
        }
        add(
            &mut rows,
            &current,
            w,
            if v.sandbox.available { p.dim } else { p.amber },
        );
        add(&mut rows, &reviewer, w, p.blue);
        add(
            &mut rows,
            "/reviewer api|chatgpt 模型名    /reviewer off",
            w,
            p.dim,
        );
        add(
            &mut rows,
            "审批会发送本次请求和操作内容，可能产生额外用量。MCP 仍需人工确认。",
            w,
            p.dim,
        );
        f.render_widget(
            Paragraph::new(rows),
            Rect::new(area.x, top + 5, area.width, h.saturating_sub(top + 6)),
        );
        let hint = if !v.owner {
            "观察中 · Esc 返回"
        } else if v.turn.is_some() {
            "任务结束后可切换 · Esc"
        } else if w >= 44 {
            "↑ ↓ 或 1–5 选择     Enter 应用     Esc 返回"
        } else {
            "1–5 选择 Enter 应用 Esc"
        };
        f.render_widget(Line::from(hint.fg(p.green).bold()), line(area, h - 1));
    }

    pub(super) fn draw(&mut self, f: &mut Frame) {
        let area = f.area();
        let p = Palette::new(self.appearance);
        let h = area.height;
        let inner = inset(area, 1);
        let w = usize::from(inner.width);
        f.render_widget(Block::default().bg(p.paper).fg(p.text), area);
        self.can_review = w >= 24 && h >= 9;
        if !self.can_review {
            f.render_widget(Paragraph::new("请放大终端 · Ctrl+D 退出").fg(p.amber), area);
            return;
        }
        let v = &self.view;
        header(f, line(area, 0), v, self.closed, p);
        if let Some(menu) = self.permissions {
            self.permission_screen(f, inner, p, menu);
            return;
        }
        if let Some(picker) = &self.picker {
            command_picker(f, inner, v, picker, p);
            return;
        }
        let reviewing = v.pending.is_some();
        let welcome_plan = v.account.welcome.is_some();
        let from_top = reviewing || welcome_plan || self.page.is_some();
        let padding = u16::from(h >= 17);
        let mut rows = Vec::new();
        let mut footer = 3;
        if let Some(a) = &v.pending {
            approval(&mut rows, a, w, p);
        } else if welcome_plan {
            add(&mut rows, "已授权使用 ChatGPT 套餐", w, p.green);
            add(&mut rows, &v.account.name, w, p.blue);
            rows.push(Line::raw(""));
            add(&mut rows, PLAN_NOTICE, w, p.text);
            rows.push(Line::raw(""));
            add(&mut rows, v.account.storage(), w, p.dim);
            add(&mut rows, &self.notice, w, p.amber);
        } else if let Some(page) = &self.page {
            information(&mut rows, page, w, p);
        } else {
            footer = self.prompt(f, area, p);
            for entry in timeline(&v.events) {
                match entry {
                    Activity::Event(e) => detail(&mut rows, e, w, p),
                    Activity::ModelCalls(calls) => rows.push(Line::from(
                        truncate(&format!("  · {} 次模型调用    F5 详情", calls.len()), w)
                            .fg(p.dim),
                    )),
                }
            }
            if !v.stream.is_empty() {
                rows.push(Line::raw(""));
                rows.push(Line::from("CordiAct  正在生成".fg(p.green).bold()));
                add(&mut rows, &v.stream, w, p.text);
            }
        }
        let height = h - footer - 1 - padding;
        let content = Rect::new(inner.x, 1 + padding, inner.width, height);
        self.step = usize::from(height.saturating_sub(1)).max(1);
        self.limit = rows.len().saturating_sub(usize::from(height));
        self.offset = self.offset.min(self.limit);
        let start = if from_top {
            self.offset
        } else {
            self.limit - self.offset
        };
        if !from_top && rows.is_empty() {
            welcome(f, content, v, p);
        } else {
            f.render_widget(
                Paragraph::new(
                    rows.into_iter()
                        .skip(start)
                        .take(height.into())
                        .collect::<Vec<_>>(),
                ),
                content,
            );
        }
        let counter = format!("{} / {}", self.offset + 1, self.limit + 1);
        if reviewing {
            self.review_footer(f, area, p, &counter);
        } else if welcome_plan {
            f.render_widget(
                Paragraph::new("u 管理用量   n 下页  p 上页").fg(p.dim),
                line(inner, h - 2),
            );
            if self.offset == self.limit {
                f.render_widget(
                    Paragraph::new("Enter 知道了").fg(p.green),
                    line(inner, h - 1),
                );
            }
        } else if self.page.is_some() {
            let hint = if self.history.is_some() {
                "  h 更早"
            } else {
                ""
            };
            f.render_widget(
                Paragraph::new(format!("{counter}  n 下页  p 上页{hint}")).fg(p.dim),
                line(inner, h - 2),
            );
            f.render_widget(
                Paragraph::new("回车返回对话").fg(p.green),
                line(inner, h - 1),
            );
        }
    }

    fn review_footer(&self, f: &mut Frame, area: Rect, p: Palette, counter: &str) {
        let h = area.height;
        let inner = inset(area, 1);
        let fast = area.width >= 48;
        let mut options = Vec::new();
        let mut key = |k: char, title: &str, fg: Color| {
            let active = self.choice == Some(k);
            options.push(
                format!(" {k} {title} ")
                    .fg(if active { p.paper } else { fg })
                    .bg(if active { fg } else { p.paper })
                    .bold(),
            );
        };
        if !self.view.owner {
            key('3', "接管", p.amber);
        } else if self.offset < self.limit {
            key('n', "下页", p.text);
            key('p', "上页", p.text);
            key('2', "拒绝", p.red);
        } else {
            key('1', "批准一次", p.green);
            key('2', "拒绝", p.red);
        }
        f.render_widget(Block::default().bg(p.panel), line(area, h - 3));
        let counter = format!("待审操作   {counter}");
        split(
            f,
            line(inner, h - 3),
            Line::from(counter.fg(p.amber).bold()),
            Line::from("仅授权本次操作".fg(p.dim)),
        );
        f.render_widget(Line::from(options), line(area, h - 2));
        let choice = self.choice.unwrap_or('_');
        let hint = if fast {
            format!("选择 {choice}    回车确认    Esc 取消选择    Ctrl+C 停止")
        } else {
            format!("选择 {choice}  回车确认")
        };
        f.render_widget(Line::from(hint.fg(p.dim)), line(inner, h - 1));
    }
    fn prompt(&self, f: &mut Frame, area: Rect, p: Palette) -> u16 {
        let v = &self.view;
        let inner = inset(area, 1);
        let h = area.height;
        let w = usize::from(inner.width);
        let max_lines = if h >= 22 {
            4
        } else if h >= 14 {
            2
        } else {
            1
        };
        let pad = u16::from(h >= 20);
        let draft = &self.draft;
        let body = wrap(&draft.value, w - 3);
        let before = wrap(&draft.value[..draft.at], w - 3);
        let width = before.last().map_or(0, |s| s.width());
        let row = before.len() - 1 + usize::from(width >= w - 3);
        let col = if width >= w - 3 { 0 } else { width };
        let count = body.len().max(row + 1).min(max_lines);
        let first = (row + 1).saturating_sub(count);
        let prompt_height = pad * 2 + count as u16;
        let top = h - 1 - prompt_height;
        let notice = if !self.notice.is_empty() {
            self.notice.clone()
        } else if !v.account.status.is_empty() {
            v.account.status.clone()
        } else if !v.owner && !v.session.is_empty() {
            "/takeover  接管会话".into()
        } else if self.offset > 0 {
            format!(
                "浏览记录  {} / {}   Esc 回到最新",
                self.offset + 1,
                self.limit + 1
            )
        } else if v.turn.is_some() {
            if let Some(b) = &v.team {
                format!("{}   F2 任务板   Ctrl+C 停止", b.counts())
            } else {
                "Ctrl+C  停止任务".into()
            }
        } else if let Some(m) = &v.memory
            && m.running > 0
        {
            format!("正在整理 {} 个回合的记忆   F3 记忆   F2 团队", m.running)
        } else if w >= 66 {
            "Ctrl+K 命令   F1 帮助   F2 团队   F3 记忆   F6 权限   Ctrl+D 退出".into()
        } else if w >= 48 {
            "Ctrl+K 命令  F2 团队  F3 记忆  F6 权限".into()
        } else if w >= 36 {
            "Ctrl+K 命令   F2 团队   F3 记忆".into()
        } else {
            "Ctrl+K 命令  F1 帮助".into()
        };
        f.render_widget(
            Line::from(notice.fg(if self.notice.is_empty() {
                p.dim
            } else {
                p.amber
            })),
            line(inner, top - 1),
        );
        f.render_widget(
            Block::default().bg(p.panel),
            Rect::new(0, top, area.width, prompt_height),
        );
        let placeholder = if v.owner {
            " 描述任务或输入 / 命令…"
        } else {
            " 输入 /takeover 接管…"
        };
        for index in 0..count {
            let current = first + index;
            let prefix = if current == row { " › " } else { "   " };
            let input = if draft.value.is_empty() {
                placeholder.fg(p.dim)
            } else {
                body.get(current).copied().unwrap_or("").fg(p.text)
            };
            f.render_widget(
                Line::from(vec![prefix.fg(p.green).bold(), input]),
                line(area, top + pad + index as u16),
            );
        }
        f.set_cursor_position(Position::new(
            3 + col as u16,
            top + pad + (row - first) as u16,
        ));
        let status = Line::from(vec![
            match v.settings.permissions {
                Permission::Full => "完全访问 · 可联网".fg(p.red).bold(),
                Permission::Manual => "允许提议修改 · 逐项确认".fg(p.green).bold(),
                level => level.label().fg(p.green).bold(),
            },
            "  ·  ".fg(p.dim),
            v.billing().fg(p.text),
        ]);
        let hint = if v.settings.provider == Provider::Chatgpt {
            if v.turn.is_some() {
                "Ctrl+C 停止    /usage 管理用量"
            } else {
                "Enter 发送    /usage 管理用量"
            }
        } else if v.turn.is_some() {
            "Ctrl+C 停止"
        } else if w >= 48 {
            "Enter 发送    Ctrl+J 换行"
        } else {
            "Enter 发送"
        };
        split(f, line(inner, h - 1), status, Line::from(hint.fg(p.dim)));
        prompt_height + 2
    }
}
