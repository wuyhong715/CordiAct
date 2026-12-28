# Codex app-server 对齐矩阵

基线为 `rust-v0.181.0-alpha.32`。矩阵用于记录协议移植状态和回归范围。状态取值为 `已对齐`、`迁移中` 或 `待实现`。任何状态变更都需要对应的 schema fixture 和双端对照测试。

## 生命周期与恢复

| 方法或通知 | CordiAct 状态 | 对齐重点 |
| --- | --- | --- |
| `initialize`、`initialized` | 迁移中 | clientInfo、capabilities 和通知选择 |
| `thread/start` | 迁移中 | cwd、模型、沙盒、审批、环境和动态工具 |
| `thread/resume` | 迁移中 | 未完成 item replay、实验恢复事件游标已接入，权限恢复仍需对照 |
| `thread/events/replay` | CordiAct 扩展 | 有界内存事件日志和 reset 标记用于 Web/桌面断线恢复，不改变默认 Codex 通知 |
| `thread/read` | 迁移中 | metadata、turns、items 和分页 |
| `thread/loaded/list` | 已对齐 | 当前连接中的线程和子线程 |
| `thread/closed` | 迁移中 | 登录、daemon 关闭和显式关闭原因 |
| `turn/start`、`turn/steer` | 迁移中 | 输入、队列、设置快照和回合归属 |
| `turn/interrupt` | 迁移中 | 幂等取消和未完成工具回执 |
| `turn/completed` | 迁移中 | 状态、用量、错误和最终 sequence |

## 设置、搜索与记忆

| 方法或通知 | CordiAct 状态 | 对齐重点 |
| --- | --- | --- |
| `thread/metadata/list` | 迁移中 | 已返回持久化元数据，名称、更新时间和分页 cursor 仍需对照 |
| `thread/memory/read` | 迁移中 | 已读取已加载线程的 memory snapshot，默认关闭和未加载线程语义仍需对照 |
| `thread/settings/update` | 迁移中 | 模型、effort、summary、serviceTier、权限和环境 |
| `turn/settings/update` | 迁移中 | 复用线程设置校验，当前回合可变设置和拒绝并发变更仍需对照 |
| `thread/search/stream` | 迁移中 | 已提供最终页和 partial 通知，取消和跨日志检索仍需对照 |
| `experimentalFeature/list` | 已对齐 | 顺序、默认值、过滤和紧凑分页 |
| `config/read` | 已对齐 | layers、version 和敏感字段过滤 |
| `config/value/write`、`config/batchWrite` | 已对齐 | expectedVersion、原子批量和冲突错误 |

## 工具、审批与文件

| 方法或通知 | CordiAct 状态 | 对齐重点 |
| --- | --- | --- |
| `item/commandExecution/requestApproval` | 迁移中 | 命令、cwd、原因、accept 或 decline |
| `item/fileChange/requestApproval` | 迁移中 | 提议差异、路径和实际应用结果 |
| `item/permissions/requestApproval` | 迁移中 | 权限子集、scope 和回收 |
| `item/tool/requestUserInput` | 已对齐 | 表单、超时、取消和记录 |
| `item/tool/call` | 迁移中 | 动态工具路由、callId 和错误 |
| `turn/diff/updated` | 已对齐 | 完整差异替换和大小上限 |
| `thread/shellCommand` | 已对齐 | 用户直接命令、显式确认和输出上限 |
| `thread/backgroundTerminals/list` | 迁移中 | processId、分页和线程归属 |
| `thread/backgroundTerminals/terminate`、`clean` | 迁移中 | 幂等终止和权限边界 |
| `thread/images/read` | 待实现 | 路径校验、图片输出和脱敏 |

## MCP、账号与 daemon

| 方法或通知 | CordiAct 状态 | 对齐重点 |
| --- | --- | --- |
| `mcpServerStatus/list` | 已对齐 | 服务、工具、资源和分页 |
| `mcpServer/startupStatus/updated` | 已对齐 | 启动状态和能力声明 |
| `mcpServer/tool/call`、`resource/read` | 已对齐 | 线程归属和直接调用确认 |
| `mcpServer/elicitation/request` | 已对齐 | form、url、accept、decline 和 cancel |
| `account/read`、`account/logout` | 迁移中 | 账号隔离和敏感字段过滤 |
| `account/rateLimits/read` | 待实现 | limitId、分页和更新通知 |
| `account/login/start`、`cancel` | 待实现 | 浏览器、设备码和超时 |
| `daemon/start`、`daemon/status`、`daemon/stop` | 迁移中 | daemon 生命周期已有，Web 静态宿主、一次性 token 和 Origin allowlist 已接入 |

## 事件一致性要求

事件必须携带可关联的 `threadId`、`turnId`、`itemId` 和 sequence。断线后客户端先恢复线程，再按 cursor 补齐事件。重复事件按 ID 幂等处理，顺序冲突视为协议错误。审批请求没有最终答复前不能执行对应副作用。协议 schema、示例 JSONL 和 parity 测试必须在同一提交中更新。
