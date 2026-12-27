//! A shared, font-independent terminal cat. XTerm paints the same sprite
//! with pairs of colored half cells. Keep the software canvas idle at rest.
use crate::{
    Msg,
    design::{SELECT, Ui},
};
use iced::{Color, Point, Rectangle, Renderer, Size, Theme, color, mouse, widget::canvas};

pub fn companion<'a>(scale: u32) -> Ui<'a> {
    canvas(Cat).width(43 * scale).height(23 * scale).into()
}
struct Cat;
#[derive(Default)]
struct Sprite {
    cache: canvas::Cache,
    dark: std::cell::Cell<bool>,
}
impl canvas::Program<Msg> for Cat {
    type State = Sprite;
    fn draw(
        &self,
        state: &Sprite,
        renderer: &Renderer,
        theme: &Theme,
        bounds: Rectangle,
        _: mouse::Cursor,
    ) -> Vec<canvas::Geometry> {
        let dark = theme.extended_palette().is_dark;
        if state.dark.replace(dark) != dark {
            state.cache.clear();
        }
        vec![state.cache.draw(renderer, bounds.size(), |frame| {
            let px = (bounds.width / 43.).floor();
            frame.fill_rectangle(
                Point::new(7. * px, 21. * px),
                Size::new(25. * px, px * 1.5),
                SELECT.get(theme),
            );
            for (y, row) in include_str!("../../../assets/companion.txt")
                .lines()
                .enumerate()
            {
                for (x, id) in row.bytes().enumerate() {
                    let paint: Color = match id {
                        b'k' if dark => color!(0x429478),
                        b'k' => color!(0x16493e),
                        b's' => color!(0x42bd90),
                        b'm' => color!(0x75e2b7),
                        b'h' => color!(0xccfbe2),
                        b'o' => color!(0xffb657),
                        b'a' => color!(0x229273),
                        b'b' => color!(0x123932),
                        b'f' => color!(0xbefad5),
                        _ => continue,
                    };
                    frame.fill_rectangle(
                        Point::new(x as f32 * px, y as f32 * px),
                        Size::new(px, px),
                        paint,
                    );
                }
            }
        })]
    }
}
