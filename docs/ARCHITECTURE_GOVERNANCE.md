# CordiAct 架构治理

本文规定 CordiAct 对 Codex `rust-v0.181.0-alpha.32` 的移植边界、职责分工和验收规则。它服务于代码审查、版本升级和插件开发。本文描述治理目标与当前实现状态，功能完成度以 CI 和差距报告为准。

## 治理目标

CordiAct 采用 Rust 系统底座和 TypeScript Agent 上层。用户面对的 CLI、终端工作台、app-server、回合行为、工具编排、提示词、参数和 JSONL 记录，必须以锁定的官方发布版为行为基线。CordiAct 扩展只能通过显式插件或配置加入，不能改变官方默认路径。

“零体验损失”是验收目标，不是未经测试的声明。每项行为必须同时核对功能、参数、默认值、错误码、提示词、事件顺序、JSON 字段、退出状态、文件效果和安全边界。无法证明一致的功能必须记录在差距报告中，不能在发布说明中标为完成。

## 固定基线

- 上游版本为 Codex `0.181.0-alpha.32`，提交 `f0f36e63beb5626729251413a2e4e615e088af39`。
- 上游树位于 `.upstream/codex-rs`，由 `upstream/release.json` 的目录摘要、归档摘要、版本和代表性文件摘要锁定。
- 上游 Rust Agent、CLI、TUI、app-server 和 app-server-client 不得成为 CordiAct 的产品依赖。上游可执行文件只用于隔离对照。
- 官方源代码、许可证和 NOTICE 保持原文。移植代码在对应文件注释中标注上游路径和 Apache-2.0 来源。
- 默认运行时数据目录为 `~/.cordiact/codex`。只有用户显式设置的 `CORDIACT_HOME` 才能改变它。产品不会无提示扫描或领取 `~/.codex` 中的真实会话、账号或权限。

## 组件职责

```text
cordiact launcher
  └─ Node 26 / TypeScript CLI、TUI、app-server 和 Agent
       └─ 私有 stdin/stdout RPC
            └─ cordiactd / Rust system
                 ├─ 认证、凭据、Responses HTTP/SSE/WebSocket
                 ├─ Linux 沙盒、执行策略、PTY、补丁和进程
                 ├─ MCP 传输、文件搜索和受限系统调用
                 ├─ 配置原子写入与跨进程锁
                 └─ SQLite、WAL/NFS 和 rollout 迁移原语
  └─ Web 工作台（packages/web）
       ├─ 会话、消息、计划、审批和任务记录视图
       └─ 插件管理视图（仅通过 app-server bridge 发起请求）
```

### Rust 系统底座

Rust 负责必须在系统边界内保证的能力。

- 进程创建、PTY、终止、超时、输出上限和后台句柄
- 沙盒、执行策略、权限路径归一化、网络策略和补丁应用
- 登录、凭据隔离、Responses 请求关联字段、SSE/WebSocket 传输和 MCP 低层传输
- 配置解析、来源合并、原子写入、文件身份检查和跨进程锁
- rollout writer lock、分页日志物理写入、SQLite 状态、NFS 数据库迁移和 WAL 备份
- 文件搜索、图片和音频的系统级读取，以及脱敏和路径校验
- 仅提供无产品语义的请求/响应原语。Rust 不决定 Agent 循环、提示词、工具排序、审批交互或会话界面

Rust 新接口必须满足以下条件。

1. 输入和输出是稳定、可校验的 JSON 值，错误包含可操作的类别，不把秘密写入错误文本。
2. 任何路径、文件、进程和锁都在 Rust 重新校验，不能信任 TypeScript 传来的工作目录或 ID。
3. 取消是幂等的。调用方断开时释放子进程、文件句柄、网络流和锁。
4. 新依赖必须说明它属于系统原语。禁止通过依赖树引入官方 Agent、CLI、TUI 或 app-server。

### TypeScript Agent 与交互层

TypeScript 负责官方 Agent 的可观察行为和用户体验。

- CLI 参数解析、帮助文本、子命令路由、退出码和非交互输出
- 终端工作台、独立图形工作台适配、编辑器 app-server v2 方法和通知
- Agent 回合循环、Responses 输入组装、重试、中断、工具编排、并行顺序和回执配对
- 上下文窗口、项目指令、技能、压缩、回顾、规划、旁聊、子代理、团队和队列
- 官方提示词、权限提示、协作模式、审查模板和模型目录的选择与渲染
- 会话目录、thread 元数据、分页 rollout、JSONL 投影、恢复、分叉、回退和时间线
- 长期记忆、插件生命周期、动态工具、UI 状态和用户可见活动

TypeScript 不得直接执行模型命令、绕过 Rust 权限或读取用户凭据。所有本机副作用必须通过 `Requests` 调用 Rust。上层可以拒绝一个请求，但不能把 Rust 已拒绝的操作重新执行一遍。

### TypeScript 插件

插件是受信任的 Node 代码，使用 `@cordiact/sdk` 注册工具和事件观察器。插件不能替换内置 Agent、权限、沙盒、历史、提示词或 Rust RPC 实现。

- 插件只能通过显式 `--plugin` 或受信任的插件市场配置加载
- `activate` 阶段注册工具、事件和清理函数。工具输入必须自行校验，结果必须可 JSON 序列化
- `readOnly` 只表示调度提示，不授予额外文件、网络、凭据或模型权限
- 插件收到当前线程、工作目录、取消信号和权限说明，但不能伪造审批结果、线程 ID 或系统事件
- 插件异常必须隔离到当前注册项。清理函数按逆序执行，并保留后续清理
- 插件不得把秘密、原始响应、私有推理或未脱敏文件内容写入事件观察器

### Web 工作台

Web 工作台只负责图形呈现和用户输入，不复制 Agent 循环或权限实现。它通过宿主注入的 `window.cordiact.request` 调用 app-server，所有命令、文件、模型和插件副作用仍经过 TypeScript Agent 与 Rust 系统底座。插件管理页可以展示和请求启停状态，但不能自行 import 插件、修改凭据、伪造审批或改变默认提示词。插件事务必须通过 `plugin/transaction/completed` 或 `plugin/transaction/failed` 刷新状态。Web 的消息和审批状态必须由 app-server 通知恢复。断线恢复使用实验事件游标，超出有界窗口时按完整线程快照重建。演示数据只能在没有 bridge 时使用，不能进入生产日志。

## 依赖与边界规则

### Rust 依赖规则

`Cargo.lock` 是可审计的边界。`python3 scripts/upstream.py --check` 必须通过。禁止以下上游产品 crate 进入依赖树。

- `codex-core`
- `codex-cli`
- `codex-exec`
- `codex-tui`
- `codex-app-server`
- `codex-app-server-client`
- `codex-guardian-v2`
- `codex-guardian-v3`

允许使用固定版本的系统原语 crate，例如 `codex-login`、`codex-api`、`codex-protocol`、`codex-sandboxing`、`codex-exec-server`、`codex-rollout`、`codex-state` 和 `codex-thread-store`。引入上游 crate 时必须在 `scripts/upstream.py` 的 required 集合和本文件的职责表中有对应理由。

### TypeScript 依赖规则

- 依赖版本由 `package.json`、`pnpm-lock.yaml` 和离线包共同锁定
- `packages/agent` 不得 import CLI 的 UI 实现。`packages/cli` 通过公开 Agent API 调用上层能力
- 业务代码不得 import `.upstream` 的内部实现。协议类型只允许从已生成的 schema 入口引用
- 新能力优先采用服务接口或插件注册，不向全局单例增加隐式状态
- Node 子进程只用于 launcher、Rust system 和受明确约束的工具运行。模型生成代码使用独立受限运行时

## 官方对齐规则

每个能力都必须有四份材料。

1. **来源**。上游文件、版本、相关参数和提示词模板。
2. **实现**。CordiAct 文件、Rust/TS 边界和刻意差异。
3. **对照测试**。同一临时 HOME、同一临时 Git 仓库、同一回环模型下的官方结果和移植结果。
4. **差距记录**。仍未对齐的字段、提示词、交互、错误或平台差异，含影响和后续计划。

对照测试至少比较以下内容。

| 类别 | 必须比较 |
|---|---|
| 参数 | 长短选项、可重复选项、默认值、互斥、位置参数、`--`、帮助和错误退出码 |
| 模型请求 | model、reasoning、text、tools、parallel_tool_calls、服务层级、关联 headers、输入顺序 |
| 提示词 | 基础指令、项目指令、权限提示、技能目录、协作模式、审查和记忆提示，使用固定文本快照或规范化字段比较 |
| 工具 | 声明、名称空间、调用 ID、并发顺序、审批、沙盒、输出截断、回执和中断恢复 |
| 历史 | session metadata、ordinal、history sequence、task 边界、item_completed、压缩、分叉、回退、时间线和下一轮上下文 |
| 协议 | app-server 请求、响应、通知、分页 cursor、schema、错误 code 和 transport 行为 |
| UI | 流式增量、键盘输入、粘贴、审批、排队、切换、重连、图形工作台状态和终端恢复 |
| 文件效果 | 工作目录、权限、补丁文本、Git 状态、备份、原子替换和清理结果 |

随机 ID、临时路径、计时和分块 ID 可以在测试中规范化。任何其他字段必须说明理由后才可忽略。

## 会话与存储治理

- 新日志使用 Codex paginated JSONL。物理 `ordinal` 从 0 连续递增，`session_meta` 位于 0，模型输入输出使用 `history_sequence`。
- `item_completed` 是编辑器时间线的投影。模型输入和界面时间线都必须可从同一日志恢复，不能只写其中一类。
- 外部官方日志只允许在用户选定的 `CORDIACT_HOME` 中导入，并拒绝账号绑定、子代理、附加分支、路径/ID 不匹配和危险权限。外来 developer/environment 指令不直接进入新主机上下文。
- legacy 日志迁移默认 dry-run。`--apply` 由官方 Rust 存储原语持锁执行，TypeScript 负责报告和旧 CordiAct 的受限转换。迁移前保留备份，失败不得修改源文件。
- `thread-writer-locks` 和文件锁覆盖打开、重写、回退、分叉和迁移。原子 rename 不能制造短暂的无锁窗口。
- SQLite 迁移必须先停止客户端、保留 WAL 备份、保留文件权限并能重复执行。真实账户和用户目录不得用于测试。

## 变更流程

1. 在 `docs/PORTING.md` 找到官方来源，更新本表中的职责和差距记录。
2. 先写官方与移植版的最小对照测试，再修改实现。涉及提示词时必须保存规范化快照。
3. 若改 Rust 边界，同时更新协议字段、错误类别、取消语义和依赖审计。若改 TypeScript Agent，同时更新 CLI、app-server、JSONL 和 UI 测试。
4. 使用一个小提交完成一个行为主题。提交消息说明官方来源和是否改变存储格式。禁止混入无关格式化或历史迁移。
5. 本地遵守串行验证，不进行 APK 打包，也不把本地 Rust 编译结果当作完整验收。完整 Rust 编译、Clippy、安装包和 ARM64 验证必须在 GitHub Actions 完成。
6. 只有在双架构工作流通过、离线包摘要核对、对照测试全通过、差距文档已更新后，才能快进 `main`。

## 发布门槛

发布前必须满足以下条件。

- `scripts/upstream.py --check` 通过，依赖审计无禁用 crate
- TypeScript `check`、`build`、`test` 通过
- 官方和移植版的 CLI、Responses、app-server、工具、权限、记忆、历史、分叉、回退、UI 和安装测试通过
- x86_64 与 aarch64 GitHub Actions 均通过，包含 Debian 离线构建、Clippy、安装检查和 CordiHost 来宾检查
- 离线包 `SHA256SUMS`、外层 artifact 摘要、分卷摘要和包内文件清单全部一致
- `docs/PORTING.md` 明确列出仍有差距的功能。不存在“语法已覆盖所以产品已完成”的判断
- 任何默认关闭的创新能力，包括长期记忆、独立模型审批和团队扩展，保持关闭并有显式启用路径

## 责任归属

| 领域 | 第一责任文件 | 评审重点 |
|---|---|---|
| Rust 系统原语 | `crates/system` | 安全、锁、取消、错误、依赖和跨平台行为 |
| Agent 循环 | `packages/agent/src/loop` | 请求顺序、提示词、上下文、工具回执和恢复 |
| CLI/TUI/app-server | `packages/cli/src` | 参数、终端交互、协议 schema、通知和退出码 |
| 插件与扩展 | `packages/sdk`、`packages/agent/src/plugins.ts` | 信任、生命周期、权限和版本兼容 |
| 官方资产 | `scripts/build.mjs`、`upstream/codex` | 版本、摘要、许可和提示词来源 |
| 对照测试 | `tests`、`.github/workflows/verify.yml` | 官方等价性、临时环境、双架构和产物 |
| 文档与差距 | `docs/PORTING.md`、本文件 | 事实准确、迁移状态和用户可验证性 |
| Web 工作台 | `packages/web`、`docs/WEB_WORKBENCH.md` | 视觉交互、bridge 契约、可访问性和插件状态呈现 |

治理审查发现职责冲突时，安全边界和官方协议优先。产品创新必须通过独立扩展层实现，不能修改官方默认行为来获得短期便利。
