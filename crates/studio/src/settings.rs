//! Local account, plugin and help panes. Explicit trust and login commands
//! follow the same input path as commands typed at the prompt.
use super::{Msg, Pane, Studio, design::*};
use cordiact_protocol::Provider;
use iced::{
    Alignment::Center,
    Fill,
    widget::{Column, column, container, row, space},
};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PluginTab {
    Extensions,
    Builtins,
    Servers,
}

fn field(name: &str, value: impl Into<String>) -> Ui<'static> {
    row![
        label(name, 14., DIM).width(74),
        label(value, 14., BODY).line_height(1.5).width(Fill)
    ]
    .spacing(10)
    .align_y(Center)
    .into()
}
fn warning(s: &str) -> Ui<'static> {
    let detail = row![
        icon(Glyph::Shield, 18., AMBER),
        label(s, 14., AMBER).line_height(1.5).width(Fill)
    ]
    .spacing(9)
    .align_y(Center);
    container(detail)
        .padding([10, 13])
        .width(Fill)
        .style(surface(HONEY, CLEAR, 10.))
        .into()
}
impl Studio {
    pub fn plugin_panel(&self) -> Ui<'static> {
        let v = &self.data;
        let choice = |name: &str, n: usize, tab: PluginTab| {
            btn(
                format!("{name}  {n}"),
                if self.plugin_tab == tab {
                    Tone::Active
                } else {
                    Tone::Quiet
                },
                Msg::PluginTab(tab),
            )
        };
        let header = row![
            choice("社区插件", v.installed.len(), PluginTab::Extensions),
            choice("发行插件", v.builtins.len(), PluginTab::Builtins),
            choice("MCP 服务", v.mcp.len(), PluginTab::Servers)
        ]
        .spacing(5)
        .align_y(Center);
        let mut body = column![header, rule()].width(Fill).spacing(15);
        match self.plugin_tab {
            PluginTab::Extensions => {
                let composition = row![
                    label("当前组合", 17., INK).width(Fill),
                    btn("恢复默认组合", Tone::Quiet, Msg::Manage("/disable".into())),
                    btn("重新加载", Tone::Light, Msg::Manage("/reload".into())),
                    item(
                        Glyph::Plus,
                        "导入插件",
                        Tone::Primary,
                        Msg::Fill("/install ".into())
                    )
                ]
                .spacing(7)
                .align_y(Center);
                body = body
                    .push(composition)
                    .push(label(v.catalog.plugins.join("  ·  "), 14., BODY).line_height(1.65))
                    .push(warning(
                        "插件及依赖可执行本机代码，也能接触对话数据。启用前请核对来源和权限。",
                    ));
                if v.installed.is_empty() {
                    body = body.push(
                        label(
                            "还没安装社区插件。通过「导入插件」填入本地 .tgz 包的路径。",
                            14.,
                            DIM,
                        )
                        .line_height(1.6),
                    );
                }
                for p in &v.installed {
                    let enabled = v.settings.composition.extensions.contains(&p.key());
                    let action = if enabled {
                        btn(
                            "停用",
                            Tone::Stop,
                            Msg::Manage(format!("/disable {}", p.id)),
                        )
                    } else {
                        btn(
                            "核对并启用",
                            Tone::Active,
                            Msg::Fill(format!("/enable --trust {}", p.key())),
                        )
                    };
                    body = body
                        .push(rule())
                        .push(
                            row![
                                icon(Glyph::Box, 20., GREEN),
                                label(&p.name, 16., INK).width(Fill),
                                if enabled {
                                    tag("已启用", GREEN, PALE)
                                } else {
                                    tag("未启用", DIM, NAV)
                                },
                                action
                            ]
                            .spacing(10)
                            .align_y(Center),
                        )
                        .push(field("标识", p.key()))
                        .push(field("来源", &p.origin))
                        .push(field("权限", p.capabilities.join("  ·  ")))
                        .push(
                            row![
                                label("SHA-256", 14., DIM).width(74),
                                code(&p.digest).width(Fill)
                            ]
                            .spacing(10),
                        );
                }
            }
            PluginTab::Builtins => {
                body = body.push(label(
                    "停用发行插件后，依赖它的功能也可能暂时不可用。",
                    14.,
                    DIM,
                ));
                for plugin in &v.builtins {
                    let disabled = v.settings.composition.disabled.contains(plugin);
                    let (state, tone, command) = if disabled {
                        ("启用", Tone::Active, "enable")
                    } else {
                        ("停用", Tone::Light, "disable")
                    };
                    let (detail, color) = if disabled {
                        ("已停用", DIM)
                    } else if v.catalog.plugins.contains(plugin) {
                        ("已加载", GREEN)
                    } else {
                        ("已替代或缺少依赖", AMBER)
                    };
                    body = body.push(
                        row![
                            icon(Glyph::Dot, 11., color),
                            code(plugin).width(Fill),
                            label(detail, 13., color),
                            btn(
                                state,
                                tone,
                                Msg::Manage(format!("/{command} builtin:{plugin}"))
                            )
                        ]
                        .spacing(12)
                        .align_y(Center),
                    );
                }
            }
            PluginTab::Servers => {
                let mut actions = row![
                    item(
                        Glyph::Terminal,
                        "连接 CordiHost",
                        Tone::Primary,
                        Msg::Fill("/cordihost --trust".into())
                    ),
                    btn("指定程序", Tone::Light, Msg::Fill("/mcp --trust ".into()))
                ]
                .spacing(8);
                if !v.mcp.is_empty() {
                    actions =
                        actions.push(btn("关闭服务", Tone::Stop, Msg::Manage("/mcp-stop".into())));
                }
                body=body.push(label("本地 MCP 服务",17.,INK))
                    .push(warning("启动的外部程序会获得当前 Linux 用户的权限。"))
                    .push(label(if v.mcp.is_empty(){"尚未连接".into()}else{v.mcp.join("\n")},15.,BODY))
                    .push(actions)
                    .push(label("在 CordiHost 的 Debian 来宾中启用后，用 /phone 查看工具。手机授权由宿主的「Agent 与目录」管理。",14.,DIM).line_height(1.6));
            }
        }
        body.into()
    }

    pub fn account_panel(&self) -> Ui<'static> {
        let v = &self.data;
        let account = &v.account;
        let offline = v.settings.provider == Provider::Offline;
        let mut source = row![
            icon(Glyph::Model, 22., GREEN),
            column![
                label("当前模型与费用来源", 13., DIM),
                label(v.billing(), 16., INK).line_height(1.5)
            ]
            .spacing(4)
            .width(Fill)
        ]
        .spacing(12)
        .align_y(Center);
        if !offline {
            source = source.push(btn(
                "切换到离线",
                Tone::Light,
                Msg::Send("/model offline".into()),
            ));
        }
        let mut body = column![
            container(source)
                .width(Fill)
                .padding(15)
                .style(surface(NAV, CLEAR, 12.)),
            row![
                label("ChatGPT", 18., INK).font(BOLD),
                space::horizontal(),
                if account.signed_in {
                    tag("已登录", GREEN, PALE)
                } else {
                    tag("未登录", DIM, NAV)
                }
            ]
            .align_y(Center),
            label("选择 ChatGPT 模型会使用已授权账号的套餐与额度。", 14., BODY),
            label(account.storage(), 13., DIM).line_height(1.5)
        ]
        .width(Fill)
        .spacing(14);
        if !account.status.is_empty() {
            body = body.push(label(&account.status, 14., GREEN));
        }
        let mut actions = row![
            item(
                Glyph::Account,
                "Continue with ChatGPT",
                Tone::Primary,
                Msg::Send("/login".into())
            ),
            btn("管理用量", Tone::Light, Msg::Usage)
        ]
        .spacing(8);
        if account.login_pending {
            actions = actions.push(btn(
                "取消登录",
                Tone::Quiet,
                Msg::Send("/login-cancel".into()),
            ));
        }
        body = body.push(actions);
        if self.link.login_link().is_some() {
            body = body.push(btn(
                "查看本次授权链接",
                Tone::Active,
                Msg::Pane(Pane::Login),
            ));
        }
        for (index, profile) in account.profiles.iter().enumerate() {
            let title = if account.signed_in && *profile == account.name {
                format!("{profile}   ·   当前账号")
            } else {
                profile.clone()
            };
            body = body.push(
                row![
                    label(title, 14., INK).width(Fill),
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
            let selected = v.settings.provider == Provider::Chatgpt && v.settings.model == m.slug;
            body = body.push(
                row![
                    column![label(&m.name, 15., INK), code(&m.slug)]
                        .spacing(3)
                        .width(Fill),
                    btn(
                        if selected { "当前使用" } else { "选择" },
                        if selected { Tone::Active } else { Tone::Light },
                        Msg::Send(format!("/model chatgpt {}", m.slug))
                    )
                ]
                .align_y(Center)
                .spacing(10),
            );
        }
        body.push(rule())
            .push(
                row![
                    label("独立 API", 17., INK).width(Fill),
                    btn(
                        "指定 API 模型",
                        Tone::Light,
                        Msg::Fill("/model api ".into())
                    )
                ]
                .align_y(Center),
            )
            .push(code(&v.endpoint))
            .push(
                label(
                    "任务与所需项目上下文会发送到上述地址，费用由对应服务商收取。",
                    14.,
                    DIM,
                )
                .line_height(1.6),
            )
            .into()
    }

    pub fn help_panel(&self) -> Ui<'static> {
        let mut shortcuts = Column::new().spacing(11);
        for (first, key, second, other) in [
            ("查找命令", "Ctrl+K", "显示或隐藏侧栏", "Ctrl+B"),
            ("团队协作", "F2", "项目记忆", "F3"),
            ("切换主题", "F4", "任务记录", "F5"),
            ("打开帮助", "F1", "返回对话", "Esc"),
            ("发送任务", "Enter", "输入框换行", "Shift+Enter"),
        ] {
            let entry = |title: &str, key: &str| {
                row![label(title, 14., BODY).width(Fill), tag(key, INK, PANEL)]
                    .align_y(Center)
                    .width(Fill)
            };
            shortcuts = shortcuts.push(row![entry(first, key), entry(second, other)].spacing(36));
        }
        column![
            container(shortcuts)
                .padding(16)
                .style(surface(NAV, CLEAR, 12.))
                .width(Fill),
            row![
                label("常用命令", 17., INK).width(Fill),
                item(
                    Glyph::Search,
                    "查找命令",
                    Tone::Light,
                    Msg::Pane(Pane::Actions)
                )
            ]
            .align_y(Center),
            label(self.data.help(), 14., BODY)
                .line_height(1.8)
                .width(Fill),
            rule(),
            label("插件与权限", 17., INK),
            label(self.data.plugins(), 14., BODY).line_height(1.8)
        ]
        .spacing(13)
        .width(Fill)
        .into()
    }
}
