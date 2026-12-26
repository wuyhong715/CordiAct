use anyhow::Result;
use cordiact_protocol::{
    Command, Event, Link, Notice, PLAN_NOTICE, Project, Provider, Request, USAGE, View,
    event_title, open_browser, visible,
};
use crossterm::{
    event::{
        self, DisableBracketedPaste, EnableBracketedPaste, KeyCode, KeyEvent, KeyEventKind,
        KeyModifiers,
    },
    execute,
};
use ratatui::{
    Frame, Terminal,
    backend::CrosstermBackend,
    layout::{Position, Rect},
    style::{Color, Stylize},
    text::{Line, Span},
    widgets::Paragraph,
};
use std::{
    io::{self, Stdout},
    time::{Duration, Instant},
};
use unicode_segmentation::UnicodeSegmentation;
use unicode_width::UnicodeWidthStr;

const ACCENT: Color = Color::Rgb(97, 218, 186);
const DIM: Color = Color::Rgb(145, 161, 181);
const FG: Color = Color::Rgb(226, 233, 240);
const INFO: Color = Color::Rgb(140, 187, 255);
const WARN: Color = Color::Rgb(255, 200, 113);
const BAD: Color = Color::Rgb(255, 137, 136);
const PANEL: Color = Color::Rgb(29, 40, 53);

#[derive(Default)]
struct Draft {
    value: String,
    at: usize,
}
impl Draft {
    fn insert(&mut self, s: &str) {
        if self.value.len() + s.len() > 32768 {
            return;
        }
        self.value.insert_str(self.at, s);
        self.at += s.len();
        if self.at < self.value.len() {
            self.at = self
                .value
                .grapheme_indices(true)
                .find(|(i, _)| *i >= self.at)
                .map_or(self.value.len(), |(i, _)| i);
        }
    }
    fn left(&mut self) {
        self.at = self.value[..self.at]
            .grapheme_indices(true)
            .next_back()
            .map_or(0, |(i, _)| i);
    }
    fn right(&mut self) {
        self.at += self.value[self.at..]
            .graphemes(true)
            .next()
            .map_or(0, str::len);
    }
    fn back(&mut self) {
        let end = self.at;
        self.left();
        self.value.replace_range(self.at..end, "");
    }
    fn delete(&mut self) {
        let at = self.at;
        self.right();
        self.value.replace_range(at..self.at, "");
        self.at = at;
    }
}
fn wrap(text: &str, width: usize) -> Vec<&str> {
    let mut out = vec![];
    let width = width.max(2);
    for line in text.split('\n') {
        let (mut start, mut col) = (0, 0);
        for (i, g) in line.grapheme_indices(true) {
            let cells = g.width();
            if col + cells > width && i > start {
                out.push(&line[start..i]);
                start = i;
                col = 0;
            }
            col += cells;
        }
        out.push(&line[start..]);
    }
    out
}
fn add<'a>(rows: &mut Vec<Line<'a>>, s: &'a str, width: usize, color: Color) {
    rows.extend(
        wrap(s, width)
            .into_iter()
            .map(|part| Line::from(part.fg(color))),
    );
}
fn detail<'a>(rows: &mut Vec<Line<'a>>, e: &'a Event, w: usize) {
    let color = match e.kind.as_str() {
        "user" => INFO,
        "assistant" | "ok" | "memory" | "team" => ACCENT,
        "error" | "failed" | "conflict" | "denied" => BAD,
        "unknown" | "interrupted" | "plan" => WARN,
        _ => DIM,
    };
    let small = matches!(e.kind.as_str(), "started" | "ok") && !e.text.contains('\n');
    if small {
        let label = e.text.rsplit_once(" · ").map_or(&*e.text, |(s, _)| s);
        let mut line = Line::from(vec![
            Span::styled(if e.kind == "ok" { "  ✓ " } else { "  · " }, color),
            label.fg(DIM),
        ]);
        if line.width() > w {
            line = Line::from(vec![Span::raw("    "), label.fg(DIM)]);
        }
        rows.push(line);
    } else {
        rows.push(Line::raw(""));
        rows.push(Line::from(vec![
            event_title(&e.kind).fg(color).bold(),
            "  ".into(),
            format!("#{}", e.seq).fg(DIM),
        ]));
        add(rows, &e.text, w, FG);
    }
}
struct App {
    link: Link,
    view: View,
    draft: Draft,
    notice: String,
    page: Option<String>,
    board: bool,
    history: Option<String>,
    offset: usize,
    step: usize,
    limit: usize,
    choice: Option<char>,
    changed: Instant,
    closed: bool,
    can_review: bool,
}
impl App {
    fn new(project: Project) -> Self {
        Self {
            link: Link::open(project, "tui"),
            view: View::default(),
            draft: Draft::default(),
            notice: "连接底座…".into(),
            page: None,
            board: false,
            history: None,
            offset: 0,
            step: 1,
            limit: 0,
            choice: None,
            changed: Instant::now(),
            closed: false,
            can_review: false,
        }
    }
    fn poll(&mut self) -> bool {
        let mut dirty = false;
        while let Some(msg) = self.link.poll() {
            dirty = true;
            match msg {
                Notice::View(v) => {
                    let ticket = |v: &View| {
                        v.pending
                            .as_ref()
                            .map(|a| (a.operation.clone(), a.ticket.clone()))
                    };
                    if ticket(&self.view) != ticket(&v)
                        || self.view.account.welcome != v.account.welcome
                        || self.view.session != v.session
                        || self.view.root != v.root
                    {
                        self.choice = None;
                        self.offset = 0;
                        self.page = None;
                        self.board = false;
                        self.history = None;
                        self.changed = Instant::now();
                        if self.view.root != v.root || self.view.session != v.session {
                            self.notice.clear();
                            if !self.view.root.is_empty() {
                                self.draft = Draft::default();
                            }
                        }
                    }
                    if self.view.account.login_pending && !v.account.login_pending {
                        self.page = None;
                        self.offset = 0;
                        self.history = None;
                    }
                    if self.view.account.status != v.account.status && !v.account.login_pending {
                        self.notice.clear();
                    }
                    if self.board {
                        self.page = Some(v.board_info());
                    }
                    self.view = *v;
                }
                Notice::Submitted { line, error } => {
                    if let Some(error) = error {
                        self.notice = error;
                    } else if self.draft.value == line {
                        self.draft = Draft::default();
                    }
                }
                Notice::Login { opened, .. } => {
                    self.notice = if opened {
                        "请在浏览器授权 · /login-link 手动打开"
                    } else {
                        "请用 /login-link 查看授权链接"
                    }
                    .into();
                }
                Notice::Info(s) => self.notice = s,
                Notice::Disconnected(s) => {
                    self.notice = s;
                    self.closed = true;
                    self.view.pending = None;
                    self.page = None;
                    self.history = None;
                }
                Notice::History(events) => {
                    self.offset = 0;
                    if events.is_empty() {
                        self.page = Some("已到达最早记录".into());
                        self.history = None;
                    } else {
                        self.history = events.first().map(|e| e.seq.clone());
                        self.page = Some(
                            events
                                .iter()
                                .map(|e| {
                                    format!("#{}  {}\n{}", e.seq, event_title(&e.kind), e.text)
                                })
                                .collect::<Vec<_>>()
                                .join("\n\n"),
                        );
                    }
                }
            }
        }
        dirty
    }
    fn send(&mut self, result: Result<Request>) {
        if let Err(e) = result.and_then(|req| self.link.send(req)) {
            self.notice = visible(&e.to_string());
        }
    }
    fn submit(&mut self) -> bool {
        let line = self.draft.value.trim().to_string();
        if line.is_empty() {
            return false;
        }
        if matches!(line.as_str(), "/quit" | "/exit" | "/q") {
            return true;
        }
        self.notice.clear();
        self.offset = 0;
        if line == "/edit-plan" {
            self.draft = Draft::default();
            self.draft
                .insert(&self.view.edit_plan(&self.view.plan.text));
            return false;
        } else if line == "/login-link" {
            self.history = None;
            self.page = self.link.login_link().map(|url| {
                format!("在与底座同机的浏览器中打开。仅供本次登录，请勿转发或粘贴到会话。\n\n{url}")
            });
            if self.page.is_none() {
                self.notice = "请先在此客户端用 /login 发起登录".into();
            }
        } else if let Some(info) = self.view.info(&line) {
            self.board = matches!(line.as_str(), "/board" | "/team");
            self.page = Some(info);
            self.history = None;
        } else if line == "/usage" {
            if open_browser(USAGE).is_err() {
                self.notice = USAGE.into();
            }
        } else {
            match self.link.submit(&self.view, &self.draft.value) {
                Ok(()) => self.page = None,
                Err(e) => self.notice = visible(&e.to_string()),
            }
            return false;
        }
        self.draft = Draft::default();
        false
    }
    fn move_page(&mut self, down: bool, n: usize) {
        let from_top = self.view.pending.is_some()
            || self.page.is_some()
            || self.view.account.welcome.is_some();
        if down == from_top {
            self.offset = (self.offset + n).min(self.limit);
        } else {
            self.offset = self.offset.saturating_sub(n);
        }
    }
    fn key(&mut self, key: KeyEvent) -> bool {
        if key.kind == KeyEventKind::Release {
            return false;
        }
        use KeyCode::*;
        let ctrl = key.modifiers.contains(KeyModifiers::CONTROL);
        match key.code {
            Char('d') if ctrl => return true,
            Char('c') if ctrl => {
                if self.view.turn.is_some() && self.view.owner {
                    self.send(self.view.cancel().map(|c| self.view.control(c)));
                } else if !self.draft.value.is_empty() {
                    self.draft = Draft::default();
                } else {
                    return true;
                }
            }
            PageUp => self.move_page(false, self.step),
            PageDown => self.move_page(true, self.step),
            Up => self.move_page(false, 1),
            Down => self.move_page(true, 1),
            _ if self.view.pending.is_some() => {
                if self.changed.elapsed() < Duration::from_millis(220) {
                    return false;
                }
                match key.code {
                    Char(' ' | 'n') => self.move_page(true, self.step),
                    Char('p') => self.move_page(false, self.step),
                    Char(c @ '1'..='3') => self.choice = Some(c),
                    Backspace | Esc => self.choice = None,
                    Enter => match self.choice.take() {
                        Some('1')
                            if self.view.owner && self.can_review && self.offset == self.limit =>
                        {
                            self.send(self.view.decide(true).map(|c| self.view.control(c)))
                        }
                        Some('2') if self.view.owner => {
                            self.send(self.view.decide(false).map(|c| self.view.control(c)))
                        }
                        Some('3') if !self.view.owner => self.send(Ok(self.view.takeover())),
                        _ => {}
                    },
                    _ => {}
                }
            }
            _ if self.view.account.welcome.is_some() => match key.code {
                Char('n' | ' ') => self.move_page(true, self.step),
                Char('p') => self.move_page(false, self.step),
                Char('u') => {
                    if open_browser(USAGE).is_err() {
                        self.notice = USAGE.into();
                    }
                }
                Enter
                    if self.can_review
                        && self.offset == self.limit
                        && self.changed.elapsed() >= Duration::from_millis(220) =>
                {
                    if let Some(ticket) = self.view.account.welcome.clone() {
                        self.send(Ok(self.view.control(Command::AcknowledgePlan { ticket })));
                        self.notice.clear();
                    }
                }
                _ => {}
            },
            _ if self.page.is_some() => match key.code {
                Char(' ') | Char('n') => self.move_page(true, self.step),
                Char('p') => self.move_page(false, self.step),
                Char('h') if self.history.is_some() => self.send(Ok(Request::History {
                    before: self.history.clone().unwrap_or_default(),
                })),
                _ => {
                    self.page = None;
                    self.board = false;
                    self.offset = 0;
                    self.history = None;
                }
            },
            F(2) => {
                self.board = true;
                self.page = Some(self.view.board_info());
                self.offset = 0;
            }
            F(3) => {
                self.page = Some(match &self.view.memory {
                    Some(s) => format!(
                        "项目记忆 · 当前项目与推理路线\n{}\n\n/memory  查看记忆和来源\n/remember 内容    /forget 编号\n/memory on    /memory off\n/memory use on|off    /memory learn on|off\n/memory model current|local|模型名\n/memory chat default|read|off\n\n{}\n回忆会把选中条目交给当前模型。自动生成每轮最多额外请求两次，可能计费。未选模型时本地提取。",
                        s.label(),
                        s.activity()
                    ),
                    None => "记忆插件未启用。用 /plugins 检查当前组合。".into(),
                });
                self.offset = 0;
            }
            F(1) => {
                self.page = Some(self.view.help());
                self.offset = 0;
            }
            Esc => {
                self.offset = 0;
                self.notice.clear();
            }
            Backspace => self.draft.back(),
            Delete => self.draft.delete(),
            Left => self.draft.left(),
            Right => self.draft.right(),
            Home => self.draft.at = 0,
            End => self.draft.at = self.draft.value.len(),
            Char('a') if ctrl => self.draft.at = 0,
            Char('e') if ctrl => self.draft.at = self.draft.value.len(),
            Char('u') if ctrl => self.draft = Draft::default(),
            Char('j') if ctrl => self.draft.insert("\n"),
            Enter
                if key
                    .modifiers
                    .intersects(KeyModifiers::SHIFT | KeyModifiers::ALT) =>
            {
                self.draft.insert("\n")
            }
            Enter => return self.submit(),
            Char(ch) if !ctrl && !ch.is_control() => self.draft.insert(&ch.to_string()),
            _ => {}
        }
        false
    }
    fn paste(&mut self, text: &str) {
        if self.view.pending.is_some() || self.view.account.welcome.is_some() {
            self.choice = None;
            return;
        }
        let plain = text.replace("\r\n", "\n").replace('\r', "\n");
        self.draft.insert(&visible(&plain));
    }
    fn draw(&mut self, f: &mut Frame) {
        let size = f.area();
        let h = size.height;
        let w = size.width.saturating_sub(2) as usize;
        self.can_review = w >= 24 && h >= 9;
        if !self.can_review {
            f.render_widget(Paragraph::new("请放大终端 · Ctrl+D 退出").fg(WARN), size);
            return;
        }
        let v = &self.view;
        let full = |y| Rect::new(0, y, size.width, 1);
        let line = |y| Rect::new(1, y, w as u16, 1);
        let status = if self.closed {
            "连接中断"
        } else if v.session.is_empty() {
            "连接中"
        } else if !v.owner {
            "观察"
        } else {
            &v.phase
        };
        let header = Line::from(vec![
            "  CordiAct  ".fg(ACCENT).bold(),
            status.fg(FG),
            "  ·  ".fg(DIM),
            v.session.as_str().fg(INFO),
            "   ".into(),
            visible(&v.root).fg(DIM),
        ])
        .bg(PANEL);
        f.render_widget(Paragraph::new(header).bg(PANEL), full(0));
        let mut rows = vec![];
        let mut footer = 3;
        let mut from_top = false;
        if let Some(a) = &v.pending {
            from_top = true;
            add(&mut rows, &a.title, w, WARN);
            rows.push(Line::raw(""));
            for l in a.preview.split('\n') {
                let color = if l.starts_with('+') {
                    ACCENT
                } else if l.starts_with('-') {
                    BAD
                } else if l.starts_with("@@") {
                    INFO
                } else {
                    FG
                };
                add(&mut rows, l, w, color);
            }
        } else if v.account.welcome.is_some() {
            from_top = true;
            add(&mut rows, "已授权使用 ChatGPT 套餐", w, ACCENT);
            add(&mut rows, &v.account.name, w, INFO);
            rows.push(Line::raw(""));
            add(&mut rows, PLAN_NOTICE, w, FG);
            rows.push(Line::raw(""));
            add(&mut rows, v.account.storage(), w, DIM);
            add(&mut rows, &self.notice, w, WARN);
        } else if let Some(page) = &self.page {
            from_top = true;
            add(&mut rows, page, w, FG);
        } else {
            footer = 4;
            if v.events.is_empty() {
                rows.push(Line::raw(""));
                add(&mut rows, "从这个项目开始", w, ACCENT);
                rows.push(Line::raw(""));
                add(&mut rows, "/inspect    阅读项目约定", w, FG);
                add(&mut rows, "/search     搜索代码", w, FG);
                add(&mut rows, "/login      Continue with ChatGPT", w, FG);
                if v.memory.is_some() {
                    add(&mut rows, "/memory     管理项目记忆", w, FG);
                }
                if v.allows("team") {
                    add(&mut rows, "/team       组建协作团队", w, FG);
                }
                add(&mut rows, "/help       所有命令与插件", w, FG);
            }
            for e in &v.events {
                detail(&mut rows, e, w);
            }
            if !v.stream.is_empty() {
                add(&mut rows, &v.stream, w, ACCENT);
            }
        }
        let height = h - footer - 1;
        self.step = usize::from(height.saturating_sub(1)).max(1);
        self.limit = rows.len().saturating_sub(usize::from(height));
        self.offset = self.offset.min(self.limit);
        let start = if from_top {
            self.offset
        } else {
            self.limit - self.offset
        };
        f.render_widget(
            Paragraph::new(
                rows.into_iter()
                    .skip(start)
                    .take(height.into())
                    .collect::<Vec<_>>(),
            ),
            Rect::new(1, 1, w as u16, height),
        );
        let counter = format!("{} / {}", self.offset + 1, self.limit + 1);
        if v.pending.is_some() {
            let options = if !v.owner {
                "3 接管"
            } else if self.offset < self.limit {
                "n 下页  p 上页  2 拒绝"
            } else {
                "1 批准一次  2 拒绝"
            };
            f.render_widget(
                Paragraph::new(format!(" 待审操作   {counter}"))
                    .fg(WARN)
                    .bg(PANEL),
                full(h - 3),
            );
            f.render_widget(Paragraph::new(options).bold().fg(FG), line(h - 2));
            f.render_widget(
                Paragraph::new(format!(
                    "选择 {}   回车确认 · Ctrl+C 停止",
                    self.choice.unwrap_or('_')
                ))
                .fg(DIM),
                line(h - 1),
            );
        } else if v.account.welcome.is_some() {
            f.render_widget(
                Paragraph::new("u 管理用量   n 下页  p 上页").fg(DIM),
                line(h - 2),
            );
            if self.offset == self.limit {
                f.render_widget(Paragraph::new("Enter 知道了").fg(ACCENT), line(h - 1));
            }
        } else if self.page.is_some() {
            let hint = if self.history.is_some() {
                "h 更早"
            } else {
                ""
            };
            f.render_widget(
                Paragraph::new(format!("{counter}  n 下页  p 上页  {hint}")).fg(DIM),
                line(h - 2),
            );
            f.render_widget(Paragraph::new("回车返回会话").fg(ACCENT), line(h - 1));
        } else {
            let notice = if !self.notice.is_empty() {
                self.notice.clone()
            } else if !v.account.status.is_empty() {
                v.account.status.clone()
            } else if !v.owner && !v.session.is_empty() {
                "/takeover 接管会话".into()
            } else if self.offset > 0 {
                format!("浏览记录  {counter} · Esc 回到最新")
            } else if v.turn.is_some() {
                if let Some(b) = &v.team {
                    format!("{}   F2 任务板   Ctrl+C 停止", b.counts())
                } else {
                    "Ctrl+C 停止任务".into()
                }
            } else {
                if let Some(m) = &v.memory
                    && m.running > 0
                {
                    format!("正在整理 {} 个回合的记忆   F3 记忆   F2 团队", m.running)
                } else {
                    "/help 命令   F2 团队   F3 记忆   /quit 退出".into()
                }
            };
            f.render_widget(
                Paragraph::new(notice).fg(if self.notice.is_empty() { DIM } else { WARN }),
                line(h - 4),
            );
            let body = wrap(&self.draft.value, w - 3);
            let before = wrap(&self.draft.value[..self.draft.at], w - 3);
            let index = before.len() - 1;
            let before_width = before[index].width();
            let row = if before_width >= w - 3 {
                index + 1
            } else {
                index
            };
            let col = if row > index { 0 } else { before_width };
            let text = body.get(row).copied().unwrap_or("");
            let placeholder = if v.owner {
                "输入任务或 / 命令…"
            } else {
                "输入 /takeover 接管…"
            };
            let field = Line::from(vec![
                " › ".fg(ACCENT).bold(),
                if self.draft.value.is_empty() {
                    placeholder.fg(DIM)
                } else {
                    text.fg(FG)
                },
            ]);
            f.render_widget(Paragraph::new(field).bg(PANEL), full(h - 3));
            f.set_cursor_position(Position::new(3 + col as u16, h - 3));
            let status = Line::from(vec![
                v.settings.mode.label().fg(ACCENT),
                "  ·  ".fg(DIM),
                v.billing().fg(INFO),
            ]);
            f.render_widget(Paragraph::new(status), line(h - 2));
            let hint = if v.settings.provider == Provider::Chatgpt {
                if v.turn.is_some() {
                    "Ctrl+C 停止   /usage 管理用量"
                } else {
                    "Enter 发送   /usage 管理用量"
                }
            } else if v.turn.is_some() {
                "Ctrl+C 停止"
            } else {
                "Enter 发送  Ctrl+J 换行"
            };
            f.render_widget(Paragraph::new(hint).fg(DIM), line(h - 1));
        }
    }
}
fn run(terminal: &mut Terminal<CrosstermBackend<Stdout>>, mut app: App) -> Result<()> {
    let mut dirty = true;
    loop {
        dirty |= app.poll();
        if dirty {
            terminal.draw(|f| app.draw(f))?;
            dirty = false;
        }
        if !event::poll(Duration::from_millis(40))? {
            continue;
        }
        match event::read()? {
            event::Event::Key(k) => {
                if app.key(k) {
                    break;
                }
            }
            event::Event::Paste(text) => app.paste(&text),
            event::Event::Resize(_, _) => {}
            _ => continue,
        }
        dirty = true;
    }
    Ok(())
}
pub fn start(project: Project) -> Result<()> {
    let mut terminal = ratatui::try_init()?;
    let result = (|| {
        execute!(io::stdout(), EnableBracketedPaste)?;
        run(&mut terminal, App::new(project))
    })();
    let _ = execute!(io::stdout(), DisableBracketedPaste);
    ratatui::restore();
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn graphemes_and_width() {
        let mut d = Draft::default();
        d.insert("你e\u{301}界");
        d.left();
        d.back();
        assert_eq!(d.value, "你界");
        d.delete();
        assert_eq!(d.value, "你");
        assert_eq!(wrap("你好a\n行", 4), vec!["你好", "a", "行"]);
    }
}
