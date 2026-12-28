# ADR-002 Rust 安全内核与可替换 TypeScript seams

状态为已接受。日期为 2026-12-28。

## 背景

DeepSeek Harness 将模型适配器、工具目录、会话投影、Agent loop、审批策略和 UI 扩展视为可替换能力。CordiAct 需要吸收这一插件化方式，同时保证 Codex 的安全边界、沙盒、凭据和存储不会被第三方代码替换。

## 决策

Rust 系统底座固定以下边界。

- 进程、PTY、超时、输出上限和取消
- 沙盒、执行策略、路径归一化、网络策略和补丁应用
- 凭据、Responses 传输、SSE、WebSocket 和 MCP 低层传输
- 配置原子写入、文件身份、跨进程锁、SQLite 和 WAL
- 文件、图片、音频读取以及脱敏

TypeScript 通过 `RuntimeComposition` 提供可替换 seams。默认实现保持 Codex 行为，profile 可以按能力声明替换以下服务。

| seam | 责任 | 允许的替换范围 |
| --- | --- | --- |
| `ctx.llm` | 模型目录、采样参数和流 | 请求适配和模型目录，不能读取凭据 |
| `ctx.sessions` | thread、turn、item 和日志投影 | 存储投影和恢复策略，不能绕过 Rust writer lock |
| `ctx.systemPrompt` | 基础、项目和功能提示词 | 增加受声明的片段，默认片段不可静默删除 |
| `ctx.tools` | 工具声明、路由和回执 | 注册工具和排序策略，副作用必须走 Rust |
| `ctx.agents` | 子代理、团队和任务队列 | 角色和队列策略，不能伪造线程事件 |
| `ctx.agentLoop` | 采样、重试、中断和工具编排 | 回合循环实现，审批和沙盒仍由内核约束 |
| `ctx.approvals` | 人工审批和自动审核 | 审核策略和 UI 投影，不能直接发放权限 |
| `ctx.ui` | 终端和 Web 投影 | 视图、命令面板和主题，不执行系统操作 |

每个 seam 使用版本化 TypeScript 接口和结构化 JSON。组合失败时回退到上一次有效组合。Rust RPC 重新校验所有路径、ID、权限和取消信号。

## 组合顺序

组合按照以下顺序构造。

1. 加载固定的 Rust capabilities。
2. 读取 profile 的 manifest、lockfile 和 ordered patches。
3. 校验插件来源、摘要、兼容范围和能力声明。
4. 构造默认 Codex profile。
5. 按 patch 顺序应用可替换 seams。
6. 执行组合健康检查。失败时恢复上一次组合并报告 `restart-required` 或可重试错误。

插件只能依赖公开 SDK。它们不能 import `.upstream`、私有 Rust RPC、用户凭据或未声明的文件路径。

## 后果

默认行为有明确的兼容基线，创新可以在不修改内核的情况下试验。Agent loop 和 UI 的替换会增加接口维护和回归测试成本，因此每个 seam 都需要 parity fixture 和兼容版本范围。
