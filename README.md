# CordiAct

**CordiAct 是为 [CordiHost](https://github.com/wuyhong715/CordiHost) 设计的开源 Rust 编程 Agent，也面向独立 Linux 环境。** 终端和图形工作台都是正式入口。两端共用同一次任务、同一份差异和同一套审批。

> 2026-12-26 · 架构设计稿。当前仓库只包含设计决策与验收计划，尚无可运行版本。原 Android 项目已迁至 [CordiPure](https://github.com/wuyhong715/CordiPure)。

## 第一条完整使用路径

用户在终端提出「修复这个解析器对空行的处理，补上回归测试」。Agent 读取项目说明，定位代码与测试，先给出计划。用户打开图形工作台接管同一会话，审阅两处修改并批准。Agent 再单独申请运行测试。回到终端后，用户能看到实际写入的文件、测试退出码，以及还有哪些结果需要核对。

这条路径决定了四件事。

| 决策 | 对使用者的影响 |
| --- | --- |
| 自研编程循环 | 参考 [Claude Code 的工作方式](https://code.claude.com/docs/en/how-claude-code-works)，由 CordiAct 自己管理上下文、工具选择、执行与验证。使用者无需安装其他 Agent。 |
| 一切皆插件 | 借鉴 [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness/blob/841f76d3c51966375ebed9b25512ebce4ac02079/docs/architecture.zh.md) 的服务注入、类型化事件和可撤销注册。循环、模型、凭据、存储、工具、策略和界面都由插件提供。 |
| 两个平等的客户端 | Ratatui 终端与 Iced 图形工作台可以各自启动，也可同时连接同一个本地运行时。接管时旧的审批自动失效。 |
| 官方 SiWC 直连 | 通过 [Sign in with ChatGPT](https://developers.openai.com/siwc/token-sharing-open-source) 为符合条件并单独授权的用户调用 Responses API。也设计了独立的 API Key 路线，费用来源由用户选择。 |

## 许可证

[Apache License 2.0](LICENSE)
