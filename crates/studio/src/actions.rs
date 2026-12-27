//! Search the live action catalog. Choosing an action only edits the draft.
use crate::{Msg, Studio, design::*};
use cordiact_protocol::{Action, match_actions};
use iced::{
    Alignment::Center,
    Fill,
    widget::{button, column, container, row, scrollable, text_input},
};

pub const ROW_HEIGHT: f32 = 62.;

impl Studio {
    pub fn matches(&self) -> Vec<&Action> {
        match_actions(&self.data.catalog.actions, &self.query)
    }

    pub fn actions(&self) -> Ui<'static> {
        let results = self.matches();
        let mut search = text_input("按名称、命令或说明搜索", &self.query)
            .id("query")
            .on_input(Msg::Query)
            .padding([11, 14])
            .size(15)
            .style(input_style);
        let mut body = column![].width(Fill);
        if let Some(current) = results.get(self.selected) {
            search = search.on_submit(Msg::Pick(current.id.clone()));
        }
        for (index, action) in results.iter().enumerate() {
            let active = index == self.selected;
            let tone = if active { Tone::Active } else { Tone::Flat };
            let left = column![
                label(shortened(&action.title, 22), 15., tone.fg()),
                label(
                    shortened(
                        &action.description,
                        if self.content_width() < 650. { 20 } else { 33 }
                    ),
                    13.,
                    DIM
                )
            ]
            .spacing(4)
            .width(Fill);
            let entry = row![
                left,
                label(format!("/{}", shortened(&action.id, 18)), 13., GREEN).font(MONO),
                icon(
                    if active { Glyph::Arrow } else { Glyph::Chevron },
                    16.,
                    tone.fg()
                )
            ]
            .align_y(Center)
            .spacing(10);
            body = body.push(hint(
                button(entry)
                    .width(Fill)
                    .height(ROW_HEIGHT)
                    .padding([9, 13])
                    .style(style(tone))
                    .on_press(Msg::Pick(action.id.clone())),
                format!("/{}   {}", action.id, action.description),
            ));
        }
        if results.is_empty() {
            body = body.push(
                container(label(
                    "没有匹配的命令，试试搜索「文件」或「项目」。",
                    15.,
                    DIM,
                ))
                .padding([28, 10]),
            );
        }
        column![
            search,
            row![
                label(format!("{} 个动作", results.len()), 13., DIM).width(Fill),
                label("上下键选择     Enter 填入     Esc 返回", 13., DIM)
            ]
            .align_y(Center),
            scrollable(
                container(body)
                    .width(Fill)
                    .padding(iced::Padding::ZERO.right(10))
            )
            .style(scroll_style)
            .id("commands")
            .height(Fill),
        ]
        .spacing(13)
        .width(Fill)
        .height(Fill)
        .into()
    }
}
