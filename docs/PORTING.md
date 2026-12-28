# Codex 0.181.0-alpha.32 移植记录

基线为 [OpenAI Codex rust-v0.181.0-alpha.32](https://github.com/openai/codex/releases/tag/rust-v0.181.0-alpha.32)，提交 [f0f36e63](https://github.com/openai/codex/tree/f0f36e63beb5626729251413a2e4e615e088af39)。版本号、发布日期、发布归档和代表性文件的摘要见 [release.json](../upstream/codex/release.json)。所有上游路径均相对于 `codex-rs/`。

## 架构治理

职责边界、禁止依赖、参数与提示词对照矩阵、发布门槛见 [架构治理](ARCHITECTURE_GOVERNANCE.md)。

## 分层

```text
cordiact (Rust 启动器)
  └─ Node 26 / TypeScript
       ├─ 终端交互 · JSONL · 插件 · 回合 · 会话 · 工具与审批
       ├─ 独立 Worker / QuickJS WASM，每个 Code Mode 单元一个实例
       └─ 私有 stdin/stdout
            └─ cordiactd (Rust)
                 ├─ 登录与凭据 · Responses HTTP/SSE、WebSocket · MCP
                 └─ 执行策略 · 沙盒 · PTY · 补丁 · 图片 · SQLite/WAL · rollout 迁移
```

`cordiactd` 与客户端具有相同的用户权限。客户端用管道创建专属进程，关闭输入端即回收该进程及其子任务。它没有公共监听地址。单条请求包含递增的 `id`、`method` 和 `params`。模型流在同一 ID 下产生多个 `event`，最终仅返回一次 `result` 或 `error`。`cancel` 复用请求 ID。用户决定和工具参数分开传输。模型没有直接调用系统管道的接口。

| 上游实现 | CordiAct 对应位置 | 处理方式 |
|---|---|---|
| `features/src/lib.rs`、`cli/src/main.rs`、`app-server/src/request_processors/catalog_processor.rs` | [features.ts](../packages/cli/src/features.ts)、[build.mjs](../scripts/build.mjs) | 取固定版本的可用开关定义、顺序和默认值。TS 处理用户开关和线程查询，Rust 执行带版本校验的 TOML 写入 |
| `app-server/src/config_manager_service.rs`、`config/src/fingerprint.rs` | [configuration.ts](../packages/cli/src/server/configuration.ts)、[config](../crates/system/src/config) | 复用上游版本计算与配置类型，移植 TOML 选择器、合并、冲突和原子更新。TS 提供编辑器配置视图 |
| `protocol/src/dynamic_tools.rs`、`app-server/src/dynamic_tools.rs` | [dynamic.ts](../packages/agent/src/tools/dynamic.ts) | TS 规范化声明、客户端请求、回执、隔离临时线程及工具发现 |
| `ext/skills/src`、`config/src/skills_config.rs` | [skills.ts](../packages/agent/src/loop/skills.ts)、[storage.rs](../crates/system/src/storage.rs) | TS 按受信任范围发现本地技能，处理点名与上下文。Rust 原子写入技能开关 |
| `app-server/src/request_processors/account_processor.rs`、`memories/write/src/guard.rs` | [usage.rs](../crates/system/src/api/usage.rs)、[rate-limits.ts](../packages/agent/src/loop/rate-limits.ts) | Rust 读取账户或服务用量，TS 选择额度、转换通知、判断记忆任务是否启动 |
| `memories/write/src`、`ext/memories/src`、`state/src/runtime/memories` | [memories](../packages/agent/src/memories) | TS 管理开关、提取、私有合并会话、SQLite、工具和上下文。Rust 复用配置默认值、脱敏和文件锁 |
| `core/src/tasks/review.rs`、`prompts/src/review_request.rs`、`protocol/src/review_format.rs` | [review.ts](../packages/agent/src/loop/review.ts) | 从发布树提取审查模板。TS 选择目标、隔离上下文、解析结果并将用户可见意见写回父会话 |
| `core/src/guardian/recorded_tool_call.rs`、`core/src/mcp_tool_call/recorded.rs` | [recorded-review.ts](../packages/agent/src/loop/recorded-review.ts) | TS 使用独立上下文评估已记录的命令、补丁、权限或 MCP 调用，不执行或缓存授权 |
| `ext/guardian-reviewer/src`、`core/src/guardian`、`prompts/templates/guardian` | [guardian.ts](../packages/agent/src/loop/guardian.ts) | 同步独立审核，使用官方策略、结构化输出、只读工具和拒绝计数。Rust 对权限取只读交集 |
| `core/src/config/{permissions,permission_path}.rs`、`sandboxing/src/policy_transforms.rs`、`core/src/tools/handlers/request_permissions.rs` | [permissions](../crates/system/src/permissions)、[permissions.ts](../packages/agent/src/tools/permissions.ts) | Linux 权限编译和授权交集复用上游逻辑。TS 独立处理审批、单命令、回合与会话期限 |
| `cli/src/debug_sandbox.rs`、`app-server/src/command_exec.rs` | [command.rs](../crates/system/src/command.rs)、[command.ts](../packages/cli/src/command.ts) | 沙盒命令、二进制输入、独立输出流、PTY 和超时控制 |
| `core/src/turn_diff_tracker.rs`、`core/src/tools/events.rs` | [diff.ts](../packages/agent/src/loop/diff.ts)、[patch.rs](../crates/system/src/patch.rs) | TS 按提交顺序跟踪净改动、连续移动和撤销。Rust 从沙盒内的 `AppliedPatchDelta` 取得文本，复用 `similar` 计算差异 |
| `core/src/unified_exec/process_manager.rs`、`app-server/src/request_processors/thread_processor.rs` | [background.ts](../packages/agent/src/tools/background.ts)、[process.rs](../crates/system/src/process.rs) | TS 维护线程归属、进程编号和工具反馈。Rust 保存进程句柄，查询与终止可和输入轮询并行。使用终端 `/ps`、`/stop` 或编辑器实验接口管理 |
| `tui/src/chatwidget/slash_dispatch.rs` | [terminal.ts](../packages/cli/src/terminal.ts) | `/init` 直接从固定源码提取项目指引模板，进入同一个对话循环 |
| `tui/src/app/transcript_export.rs`、`tui/src/clipboard_copy.rs` | [transcript.ts](../packages/cli/src/transcript.ts)、[export.rs](../crates/system/src/export.rs) | TS 从会话日志提取用户可见内容并对照官方 Markdown 快照。Rust 验证目录和文件身份并原子保存。终端剪贴板限 100,000 字节 |
| `tui/src/get_git_diff.rs` | [git-diff.ts](../packages/cli/src/git-diff.ts)、[diff-pager.ts](../packages/cli/src/tui/diff-pager.ts) | 当前沙盒内查看暂存、工作树和未跟踪文件。只读本地 Git 数据，禁用外部差异程序、可执行过滤器和延迟抓取 |
| `arg0`、`linux-sandbox`、`sandboxing`、`utils/pty`、`apply-patch`、`execpolicy` | [process.rs](../crates/system/src/process.rs) | 原始 crate 加边界适配，固定启动工作区 |
| `prompts/src/permissions_instructions.rs`、`prompts/src/model_messages/permissions.rs` | [permission-prompt.ts](../packages/agent/src/loop/permission-prompt.ts) | 读取已解析的权限档案和发布版模板，按模型、审核方式和临时权限工具选择提示，对路径和通配模式共用字节预算 |
| `core/src/responses_metadata.rs`、`codex-api/src/requests/headers.rs` | [api.rs](../crates/system/src/api.rs)、[model.ts](../packages/agent/src/loop/model.ts) | 复用原版请求头构造函数。区分会话、线程、审核请求与缓存标识，HTTP 和 WebSocket 建连传递相同的关联字段 |
| `login`、`codex-api`、`http-client` | [api.rs](../crates/system/src/api.rs) | 复用登录、HTTP、SSE 和事件解码 |
| `core/src/client.rs`、`codex-api` | [websocket.rs](../crates/system/src/websocket.rs)、[model.ts](../packages/agent/src/loop/model.ts) | TS 比对请求参数、上下文与已完成输出。Rust 核对账号绑定和连接后只发送新增输入。握手失败回退到 HTTP |
| `app-server/src/request_processors/mcp_processor.rs`、`codex-mcp/src/client_tool_catalog.rs` | [mcp.ts](../packages/cli/src/server/mcp.ts)、[mcp-catalog.ts](../packages/agent/src/tools/mcp-catalog.ts) | TS 处理启动事件、目录、资源和编辑器直接调用。连接归属当前线程，隔离线程不会启动 MCP |
| `rmcp-client`、`core/src/mcp_tool_call.rs` | [mcp.rs](../crates/system/src/mcp.rs)、[mcp.ts](../packages/agent/src/tools/mcp.ts) | 官方 stdio 和 Streamable HTTP 传输，TS 处理发现、过滤、资源、审批、标准表单与回执 |
| `core/src/session/multi_agents.rs`、`prompts/src/multi_agent_instructions.rs` | [agent-policy.ts](../packages/agent/src/loop/agent-policy.ts)、[agents.ts](../packages/agent/src/tools/agents.ts) | 根据模型目录选择协作版本、角色与可用工具。TS 管理多层代理、线程容量、任务队列和父子消息 |
| `core/src/tools/handlers`、`ext/goal` | [agents.ts](../packages/agent/src/tools/agents.ts)、[control.ts](../packages/agent/src/tools/control.ts) | 子线程、消息、等待、状态、目标、预算、自动续跑与规划提问 |
| `core/src/config/edit.rs`、`rollout` | [storage.rs](../crates/system/src/storage.rs) | 原子写入选定配置，系统文件锁保护同一会话的写入 |
| `thread-store/src/local/paginated_fork.rs`、`core/src/thread_rollout_truncation.rs` | [fork.ts](../packages/agent/src/loop/fork.ts) | 按回合定位到原始记录，选择模型和编辑器共同使用的前缀 |
| `protocol/src/turn_input.rs`、`core/src/session/inject.rs` | [injection.ts](../packages/agent/src/loop/injection.ts)、[history.ts](../packages/agent/src/loop/history.ts) | TS 按批校验并持久化客户端历史，压缩和代理继承按条目选择内容 |
| `tui/src/app/{recap,recap_history}.rs`、`tui/src/temporary_structured_request.rs` | [recap.ts](../packages/agent/src/loop/recap.ts)、[structured.ts](../packages/agent/src/loop/structured.ts) | 使用官方回顾指令与字节预算，TS 选择可见记录，临时请求禁用工具与持久化 |
| `tui/src/app/working_directory.rs`、`tui/src/chatwidget/working_directory.rs` | [directory.ts](../packages/cli/src/directory.ts) | 切换宿主工作目录，核对基础权限，保留原会话并在目标目录创建分支 |
| `context-fragments/src/side_conversation.rs`、`tui/src/app_server_session.rs` | [side.ts](../packages/agent/src/loop/side.ts)、[screen.ts](../packages/cli/src/tui/screen.ts) | 复用原版指令和历史分界。TS 隔离临时旁聊的上下文、输入队列与工具状态 |
| `core/src/tasks/user_shell.rs`、`core/src/context/user_shell_command.rs` | [user-shell.ts](../packages/agent/src/loop/user-shell.ts)、[session.ts](../packages/cli/src/server/session.ts) | TS 分配独立或随回合运行的用户命令，Rust 单独启动本地进程。输出按原版上下文格式进入下一次采样 |
| `core/src/session/approved_plan.rs`、`app-server/src/request_processors/turn_processor.rs` | [approved-plan.ts](../packages/agent/src/loop/approved-plan.ts)、[process.rs](../crates/system/src/process.rs) | 在目标线程沙盒内比对附件。TS 按模型预算和 UTF-8 边界加入已批准正文 |
| `core/src/session/turn.rs`、`stream_events_utils.rs`、`model_request.rs` | [loop](../packages/agent/src/loop) | TS 管理重试、请求、工具回执、追问、用量与中断 |
| `core/src/context_manager`、`compact.rs`、`agents_md.rs` | [history.ts](../packages/agent/src/loop/history.ts)、[context.ts](../packages/agent/src/loop/context.ts) | TS 配对调用、恢复、分叉、压缩和项目指令 |
| `core/src/tools/{router,parallel,orchestrator}.rs` | [router.ts](../packages/agent/src/tools/router.ts) | TS 注册、分发、按写入顺序调度并保持结果顺序 |
| `core/src/tools/handlers` | [shell.ts](../packages/agent/src/tools/shell.ts)、[edit.ts](../packages/agent/src/tools/edit.ts) | 指令、长进程、输入、补丁、图片和计划 |
| `code-mode-runtime/src/runtime` | [code.ts](../packages/agent/src/tools/code.ts)、[worker.ts](../packages/agent/src/tools/worker.ts) | TS 管理单元与生命周期。QuickJS WASM 解释模型脚本，复用上游 JS 辅助函数 |
| `models-manager/src/{manager,model_info}.rs`、`prompts/src/update_plan_instructions.rs` | [assets.ts](../packages/agent/src/assets.ts)、[collaboration.ts](../packages/agent/src/loop/collaboration.ts) | TS 选择最长模型前缀、通用模型回退、清单提示和规划模式 |
| `models-manager`、`prompts/templates`、`core/assets/tools/apply_patch.lark` | [build.mjs](../scripts/build.mjs) | 从已校验的发布树直接提取，离线包内置 |
| `app-server/src/`、`app-server-protocol/schema/` | [server](../packages/cli/src/server) | TS 实现本地 v2 请求、通知、审批、线程和中断。编译引用上游类型，测试使用同一版本 JSON Schema |
| `tui/src/bottom_pane`、`tui/src/history_cell`、`tui/src/resume_picker` | [tui](../packages/cli/src/tui) | TypeScript 接收键盘和粘贴事件，处理流式更新、插话与排队、会话选择、审批与终端恢复 |
| `exec/src/exec_events.rs`、`event_processor_with_jsonl_output.rs`、`tui/src` | [cli](../packages/cli/src) | TS 实现交互、流式输出、消息和工具事件 |

## 如何验证

1. `python3 scripts/upstream.py` 拉取固定提交。已有归档可用 `--archive 文件`。每次构建都会用 `--check` 检查完整目录、版本和许可。构建目录中的 `.upstream` 保持原文。
2. `Cargo.lock` 和 CI 实际依赖树同时检查 Rust 边界。禁止引入上游 `codex-core`、`codex-cli`、`codex-exec`、`codex-tui`、`codex-app-server`。`codex-exec-server` 在这里提供本地文件与执行接口。
3. `tests/parity.py` 将两个客户端接到同样的回环 Responses 流，分别启动全新的 HOME 和 Git 仓库。对比 JSONL、请求字段、回执类型、调用 ID、权限拒绝与文件内容。忽略随机线程 ID、临时根路径、计时和分块 ID。`tools.json` 来自此版本在相同环境下发出的静态工具规格。它只包含工具声明。
4. `tests/agents.py`、`tests/goals.py`、`tests/mcp.py` 对照两个版本的多代理接口、目标续跑、工具搜索和资源结果。`tests/review.py` 对照审查规则、CLI 结果、编辑器事件和目标模板。`tests/websocket.py` 对照跨回合增量与切换模型，验证工具回执、拒绝升级、断流重连、权限和项目指令变化。
5. `tests/accounts.py`、`tests/integration.py` 和 `tests/tui.py` 额外覆盖模拟登录、回调取消和账号隔离、环境隔离、流中断、重复调用、恢复、分叉、压缩、沙盒、终端交互和代码单元。测试不需要网络模型、真实账户或付费凭据。
6. `tests/app_server.py` 使用 Python `jsonschema` 对照官方 stdio 服务，检查请求与通知结构、命令、拒绝、提问、中断、插话、分页、跨工作区恢复和并发线程。
7. `tests/permissions.py` 对照权限工具声明与拒绝回执，对照会话内沙盒切换与跨回合行为，验证受限路径、命名档案、网络策略、授权交集、切换回收和过期。另对照十种权限组合的模型提示。
8. `tests/commands.py` 直接对照原版沙盒与编辑器命令的输出和退出状态。额外覆盖字节流、终端缩放、中止与超时。
9. `tests/guardian.py` 比较原版审核指令、工具、判断及 v2 通知。验证沙盒只读、历史隔离、超时、非法回复、连续拒绝和显式人工覆盖。
10. `tests/memories.py` 对照四个官方记忆工具，覆盖默认关闭、空闲筛选、跨进程互斥、v1 与 v2、隐私隔离和失败后恢复。
11. `tests/history.py` 对照会话命名、翻页、回退、归档与取消归档。验证中断回退、重启后模型历史和写入锁。`tests/tui.py` 验证 `/new`、`/clear` 和 `/rollout`，包括用量重置、临时会话和命名失败后保留原会话。
12. `tests/file_search.py`、`tests/skills.py` 对照文件路径与字素下标、技能开关、显式与文本点名，验证终端选择、撤销、信任隔离、历史回放和软链接处理。
13. `tests/configuration.py` 对照配置来源、版本冲突、覆写、合并、删除和错误码。另测两台客户端写入、注释保留、权限隔离和局部刷新。
14. `tests/workspaces.py` 对照 CLI 附加目录和编辑器工作区替换，验证跨目录命令与补丁、元数据保护和权限收回。
15. `tests/dynamic_tools.py` 核对动态工具事件、回执和显式隔离指令，覆盖恢复、取消、延迟发现、Code Mode 和无效输入。
16. `tests/diffs.py` 对照应用结果、回合累计差异与撤销，另测大补丁、敏感上下文隔离和部分写入。`tests/tui.py` 使用 PTY 测试 `/diff` 翻页与过滤器处理。
17. `tests/environments.py` 对照空环境、跨回合选择、指令来源与线程设置。覆盖重启、Code Mode 和嵌套仓库的信任边界。
18. `tests/summaries.py` 对照公开摘要的分段、顺序与 JSONL 输出。另测 WebSocket 增量、断流去重、终端和私有字段隔离。
19. `tests/elicitation.py` 对照 MCP 表单、网址确认、取消和拒绝，另测非法字段、中断、非交互模式及终端提交流程。
20. `tests/mcp_editor.py` 对照服务状态、分页、工具过滤、资源与直接调用，覆盖隔离线程、会话内目录复用和独立表单。
21. `tests/models.py` 对照模型排序、升级信息、命名空间、回退模型请求、清单开关和协作模式提示词。
22. `tests/proposals.py` 对照规划消息与草案的增量顺序、替换、缺少闭合标记、终端回放和编辑器恢复。验证附件交接、无环境回退、正文分片和超长输入错误，以及终端的当前会话执行、新会话执行、继续规划、取消和排队。
23. `tests/injections.py` 对照历史注入内容与顺序，覆盖错误批次、重启、压缩、派生线程和工具隔离。
24. `tests/recorded_reviews.py` 对照独立评估的实际动作、错误和证据范围，验证跨线程取消、只读权限和无授权缓存。
25. `tests/delegation.py` 对照 v1 和 v2 的角色、协作模式、工具目录、Code Mode 调用、三层任务和父子元数据。验证默认并发量与名额回收。
26. `tests/background.py` 对照后台终端的进程编号、工作目录、分页、授权条件和停止行为，覆盖轮询时停止、已退出会话的尾部输出。
27. `tests/history.py` 和 `tests/tui.py` 检查命令与摘要的回放、跨压缩导出、临时会话、剪贴板、冲突以及确认后目标变动。
28. `tests/children.py` 对比两代协作协议的回合归属、子线程读取、控制权限和活动通知，实测终端概览、问题跟进和审批切换。
29. `tests/side.py` 逐字核对官方指令和边界，验证两种终端中的临时旁聊、压缩、草稿与排队内容隔离。
30. `tests/forks.py` 对照官方完整和指定回合的分叉、活动回合状态、实验权限和错误响应。检查压缩前的截断、重新加载和二次分叉。
31. `tests/directory.py` 检查当前目录、命令与写入范围、项目指令重新加载、额外目录、切换取消和两侧恢复。
32. `tests/user_shell.py` 对照直接命令的退出码、事件、上下文及回合归属，验证手动确认、迟到的答复、中断、超时、沙盒隔离和恢复。
33. `tests/recap.py`、`recap.test.ts` 对照原版回顾提示词、近期对话边界、中文和表情的截断、项目上下文隔离、非法输出和取消。
34. `tests/features.py` 对照官方开关状态、线程覆盖、紧凑分页、配置写入与清除，检查保留嵌套设置和隐藏自定义指令。
35. `tests/install.py` 安装离线包后直接运行其中的 TypeScript 插件，给随附的 Python 示例补测试、验证失败、修改实现并确认两项测试通过。重启后读取同一会话，再检查篡改分卷和卸载保护。
36. `tests/guest_bridge.py` 在 ARM64 Debian 13 容器中用原版 CordiHost 客户端连接模拟 Android 端，验证标准 MCP 工具发现、调用审批和范围限制。`tests/guest_vm.py` 可在断网的 QEMU 快照里使用指定版本的来宾镜像，检查传输、安装、沙盒、真实文件修改、重启和内置 MCP 客户端。模型服务和 Android 端均为模拟，参阅[来宾指南](CORDIHOST.md)。
37. `tests/usage.py` 对照月度美元用量、无限额方案、SSE 和 WebSocket 额度通知。检查终端手动刷新、认证、拒绝跨源与重定向、无效金额和通知退订。`rate-limits.test.ts` 覆盖记忆提取启动的额度边界。
38. `scripts/reference.py` 下载的原版程序只用于对照。安装包只从这些资产中选取已核验的独立 `bwrap`，其摘要在编译时写入官方沙盒组件。

## 已知差异与后续顺序

- `/recap` 由用户手动触发，不会因为终端失焦而自动产生请求。一次临时请求最多等待 30 秒，回复上限 8 KiB，额外的工具调用直接拒绝。暂未接入原版失焦后的自动回顾和自动命名。
- `!` 和 `thread/shellCommand` 按原版在模型沙盒外执行用户命令。终端增加单独的手动确认，编辑器须自行确认。保留本项目的进程环境过滤和执行规则，最多并发 8 条辅助命令，收集前 1 MiB 输出，超时与中断返回简短错误。与原版的 shell 快照和输出截断细节有差异。
- 终端把已批准方案带到新会话时使用原版的正文分片路径，不另写本机附件。超出预算时保留原会话，不截断方案。编辑器支持传入已有附件路径。
- `/cd` 只处理本地可保存会话。未受信任的新目录需要手动确认，确认后项目指令仍关闭。可用 `/trust` 单独调整。尚未接入托管工作树。
- `/side` 和 `/btw` 支持临时旁聊，主回合忙时进入队列，完成后切换。尚未支持持久化旁聊和并排运行。旁聊可以调整模型，不能切换权限档案或修改信任状态。
- `/agents` 和 `/subagents` 展示进程内的实时任务，尚未移植跨项目代理中心、子线程长期存储或恢复。使用固定发布版的代理别名表。
- 本次是逐步移植的第一条可执行基线。命令行和 JSONL 优先覆盖日常编码流程。尚未覆盖全部斜杠命令、Vim 编辑模式、图像粘贴、所有编辑器接口、远程环境和后台任务。已支持的 v2 方法见[本地协议](APP_SERVER.md)。
- `/copy` 和 `/export` 支持 OSC 52，尚未接入本地桌面剪贴板。导出使用当前版本可还原的记录，省略文件改动正文、MCP 参数和返回值，也不会从旧日志的私有载荷重建缺失的活动。
- 文件改动通知在开始时显示原始提议的补丁段，完成时使用实际文本差异。终端 `/diff` 的暂存和工作区预览各限制在 4 MiB，最多比较 256 个未跟踪文件，遇到截断会提示。
- 本地技能限定为普通文件，拒绝符号链接。每个技能根目录最多遍历 1,024 个目录、6 层，最多发现 256 个有效技能，点名读入前 8,000 字节。暂不加载云端目录、插件市场和随原版安装的系统技能。
- 支持 HTTP Responses 和 WebSocket。WebSocket 仅在同一连接、相同采样选项及完整前缀一致时使用 `previous_response_id`。未启用原版的预热请求、Responses Lite 专有优化、Hosted Tools 全集和全部商业账户策略。自定义模型服务使用独立的 `env_key`。登录使用 CordiAct 的私有目录。
- MCP 使用用户选择的私有配置。尚未提供完整的 MCP OAuth 登录、专用身份验证提示或动态 HTTP 请求头助手。使用协议 `2025-06-18`，同一连接中存在多次并行工具调用时拒绝无法定位来源的提问。子代理共享工作区，v2 可多层派生，v1 受 `agents.max_depth` 限制。子代理记录只在当前进程内存中存在，总数上限为 64。消息使用明文的本地记录，尚未移植加密代理消息、V3 和跨进程唤醒。目标用量按本线程的未缓存输入和输出统计。
- 自动审核默认关闭，需要明确启用。实现本地同步审核，尚未接入托管策略、影子评估、历史检索、异步 Guardian v2/v3 与在线可用性目录。ChatGPT 使用发布版的审核模型目录，其他提供方使用当前模型开启独立会话。审核证据限制在近期的文本记录，读取工具最多连续采样八次，严格解析单个 JSON 判断。审批和用户请求的输入可能分别产生用量。
- 账户额度只读。自定义 `usage_url` 要求与模型服务同源，不跟随重定向。内置服务仅对普通 ChatGPT 登录查询，未接入其他专用部署、重置积分明细与兑换、Luna Reserve 或增购提示。
- 记忆采用每个工作目录和提供方各自的 SQLite 基线及受限虚拟文件工具。生成前按发布版阈值检查 ChatGPT 额度。暂未接入全局跨项目检索和记忆引用的完整界面。详见[记忆说明](MEMORIES.md)。
- Code Mode 的虚拟机、内存上限、计时与原版不同。工具调用通过结构化消息回到同一个 TS 路由器，模型代码无法直接访问 Node 运行时。支持的工具与能力按本机注册内容生成。
- 只在完整响应后分派工具。断流不会执行待确认的文件改动。恢复时给未完成的调用补中断回执。新日志使用官方 paginated JSONL。`migrate-rollouts` 默认只读，`--apply` 在 Rust writer lock 下迁移官方旧格式，旧 CordiAct 日志由受限转换器迁移并保留 `.legacy-*.bak`。`migrate-nfs-db` 复用官方 WAL 备份和权限检查。
- 现有的 CordiHost 专用 SiWC、图形工作台、自研长期记忆、独立模型审批和团队插件保存在 [历史分支](https://github.com/wuyhong715/CordiAct/tree/history/cordiact-alpha3)。这些功能的迁移须排在官方行为兼容工作之后。
- `packages/web` 提供 Codex 风格的独立图形工作台和插件管理页，它属于 CordiAct 的交互扩展，不改变官方 Agent 循环、参数或提示词。没有宿主 app-server bridge 时只展示演示状态，真实会话与插件状态必须由现有协议恢复。
