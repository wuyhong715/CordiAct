# CordiAct

**CordiAct 是 [CordiHost](https://github.com/wuyhong715/CordiHost) 的官方配套编程 Agent，也能独立运行于 Linux。设计采用 Rust 底座和 TypeScript Agent。** 终端与独立图形工作台共用同一会话，任一端都能发起任务、审查变更和接管执行。

> 架构设计 0.2 · 2026-12-26。当前仓库包含设计与验收计划，尚无可运行版本或已发布的 SDK。原 Android 项目已迁至 [CordiPure](https://github.com/wuyhong715/CordiPure)。

## 社区能改变什么

举一个验收场景。贡献者用 TypeScript 写一套只读审查循环，配上自己的上下文筛选器，发布一个扩展包。用户在终端启用这套组合，工作台同步显示审查动作和问题列表。整个过程无需重编 Rust，也无需修改任一客户端。官方编程循环使用同一个插件接口。

| 层次 | 负责的决定 |
| --- | --- |
| **TypeScript Agent** | 怎样理解项目、组合提示词、规划、挑选模型与工具、处理结果、继续或结束。循环本身、技能、模型适配、工具行为和双端动作都可以由插件提供 |
| **Rust 底座** | 哪个会话有控制权、允许访问哪些资源、用户批准的具体内容、何时真正执行、怎样记录结果与恢复。提供凭据保管、受控模型请求、文件、进程、MCP 和存储服务 |
| **两个 Rust 客户端** | Ratatui 终端与 Iced 图形工作台分别呈现同一动作、差异、审批和回执。每个客户端都能独立启动。登录和批准控件由客户端绘制 |

首选 Node.js 26 LTS 子进程运行预构建的 ES 模块。CordiAct 计划随 Linux 发行包交付匹配的运行环境。社区作者可以用 npm 生态开发，用户不必自己准备 Rust 和 TypeScript 工具链。**启用可执行的第三方 TS 插件需要信任其代码和依赖。** 进程分离便于恢复故障，同一系统用户下的原生权限仍需单独评估。

编程体验参考 [Claude Code](https://code.claude.com/docs/en/how-claude-code-works)，插件组合借鉴 [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness/blob/841f76d3c51966375ebed9b25512ebce4ac02079/docs/architecture.zh.md)。CordiAct 自研编程循环，使用 [Sign in with ChatGPT](https://developers.openai.com/siwc/token-sharing-open-source) 直连符合条件的模型。独立 API Key 路线由用户选择。

## 设计文档

| 要做的决定 | 读这里 |
| --- | --- |
| 谁负责一次编程回合，中断后可以恢复什么 | [总体架构与执行模型](docs/architecture.md) |
| Rust 与 TypeScript 怎样通信，谁拥有最终状态 | [Agent 进程与底座协议](docs/agent-runtime.md) |
| 如何装配插件，替换整个编程循环 | [插件系统](docs/plugins.md) |
| 社区作者怎样用一个包扩展两个界面，如何测试和发布 | [TypeScript 插件作者指南与 SDK 设计](docs/plugin-sdk.md) |
| 两个界面怎样接管同一任务，谁可以批准操作 | [终端与图形工作台](docs/clients.md) |
| 如何登录、使用 ChatGPT 套餐、切换账号和退出 | [SiWC 与模型适配](docs/siwc.md) |
| 宿主已有能力、登录回调、来宾内安装和离线分发 | [与 CordiHost 并行开发的接口约定](docs/cordihost.md) |
| 为什么选择这套运行时、插件框架和前端 | [技术栈与取舍](docs/technology.md) |
| 怎样验收可替换性、资源占用与中断恢复 | [实施顺序与验收](docs/verification.md) |

首发目标为普通 Linux x86_64 和 CordiHost 的 Debian ARM64 来宾。Android 本机兼容终端使用 Bionic，需单独评估 Rust 与 JavaScript 运行环境。CordiHost 与 CordiAct 各自发版，用户可以卸下 Agent 或换用其他工具。

## 许可证

[Apache License 2.0](LICENSE)
