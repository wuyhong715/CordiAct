use anyhow::Result;
use cordiact_protocol::{
    Appearance, Command, Event, Link, Notice, Permission, Project, Request, USAGE, View,
    command_prefix, event_title, match_actions, open_browser, visible,
};
use crossterm::{
    event::{
        self, DisableBracketedPaste, EnableBracketedPaste, KeyCode, KeyEvent, KeyEventKind,
        KeyModifiers,
    },
    execute,
};
use ratatui::{Terminal, backend::CrosstermBackend};
use std::{
    io::{self, Stdout},
    time::{Duration, Instant},
};
use unicode_segmentation::UnicodeSegmentation;
use unicode_width::UnicodeWidthStr;

mod render;

fn event_log<'a>(events: impl Iterator<Item = &'a Event>) -> String {
    events
        .map(|e| format!("#{}  {}\n{}", e.seq, event_title(&e.kind), e.text))
        .collect::<Vec<_>>()
        .join("\n\n")
}

#[derive(Default)]
struct Picker {
    query: String,
    selected: usize,
}

impl Picker {
    fn new(draft: &str) -> Self {
        Self {
            query: command_prefix(draft).unwrap_or("").to_owned(),
            selected: 0,
        }
    }
    fn insert(&mut self, text: &str) {
        if self.query.len() + text.len() <= 512 && !text.contains(['\n', '\r']) {
            self.query.push_str(text);
            self.selected = 0;
        }
    }
}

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
#[derive(Clone, Copy)]
struct PermissionMenu {
    index: usize,
    confirming: bool,
}

struct App {
    permissions: Option<PermissionMenu>,
    appearance: Appearance,
    picker: Option<Picker>,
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
            permissions: None,
            appearance: Appearance::load(Appearance::Light),
            picker: None,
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
        self.link.track_draft(&self.draft.value);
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
                        self.permissions = None;
                        self.choice = None;
                        self.picker = None;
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
                    if self.view.epoch != v.epoch || v.turn != self.view.turn {
                        self.permissions = None;
                    }
                    v.sync_takeover_notice(&self.view, &mut self.notice);
                    if self.board {
                        self.page = Some(v.board_info());
                    }
                    self.view = *v;
                }
                Notice::Submitted { line, error } => {
                    if let Some(error) = error {
                        self.notice = error;
                    } else if self.draft.value.starts_with(line.as_ref()) {
                        self.draft.value.drain(..line.len());
                        self.draft.at = self.draft.at.saturating_sub(line.len());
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
                    self.permissions = None;
                    self.picker = None;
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
                        self.history = self.view.earlier_cursor(&events).map(str::to_owned);
                        self.page = Some(event_log(events.iter()));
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
        if line == "/permissions" {
            self.show_permissions();
            self.draft = Draft::default();
            return false;
        }
        if line == "/" {
            self.picker = Some(Picker::default());
            self.draft = Draft::default();
            return false;
        }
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
    fn picker_key(&mut self, key: KeyEvent) {
        use KeyCode::*;
        let Some(picker) = self.picker.as_mut() else {
            return;
        };
        let options = match_actions(&self.view.catalog.actions, &picker.query);
        let ctrl = key.modifiers.contains(KeyModifiers::CONTROL);
        match key.code {
            Esc => self.picker = None,
            Char('c' | 'k') if ctrl => self.picker = None,
            Backspace => {
                if let Some((last, _)) = picker.query.grapheme_indices(true).next_back() {
                    picker.query.truncate(last);
                }
                picker.selected = 0;
            }
            Char('u') if ctrl => *picker = Picker::default(),
            Char(ch) if !ctrl && !ch.is_control() => picker.insert(&ch.to_string()),
            Up => picker.selected = picker.selected.saturating_sub(1),
            Down => picker.selected = (picker.selected + 1).min(options.len().saturating_sub(1)),
            Enter => {
                let Some(action) = options.get(picker.selected) else {
                    return;
                };
                let draft = &self.draft.value;
                let cmd = format!("/{} ", action.id);
                if draft.trim().is_empty()
                    || draft == &cmd
                    || command_prefix(draft).is_some_and(|prefix| action.id.starts_with(prefix))
                {
                    self.link.replace_draft();
                    self.draft = Draft::default();
                    self.draft.insert(&cmd);
                    self.notice.clear();
                } else {
                    self.notice = "已有草稿。请先提交，或按 Ctrl+U 清空。".into();
                }
                self.picker = None;
                self.offset = 0;
            }
            _ => {}
        }
    }
    fn show_permissions(&mut self) {
        self.history = None;
        self.board = false;
        self.page = None;
        self.offset = 0;
        self.permissions = Some(PermissionMenu {
            index: Permission::ALL
                .iter()
                .position(|p| *p == self.view.settings.permissions)
                .unwrap_or(0),
            confirming: false,
        });
    }

    fn permission_key(&mut self, key: KeyEvent, mut menu: PermissionMenu) {
        use KeyCode::*;
        let can_change =
            self.view.owner && self.view.turn.is_none() && !self.closed && self.can_review;
        if key.kind != KeyEventKind::Press {
            return;
        }
        if menu.confirming {
            if key.code == Char('f')
                && key.modifiers.is_empty()
                && can_change
                && self.offset == self.limit
                && self.changed.elapsed() >= Duration::from_millis(220)
            {
                self.send(Ok(self.view.control(Command::Permissions {
                    level: Permission::Full,
                    confirm: true,
                })));
                self.permissions = None;
            } else if matches!(key.code, Esc | F(6)) {
                self.permissions = Some(PermissionMenu {
                    confirming: false,
                    ..menu
                });
                self.offset = 0;
            } else if matches!(key.code, Down | PageDown | Char('n' | ' ')) {
                self.offset = (self.offset + self.step).min(self.limit);
            } else if matches!(key.code, Up | PageUp | Char('p')) {
                self.offset = self.offset.saturating_sub(self.step);
            }
            return;
        }
        match key.code {
            F(6) | Esc => {
                self.permissions = None;
                return;
            }
            Char(c @ '1'..='5') => menu.index = c as usize - '1' as usize,
            Down => menu.index = (menu.index + 1) % Permission::ALL.len(),
            Up => menu.index = (menu.index + Permission::ALL.len() - 1) % Permission::ALL.len(),
            Enter if can_change => {
                let level = Permission::ALL[menu.index];
                if level == Permission::Full {
                    menu.confirming = true;
                    self.changed = Instant::now();
                    self.offset = 0;
                } else {
                    self.send(Ok(self.view.control(Command::Permissions {
                        level,
                        confirm: false,
                    })));
                    self.permissions = None;
                    return;
                }
            }
            _ => {}
        }
        self.permissions = Some(menu);
    }

    fn key(&mut self, key: KeyEvent) -> bool {
        if key.kind == KeyEventKind::Release {
            return false;
        }
        use KeyCode::*;
        let ctrl = key.modifiers.contains(KeyModifiers::CONTROL);
        match key.code {
            Char('d') if ctrl => return true,
            F(4) if key.modifiers.is_empty() => {
                if self.appearance.toggle().is_err() {
                    self.notice = "外观已切换，但未能保存。请检查状态目录权限。".into();
                }
            }
            _ if self.permissions.is_some() => {
                if let Some(menu) = self.permissions {
                    self.permission_key(key, menu);
                }
            }
            _ if self.picker.is_some() => self.picker_key(key),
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
            Char('k') if ctrl => {
                self.picker = Some(Picker::new(&self.draft.value));
                self.page = None;
                self.board = false;
                self.history = None;
                self.offset = 0;
            }
            F(6) => self.show_permissions(),
            F(5) => {
                self.history = self
                    .view
                    .earlier_cursor(&self.view.events)
                    .map(str::to_owned);
                self.board = false;
                self.page = Some(if self.view.events.is_empty() {
                    "任务记录\n\n暂无记录".into()
                } else {
                    format!(
                        "任务记录 · 最近活动\n\n{}",
                        event_log(self.view.events.iter().rev())
                    )
                });
                self.offset = 0;
            }
            _ if self.page.is_some() && !matches!(key.code, F(1..=3)) => match key.code {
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
                self.history = None;
                self.board = true;
                self.page = Some(self.view.board_info());
                self.offset = 0;
            }
            F(3) => {
                self.history = None;
                self.board = false;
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
                self.history = None;
                self.board = false;
                self.page = Some(format!(
                    "快捷键\nCtrl+K 命令搜索   F2 团队   F3 记忆   F4 切换主题   F5 记录   F6 权限\nCtrl+J 换行   Ctrl+U 清空输入   Esc 返回\n\n{}",
                    self.view.help()
                ));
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
        if self.permissions.is_some()
            || self.view.pending.is_some()
            || self.view.account.welcome.is_some()
        {
            self.choice = None;
            return;
        }
        let plain = text.replace("\r\n", "\n").replace('\r', "\n");
        if let Some(picker) = &mut self.picker {
            picker.insert(&visible(&plain));
        } else {
            self.draft.insert(&visible(&plain));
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
