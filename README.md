# CordiAct

**CordiAct 是 [CordiHost](https://github.com/wuyhong715/CordiHost) 的官方配套编程 Agent**，采用 Rust 开发，也面向独立 Linux 环境。终端和图形工作台都是正式入口。两端共用同一次任务、同一份差异和同一套审批。

> 2026-12-26 · 架构设计稿。当前仓库只包含设计决策与验收计划，尚无可运行版本。原 Android 项目已迁至 [CordiPure](https://github.com/wuyhong715/CordiPure)。

## 第一条完整使用路径

用户在终端提出「修复这个解析器对空行的处理，补上回归测试」。Agent 读取项目说明，定位代码与测试，先给出计划。用户打开图形工作台接管同一会话，审阅两处修改并批准。Agent 再单独申请运行测试。回到终端后，用户能看到实际写入的文件、测试退出码，以及还有哪些结果需要核对。

这条路径决定了四件事。

| 决策 | 对使用者的影响 |
| --- | --- |
| 自研编程循环 | 参考 [Claude Code 的工作方式](https://code.claude.com/docs/en/how-claude-code-works)，由 CordiAct 自己管理上下文、工具选择、执行与验证。使用者无需安装其他 Agent。 |
| 一切皆插件 | 借鉴 [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness/blob/841f76d3c51966375ebed9b25512ebce4ac02079/docs/architecture.zh.md) 的服务注入、类型化事件和可撤销注册。循环、模型、凭据、存储、工具、策略和界面都由插件提供。 |
| 两个平等的客户端 | Ratatui 终端与 Iced 图形工作台可以各自启动，也可同时连接同一个本地运行时。接管时旧端尚未使用的审批失效。 |
| 官方 SiWC 直连 | 通过 [Sign in with ChatGPT](https://developers.openai.com/siwc/token-sharing-open-source) 为符合条件并单独授权的用户调用 Responses API。也设计了独立的 API Key 路线，费用来源由用户选择。 |

## 设计文档

| 要做的决定 | 读这里 |
| --- | --- |
| 两个界面怎样共享同一次执行，中断后能恢复什么 | [总体架构与执行模型](docs/architecture.md) |
| 如何替换默认 Agent 循环，第三方怎样扩展两端 | [插件系统](docs/plugins.md) |
| 哪些能力必须在两个入口同时可用，谁可以批准操作 | [终端与图形工作台](docs/clients.md) |
| 如何登录、使用 ChatGPT 套餐、切换账号和退出 | [SiWC 与模型适配](docs/siwc.md) |
| 宿主现有能力、登录回调和独立交付边界 | [与 CordiHost 并行开发的接口约定](docs/cordihost.md) |
| 选择哪些 Rust 库，为什么，什么情况下改选 | [技术栈与取舍](docs/technology.md) |
| 哪些结果才足以发布，哪些风险需要先验证 | [实施顺序与验收](docs/verification.md) |

首版同时面向普通 Linux x86_64 和 CordiHost 的 Debian ARM64 来宾。Android 本机兼容终端使用 Bionic，需独立构建与验收。CordiHost 继续负责运行环境，用户可以单独升级、卸载或换用其他 Agent。

## 许可证

[Apache License 2.0](LICENSE)
