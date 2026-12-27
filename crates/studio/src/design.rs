//! Dual palettes and vector icons for Iced's software renderer. Color is
//! resolved at draw time, so existing widgets survive theme changes.
use canvas::{Geometry, LineCap, LineJoin, Path, Stroke};
use iced::{
    Alignment, Border, Color, Element, Font, Point, Rectangle, Renderer, Theme, color, font, mouse,
    widget::{self, button, canvas, container, row, scrollable, text, text_input, tooltip},
};

use crate::Msg;
pub type Ui<'a> = Element<'a, Msg>;

#[derive(Clone, Copy)]
pub struct Paint(Color, Color);
impl Paint {
    pub fn get(self, theme: &Theme) -> Color {
        if theme.extended_palette().is_dark {
            self.1
        } else {
            self.0
        }
    }
}
pub const CLEAR: Paint = Paint(Color::TRANSPARENT, Color::TRANSPARENT);
pub const PAPER: Paint = Paint(color!(0xfdfdfb), color!(0x181b1c));
pub const PANEL: Paint = Paint(Color::WHITE, color!(0x242829));
pub const NAV: Paint = Paint(color!(0xf2f4f0), color!(0x111415));
pub const SELECT: Paint = Paint(color!(0xe5ebe5), color!(0x292f30));
pub const HOVER: Paint = Paint(color!(0xedf1ed), color!(0x313839));
pub const INK: Paint = Paint(color!(0x1c2b27), color!(0xf3f6f4));
pub const BODY: Paint = Paint(color!(0x35433f), color!(0xd9dfdc));
pub const DIM: Paint = Paint(color!(0x5f6c67), color!(0xa4b0ac));
pub const EDGE: Paint = Paint(color!(0xe1e6df), color!(0x333b3b));
pub const HAIRLINE: Paint = Paint(color!(0xcbd4cd), color!(0x485350));
pub const GREEN: Paint = Paint(color!(0x09684e), color!(0x7de0b7));
pub const PALE: Paint = Paint(color!(0xdff2e8), color!(0x203f36));
pub const PRIMARY: Paint = Paint(color!(0x0b7257), color!(0x80e3bf));
pub const ON_PRIMARY: Paint = Paint(Color::WHITE, color!(0x102d24));
pub const RED: Paint = Paint(color!(0xad3735), color!(0xff9b96));
pub const ROSE: Paint = Paint(color!(0xfcebe8), color!(0x482929));
pub const AMBER: Paint = Paint(color!(0x915113), color!(0xffc785));
pub const HONEY: Paint = Paint(color!(0xfff2dc), color!(0x44341f));
pub const BLUE: Paint = Paint(color!(0x365b98), color!(0x9abffb));
pub const SKY: Paint = Paint(color!(0xeaf1fd), color!(0x223449));
pub const SELECTION: Paint = Paint(color!(0xb6e5d1), color!(0x315f51));
// Both faces are distributed by Debian on CordiHost. Explicit selection keeps
// fallback bitmap fonts from taking over code on font-rich desktops.
pub const UI_FONT: Font = Font::with_name("WenQuanYi Micro Hei");
pub const MONO: Font = Font::with_name("DejaVu Sans Mono");
pub const BOLD: Font = Font {
    weight: font::Weight::Bold,
    ..Font::DEFAULT
};

pub fn outline(color: Color, radius: f32) -> Border {
    Border {
        color,
        width: if color == Color::TRANSPARENT { 0. } else { 1. },
        radius: radius.into(),
    }
}
pub fn surface(bg: Paint, edge: Paint, radius: f32) -> impl Fn(&Theme) -> container::Style {
    move |theme| container::Style {
        background: Some(bg.get(theme).into()),
        border: outline(edge.get(theme), radius),
        text_color: Some(INK.get(theme)),
        ..Default::default()
    }
}
pub fn block(bg: Paint) -> impl Fn(&Theme) -> container::Style {
    surface(bg, CLEAR, 0.)
}
pub fn label<'a>(s: impl Into<String>, px: f32, fg: Paint) -> widget::Text<'a> {
    text(s.into())
        .size(px)
        .style(move |t| text::Style {
            color: Some(fg.get(t)),
        })
        .wrapping(text::Wrapping::WordOrGlyph)
}
pub fn shortened(s: &str, count: usize) -> String {
    if s.chars().nth(count).is_none() {
        s.to_owned()
    } else {
        format!("{}…", s.chars().take(count).collect::<String>())
    }
}
pub fn code(s: impl Into<String>) -> widget::Text<'static> {
    label(s, 14., BODY).font(MONO).line_height(1.55)
}
pub fn rule() -> Ui<'static> {
    container(widget::space())
        .width(iced::Fill)
        .height(1)
        .style(block(EDGE))
        .into()
}
pub fn tag<'a>(s: impl Into<String>, fg: Paint, bg: Paint) -> Ui<'a> {
    container(label(s, 12., fg))
        .padding([4, 8])
        .style(surface(bg, CLEAR, 6.))
        .into()
}
pub fn input_style(t: &Theme, status: text_input::Status) -> text_input::Style {
    let edge = match status {
        text_input::Status::Focused { .. } => PRIMARY,
        _ => HAIRLINE,
    };
    text_input::Style {
        background: PANEL.get(t).into(),
        border: outline(edge.get(t), 9.),
        icon: DIM.get(t),
        value: INK.get(t),
        placeholder: DIM.get(t),
        selection: SELECTION.get(t),
    }
}
pub fn scroll_style(t: &Theme, status: scrollable::Status) -> scrollable::Style {
    let active = matches!(
        status,
        scrollable::Status::Hovered {
            is_vertical_scrollbar_hovered: true,
            ..
        } | scrollable::Status::Dragged { .. }
    );
    let mut style = scrollable::default(t, status);
    style.vertical_rail.background = None;
    style.vertical_rail.scroller.background = if active { DIM } else { HAIRLINE }.get(t).into();
    style.vertical_rail.scroller.border.radius = 8.into();
    style
}

#[derive(Clone, Copy)]
pub enum Tone {
    Primary,
    Quiet,
    Light,
    Active,
    Nav,
    Selected,
    Stop,
    Flat,
}
impl Tone {
    pub fn fg(self) -> Paint {
        match self {
            Self::Primary => ON_PRIMARY,
            Self::Quiet => DIM,
            Self::Light | Self::Flat => INK,
            Self::Active | Self::Selected => GREEN,
            Self::Nav => BODY,
            Self::Stop => RED,
        }
    }
    fn colors(self) -> (Paint, Paint, Paint) {
        match self {
            Self::Primary => (PRIMARY, Paint(color!(0x085a44), color!(0xa2edd0)), CLEAR),
            Self::Quiet | Self::Flat => (CLEAR, HOVER, CLEAR),
            Self::Light => (PANEL, HOVER, EDGE),
            Self::Active => (PALE, Paint(color!(0xcde9dc), color!(0x2a5045)), CLEAR),
            Self::Nav => (CLEAR, SELECT, CLEAR),
            Self::Selected => (Paint(color!(0xd8ebe1), color!(0x213f35)), PALE, CLEAR),
            Self::Stop => (ROSE, Paint(color!(0xfadbd6), color!(0x5c3333)), CLEAR),
        }
    }
}
pub fn style(tone: Tone) -> impl Fn(&Theme, button::Status) -> button::Style {
    move |theme, state| {
        let (base, hover, edge) = tone.colors();
        let (bg, fg) = match state {
            button::Status::Hovered => (hover, tone.fg()),
            button::Status::Pressed => (hover, tone.fg()),
            button::Status::Disabled => (SELECT, DIM),
            _ => (base, tone.fg()),
        };
        let edge = if matches!(state, button::Status::Pressed) {
            fg.get(theme).scale_alpha(0.4)
        } else {
            edge.get(theme)
        };
        button::Style {
            background: Some(bg.get(theme).into()),
            text_color: fg.get(theme),
            border: outline(edge, 8.),
            ..Default::default()
        }
    }
}
pub fn btn<'a>(s: impl Into<String>, tone: Tone, msg: Msg) -> widget::Button<'a, Msg> {
    button(text(s.into()).size(14))
        .padding([8, 12])
        .style(style(tone))
        .on_press(msg)
}
pub fn item<'a>(
    glyph: Glyph,
    s: impl Into<String>,
    tone: Tone,
    msg: Msg,
) -> widget::Button<'a, Msg> {
    button(
        row![icon(glyph, 17., tone.fg()), text(s.into()).size(14)]
            .align_y(Alignment::Center)
            .spacing(8),
    )
    .padding([8, 11])
    .style(style(tone))
    .on_press(msg)
}
pub fn hint<'a>(content: impl Into<Ui<'a>>, tip: impl Into<String>) -> Ui<'a> {
    tooltip(content, label(tip, 12., PAPER), tooltip::Position::Bottom)
        .padding(7)
        .gap(6)
        .snap_within_viewport(true)
        .delay(std::time::Duration::from_millis(480))
        .style(surface(INK, CLEAR, 6.))
        .into()
}
pub fn tool<'a>(g: Glyph, tip: impl Into<String>, m: Msg) -> Ui<'a> {
    hint(
        button(icon(g, 18., BODY))
            .padding(8)
            .style(style(Tone::Quiet))
            .on_press(m),
        tip,
    )
}
#[derive(Clone, Copy, PartialEq)]
pub enum Glyph {
    Mark,
    Sun,
    Moon,
    Panel,
    Down,
    Pencil,
    Copy,
    Branch,
    Model,
    Shield,
    Run,
    Pin,
    Settings,
    Slash,
    UpRight,
    Minus,
    Plus,
    Folder,
    Chat,
    Files,
    Search,
    Box,
    Account,
    Tools,
    Clock,
    Team,
    Memory,
    Arrow,
    Send,
    Menu,
    Check,
    Stop,
    Dot,
    Chevron,
    Close,
    Help,
    Terminal,
}
struct Drawing(Glyph, Paint);
#[derive(Default)]
struct GeometryState {
    cache: canvas::Cache,
    key: std::cell::Cell<Option<(Glyph, Color)>>,
}
pub fn icon<'a>(glyph: Glyph, size: f32, fg: Paint) -> Ui<'a> {
    canvas(Drawing(glyph, fg)).width(size).height(size).into()
}
impl canvas::Program<Msg> for Drawing {
    type State = GeometryState;
    fn draw(
        &self,
        state: &Self::State,
        renderer: &Renderer,
        theme: &Theme,
        bounds: Rectangle,
        _: mouse::Cursor,
    ) -> Vec<Geometry> {
        let fg = self.1.get(theme);
        let key = (self.0, fg);
        if state.key.replace(Some(key)) != Some(key) {
            state.cache.clear();
        }
        vec![state.cache.draw(renderer, bounds.size(), |f| {
            f.scale(bounds.width / 24.);
            let p = Point::new;
            let stroke = Stroke::default()
                .with_width(1.75)
                .with_color(fg)
                .with_line_cap(LineCap::Round)
                .with_line_join(LineJoin::Round);
            let chain = |pts: &[(f32, f32)]| {
                Path::new(|b| {
                    b.move_to(p(pts[0].0, pts[0].1));
                    for &(x, y) in &pts[1..] {
                        b.line_to(p(x, y));
                    }
                })
            };
            let mut line = |pts: &[(f32, f32)]| f.stroke(&chain(pts), stroke);
            use Glyph::*;
            match self.0 {
                Sun => {
                    for i in 0..8 {
                        let angle = i as f32 * std::f32::consts::FRAC_PI_4;
                        let (y, x) = angle.sin_cos();
                        line(&[
                            (12. + x * 7.6, 12. + y * 7.6),
                            (12. + x * 10., 12. + y * 10.),
                        ]);
                    }
                    f.stroke(&Path::circle(p(12., 12.), 4.5), stroke);
                }
                Moon => f.stroke(
                    &Path::new(|b| {
                        b.move_to(p(20.8, 14.3));
                        b.bezier_curve_to(p(15., 17.), p(7., 11.), p(10., 3.));
                        b.bezier_curve_to(p(-3., 6.), p(6., 26.), p(17., 19.5));
                        b.quadratic_curve_to(p(20., 17.8), p(20.8, 14.3));
                    }),
                    stroke,
                ),
                Panel => {
                    line(&[(3., 4.), (21., 4.), (21., 20.), (3., 20.), (3., 4.)]);
                    line(&[(9., 4.), (9., 20.)]);
                }
                Down => line(&[(6., 9.), (12., 15.), (18., 9.)]),
                Pencil => {
                    line(&[(20., 13.), (20., 20.), (4., 20.), (4., 4.), (11., 4.)]);
                    line(&[
                        (9., 15.),
                        (10., 11.),
                        (18., 3.),
                        (21., 6.),
                        (13., 14.),
                        (9., 15.),
                    ]);
                }
                Copy => {
                    line(&[(8., 8.), (20., 8.), (20., 21.), (8., 21.), (8., 8.)]);
                    line(&[(4., 16.), (4., 3.), (15., 3.)]);
                }
                Branch => {
                    line(&[(6., 8.), (6., 16.)]);
                    line(&[(6., 15.), (10., 12.), (15., 12.), (18., 9.), (18., 8.)]);
                    for (x, y) in [(6., 5.), (18., 5.), (6., 19.)] {
                        f.stroke(&Path::circle(p(x, y), 2.6), stroke);
                    }
                }
                Model => {
                    line(&[(5., 5.), (19., 5.), (19., 19.), (5., 19.), (5., 5.)]);
                    line(&[(9., 9.), (15., 9.), (15., 15.), (9., 15.), (9., 9.)]);
                    for i in [9., 15.] {
                        line(&[(i, 2.), (i, 5.)]);
                        line(&[(i, 19.), (i, 22.)]);
                        line(&[(2., i), (5., i)]);
                        line(&[(19., i), (22., i)]);
                    }
                }
                Shield => {
                    line(&[
                        (12., 2.),
                        (20., 5.),
                        (20., 13.),
                        (17., 18.),
                        (12., 22.),
                        (7., 18.),
                        (4., 13.),
                        (4., 5.),
                        (12., 2.),
                    ]);
                    line(&[(8.5, 11.), (11., 14.), (15.5, 9.)]);
                }
                Run => line(&[(6., 3.5), (20., 12.), (6., 20.5), (6., 3.5)]),
                Pin => {
                    line(&[(3., 21.), (9., 15.)]);
                    line(&[
                        (4., 10.),
                        (10., 9.),
                        (15., 4.),
                        (15., 2.),
                        (22., 9.),
                        (20., 9.),
                        (15., 14.),
                        (14., 20.),
                        (4., 10.),
                    ]);
                }
                Settings => {
                    for (y, c) in [(6., 9.), (12., 16.), (18., 10.)] {
                        line(&[(3., y), (c - 2., y)]);
                        line(&[(c + 2., y), (21., y)]);
                    }
                    for (y, c) in [(6., 9.), (12., 16.), (18., 10.)] {
                        f.stroke(&Path::circle(p(c, y), 2.), stroke);
                    }
                }
                Slash => {
                    line(&[(15., 6.), (9., 18.)]);
                    f.stroke(&Path::circle(p(12., 12.), 9.5), stroke);
                }
                UpRight => {
                    line(&[(5., 19.), (18., 6.)]);
                    line(&[(7., 6.), (18., 6.), (18., 17.)]);
                }
                Minus => line(&[(5., 12.), (19., 12.)]),
                Mark => {
                    f.stroke(
                        &chain(&[
                            (19., 6.8),
                            (12., 2.9),
                            (4., 7.4),
                            (4., 16.6),
                            (12., 21.1),
                            (19., 17.2),
                        ]),
                        stroke.with_width(3.1),
                    );
                    f.stroke(
                        &chain(&[(11.2, 8.8), (14.6, 12.), (11.2, 15.2)]),
                        stroke.with_width(2.5),
                    );
                    f.fill(&Path::circle(p(19.6, 12.), 1.4), fg);
                }
                Plus => {
                    line(&[(12., 4.), (12., 20.)]);
                    line(&[(4., 12.), (20., 12.)]);
                }
                Folder => line(&[
                    (2.5, 19.),
                    (2.5, 5.),
                    (9., 5.),
                    (11., 7.5),
                    (21.5, 7.5),
                    (21.5, 19.),
                    (2.5, 19.),
                ]),
                Chat => {
                    line(&[
                        (4., 4.),
                        (20., 4.),
                        (20., 17.),
                        (10., 17.),
                        (4., 21.),
                        (4., 4.),
                    ]);
                    line(&[(8., 9.), (16., 9.)]);
                    line(&[(8., 12.5), (13., 12.5)]);
                }
                Files => {
                    line(&[
                        (5., 2.5),
                        (14., 2.5),
                        (19., 7.5),
                        (19., 21.5),
                        (5., 21.5),
                        (5., 2.5),
                    ]);
                    line(&[(14., 3.), (14., 8.), (19., 8.)]);
                    line(&[(9., 12.), (15., 12.)]);
                    line(&[(9., 16.), (13., 16.)]);
                }
                Search => {
                    line(&[(15., 15.), (21., 21.)]);
                    f.stroke(&Path::circle(p(10., 10.), 6.5), stroke);
                }
                Box => {
                    line(&[
                        (12., 2.),
                        (21., 7.),
                        (21., 17.),
                        (12., 22.),
                        (3., 17.),
                        (3., 7.),
                        (12., 2.),
                    ]);
                    line(&[(3., 7.), (12., 12.), (21., 7.)]);
                    line(&[(12., 12.), (12., 22.)]);
                    line(&[(7.5, 4.5), (16.5, 9.5)]);
                }
                Account => {
                    line(&[
                        (4., 21.),
                        (4., 19.),
                        (6., 16.),
                        (9., 15.),
                        (15., 15.),
                        (18., 16.),
                        (20., 19.),
                        (20., 21.),
                    ]);
                    f.stroke(&Path::circle(p(12., 7.5), 4.25), stroke);
                }
                Tools => {
                    for &(x, y) in &[(3., 3.), (14., 3.), (3., 14.), (14., 14.)] {
                        line(&[(x, y), (x + 7., y), (x + 7., y + 7.), (x, y + 7.), (x, y)]);
                    }
                }
                Team => {
                    line(&[
                        (2., 20.),
                        (2., 17.),
                        (5., 14.),
                        (12., 14.),
                        (15., 17.),
                        (15., 20.),
                    ]);
                    line(&[(16., 14.), (19., 14.), (22., 17.), (22., 20.)]);
                    f.stroke(&Path::circle(p(8.5, 7.), 3.9), stroke);
                    f.stroke(&Path::circle(p(17.5, 8.), 2.7), stroke);
                }
                Memory => {
                    line(&[
                        (5., 21.),
                        (5., 4.),
                        (6., 3.),
                        (18., 3.),
                        (19., 4.),
                        (19., 21.),
                        (12., 16.5),
                        (5., 21.),
                    ]);
                    line(&[(9., 8.), (15., 8.)]);
                    line(&[(9., 11.), (13., 11.)]);
                }
                Clock => {
                    line(&[(12., 6.), (12., 12.), (16., 14.)]);
                    f.stroke(&Path::circle(p(12., 12.), 9.), stroke);
                }
                Arrow => {
                    line(&[(4., 12.), (20., 12.)]);
                    line(&[(14., 6.), (20., 12.), (14., 18.)]);
                }
                Send => {
                    line(&[(12., 20.), (12., 4.)]);
                    line(&[(5., 11.), (12., 4.), (19., 11.)]);
                }
                Menu => {
                    for y in [5., 12., 19.] {
                        line(&[(3., y), (21., y)]);
                    }
                }
                Check => line(&[(4., 12.), (10., 18.), (20., 6.)]),
                Stop => f.fill(&chain(&[(5., 5.), (19., 5.), (19., 19.), (5., 19.)]), fg),
                Dot => f.fill(&Path::circle(p(12., 12.), 7.), fg),
                Chevron => line(&[(9., 5.), (16., 12.), (9., 19.)]),
                Close => {
                    line(&[(5., 5.), (19., 19.)]);
                    line(&[(5., 19.), (19., 5.)]);
                }
                Help => {
                    line(&[
                        (9., 8.),
                        (10., 6.5),
                        (14., 6.5),
                        (15.5, 8.),
                        (15.5, 10.),
                        (12., 13.),
                        (12., 14.),
                    ]);
                    f.fill(&Path::circle(p(12., 17.5), 1.), fg);
                    f.stroke(&Path::circle(p(12., 12.), 9.5), stroke);
                }
                Terminal => {
                    line(&[(4., 6.), (10., 12.), (4., 18.)]);
                    line(&[(12., 18.), (20., 18.)]);
                }
            }
        })]
    }
}
