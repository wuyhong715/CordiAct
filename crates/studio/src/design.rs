//! A small palette and a single stroke vocabulary, independent of system
//! symbol fonts. Tiny-skia paints the same controls on the Debian X11 guest.
use canvas::{Geometry, LineCap, LineJoin, Path, Stroke};
use iced::{
    Alignment, Border, Color, Element, Font, Point, Rectangle, Renderer, Theme, color, font, mouse,
    widget::{self, button, canvas, container, row, text},
};

use crate::Msg;
pub type Ui<'a> = Element<'a, Msg>;
pub const NAV: Color = color!(0x162630);
pub const SELECT: Color = color!(0x2b444d);
pub const NAV_TEXT: Color = color!(0xd5e2e5);
pub const NAV_DIM: Color = color!(0x9bb0b7);
pub const BRAND: Color = color!(0x76e3c1);
pub const GREEN: Color = color!(0x096954);
pub const PALE: Color = color!(0xe4f4ec);
pub const PAPER: Color = color!(0xf7f9f9);
pub const INK: Color = color!(0x172a33);
pub const DIM: Color = color!(0x576b74);
pub const EDGE: Color = color!(0xdce4e6);
pub const RED: Color = color!(0xae3b35);
pub const AMBER: Color = color!(0x965519);
pub const WHITE: Color = Color::WHITE;
pub const BOLD: Font = Font {
    weight: font::Weight::Bold,
    ..Font::DEFAULT
};

pub fn surface(bg: Color, edge: Color, r: f32) -> container::Style {
    container::Style {
        background: Some(bg.into()),
        border: Border {
            color: edge,
            width: if edge == Color::TRANSPARENT { 0. } else { 1. },
            radius: r.into(),
        },
        ..Default::default()
    }
}
pub fn block(bg: Color) -> container::Style {
    surface(bg, Color::TRANSPARENT, 0.)
}
pub fn label<'a>(s: impl Into<String>, px: f32, fg: Color) -> widget::Text<'a> {
    text(s.into())
        .size(px)
        .color(fg)
        .wrapping(text::Wrapping::WordOrGlyph)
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
    Outline,
}
impl Tone {
    fn colors(self) -> (Color, Color, Color, Color) {
        let none = Color::TRANSPARENT;
        match self {
            Self::Primary => (GREEN, color!(0x04513e), WHITE, none),
            Self::Quiet => (none, color!(0xe8eeee), DIM, none),
            Self::Light => (WHITE, color!(0xf0f7f4), INK, EDGE),
            Self::Active => (PALE, color!(0xd4eee4), GREEN, none),
            Self::Nav => (none, SELECT, NAV_TEXT, none),
            Self::Selected => (SELECT, color!(0x34545e), WHITE, none),
            Self::Stop => (color!(0xffeeea), color!(0xfdded6), RED, none),
            Self::Outline => (none, SELECT, BRAND, color!(0x3d6b6c)),
        }
    }
}
pub fn style(tone: Tone) -> impl Fn(&Theme, button::Status) -> button::Style {
    move |_, state| {
        let (mut bg, hover, mut fg, edge) = tone.colors();
        match state {
            button::Status::Hovered | button::Status::Pressed => bg = hover,
            button::Status::Disabled => {
                fg = color!(0x76898c);
                bg = color!(0xe6ecec);
            }
            _ => {}
        }
        button::Style {
            background: Some(bg.into()),
            text_color: fg,
            border: surface(bg, edge, 8.).border,
            ..Default::default()
        }
    }
}
pub fn btn<'a>(s: impl Into<String>, tone: Tone, msg: Msg) -> widget::Button<'a, Msg> {
    button(text(s.into()).size(14))
        .padding([8, 13])
        .style(style(tone))
        .on_press(msg)
}
pub fn item<'a>(
    glyph: Glyph,
    s: impl Into<String>,
    tone: Tone,
    msg: Msg,
) -> widget::Button<'a, Msg> {
    let (_, _, fg, _) = tone.colors();
    button(
        row![icon(glyph, 17., fg), text(s.into()).size(14)]
            .align_y(Alignment::Center)
            .spacing(9),
    )
    .padding([9, 11])
    .style(style(tone))
    .on_press(msg)
}
#[derive(Clone, Copy, PartialEq)]
pub enum Glyph {
    Mark,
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
struct Drawing(Glyph, Color);
#[derive(Default)]
struct GeometryState {
    cache: canvas::Cache,
    key: std::cell::Cell<Option<(Glyph, Color)>>,
}
pub fn icon<'a>(glyph: Glyph, size: f32, fg: Color) -> Ui<'a> {
    canvas(Drawing(glyph, fg)).width(size).height(size).into()
}
impl canvas::Program<Msg> for Drawing {
    type State = GeometryState;
    fn draw(
        &self,
        state: &Self::State,
        renderer: &Renderer,
        _: &Theme,
        bounds: Rectangle,
        _: mouse::Cursor,
    ) -> Vec<Geometry> {
        let key = (self.0, self.1);
        if state.key.replace(Some(key)) != Some(key) {
            state.cache.clear();
        }
        vec![state.cache.draw(renderer, bounds.size(), |f| {
            f.scale(bounds.width / 24.);
            let p = Point::new;
            let stroke = Stroke::default()
                .with_width(1.75)
                .with_color(self.1)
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
                    f.fill(&Path::circle(p(19.6, 12.), 1.4), self.1);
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
                Stop => f.fill(
                    &chain(&[(5., 5.), (19., 5.), (19., 19.), (5., 19.)]),
                    self.1,
                ),
                Dot => f.fill(&Path::circle(p(12., 12.), 7.), self.1),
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
                    f.fill(&Path::circle(p(12., 17.5), 1.), self.1);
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
