# 在编辑器中使用 CordiAct

编辑器进程直接启动 `cordiact app-server --listen stdio://`。只使用本地管道，一行一个 UTF-8 JSON 对象，单帧输入上限 64 MiB。stdout 保留给协议，诊断信息在 stderr。客户端有权设定工作目录、模型及沙盒，并可代用户批准操作。请只从可信客户端启动。

## 一次对话

先发送 `initialize`，收到同一个 `id` 的 `result` 后发送 `initialized` 通知。请求不需要 `jsonrpc` 字段。若要忽略某类通知，可在 `capabilities.optOutNotificationMethods` 中给出方法名。

```jsonl
{"id":1,"method":"initialize","params":{"clientInfo":{"name":"editor","version":"1.0"},"capabilities":{"experimentalApi":false}}}
{"method":"initialized","params":{}}
{"id":2,"method":"thread/start","params":{"sandbox":"read-only","approvalPolicy":"on-request"}}
```

从第二个响应的 `result.thread.id` 取得线程 ID，替换下文的 `THREAD_ID`。如果需要调整工作目录，请在 `thread/start` 中传入绝对路径 `cwd`。

```jsonl
{"id":3,"method":"turn/start","params":{"threadId":"THREAD_ID","input":[{"type":"text","text":"这个项目怎么运行测试？","text_elements":[]}]}}
```

按 `threadId`、`turnId` 和 `itemId` 关联事件。将 `item/agentMessage/delta` 的文本增量显示在对应消息中，收到 `item/completed` 时用完整内容校准。在 `turn/completed` 中检查 `turn.status`。如需所有条目，可请求 `thread/read` 并设置 `includeTurns: true`。

模型返回公开摘要时，`item/reasoning/summaryPartAdded` 开启一段，`item/reasoning/summaryTextDelta` 的 `delta` 追加到对应 `summaryIndex`。完成时以 `item/completed` 的 `summary` 数组为准。部分服务只提供最终摘要。客户端不会收到原始推理内容或加密字段。

如果服务发来同时含 `method` 和 `id` 的请求，客户端需按同一个 `id` 回复。命令和文件修改分别使用 `item/commandExecution/requestApproval`、`item/fileChange/requestApproval`。展示命令、工作目录和原因。修改文件时，从相同条目的 `item/started` 取得路径及改动，用户确认后才返回 `accept`。下面是拒绝示例。

```jsonl
{"id":"server-1","result":{"decision":"decline"}}
```

启动线程时可用 `permissions` 选择命名档案。它与 `sandbox` 互斥。启用 `request_permissions_tool` 后，`item/permissions/requestApproval` 请求里的 `permissions.fileSystem` 包含读写路径。回复的 `permissions` 只应包含用户批准的子集，`scope` 取 `turn` 或 `session`。空权限对象代表拒绝。授权不会写入恢复日志。

在空闲线程的 `turn/start` 中传入 `sandboxPolicy`、`approvalPolicy` 或 `approvalsReviewer`，变更对本次和后续回合生效。支持 `readOnly`、`workspaceWrite` 和 `dangerFullAccess`，拒绝外部沙盒与不支持的审批策略。也可以用 `permissions` 选择命名档案，与 `sandboxPolicy` 互斥。已加载线程的 `thread/resume` 可携带 `permissions` 或 `sandbox`。客户端负责在变更前确认用户意图。生效时会收回原有授权、关闭后台进程与子代理。选项非法时整组变更失败，原有权限继续生效。

设置 `approvalsReviewer: "auto_review"` 后，独立审核通过 `item/autoApprovalReview/started` 和 `item/autoApprovalReview/completed` 通知进度，使用 `reviewId` 配对。它们是通知，无需应答。`targetItemId` 对应被审核的动作。

规划问题使用 `item/tool/requestUserInput`，MCP 调用审批使用 `mcpServer/elicitation/request`。结束时关闭输入管道。未处理的审批会被中止。运行中的回合可以用 `turn/interrupt` 中断。

## 从指定回合分叉

`thread/fork` 以 `threadId` 为来源创建独立的会话。默认复制当前历史。来源正在运行时，副本中尚未结束的回合标记为中断，来源继续运行。要精确选择位置，可使用以下两种方式之一。

- `lastTurnId` 保留所选回合及之前的历史。正在运行的回合不可选。
- `beforeTurnId` 排除所选回合及之后的历史，需要 `experimentalApi`。

```jsonl
{"id":10,"method":"thread/fork","params":{"threadId":"THREAD_ID","lastTurnId":"TURN_ID","excludeTurns":true}}
```

`excludeTurns: true` 仅省略响应中的回合列表，模型仍会收到所选范围的上下文。临时分叉须设置这个选项。通过 `thread/turns/list` 读取新线程的回合。分叉不会还原文件，也不转移来源会话的临时授权或后台进程。

## 独立审核工具调用

启用 `experimentalApi` 后，向已加载的空闲线程发送 `thread/guardianReview`。传入明文、已完成的 `toolCall`。支持 `exec_command`、自定义 `apply_patch`、已启用的 `request_permissions` 及目录中的 MCP 工具。受限环境、命令策略、工具是否可用和参数都在采样前检查。

```jsonl
{"id":8,"method":"thread/guardianReview","params":{"threadId":"THREAD_ID","toolCall":{"type":"function_call","name":"exec_command","arguments":"{\"cmd\":\"pwd\"}","call_id":"inspect-1","status":"completed"}}}
```

响应的 `callId` 对应原调用。读取 `assessment.outcome`（`allow` 或 `deny`）、`riskLevel`、`userAuthorization` 和 `rationale`。评估可以调用只读检查工具，并会产生独立模型用量。待评估动作不会被执行、写入主线程或获得授权。即使返回 `allow`，后续调用仍走原审批流程。客户端遇到错误应停止该操作。审核进行时允许操作其他线程，关闭本线程会取消审核。

临时根线程可使用 `thread/inject_items` 提供子任务记录，在审核请求中附带 `rootEvidence`。其中 `messages` 按记录顺序给出 `role` 为 `user` 或 `assistant` 的 `text`，同时传入布尔值 `missingUserInstructions` 和 `missingAssistantContext`。必须包含非空用户消息。证据最多 1,024 条、128 KiB。确认响应的 `usedRootEvidence` 为真。证据仅用于当前评估。

## 查询功能开关

`experimentalFeature/list` 返回本版本已实现的功能目录。按原版顺序排列，包含阶段、默认值及配置值。可传入已加载的 `threadId`，重新读取用户配置后叠加该线程的启动参数。查询不会重启会话或让已运行的工具获得新权限。隔离动态工具线程的开关全部显示为关闭。

```json
{"id":19,"method":"experimentalFeature/list","params":{"names":["memories","goals","multi_agent_v2"],"limit":2,"compact":true}}
```

先按 `names` 过滤再分页，未知名称会被忽略。以响应中的 `nextCursor` 作为下次请求的 `cursor`。紧凑模式将记录放在 `states` 中，每条包含名称、阶段、当前值和默认值。普通模式返回 `data`。修改用户设置时可使用带版本检查的 `config/value/write`。未提供面向托管功能的进程级 `experimentalFeature/enablement/set`。

## 选择执行环境

启用 `capabilities.experimentalApi` 后，可在 `thread/start`、`turn/start` 和空闲线程的 `thread/settings/update` 请求中使用 `environments`。支持空数组或单个 `local` 环境。`cwd` 要与线程目录一致，目录变更需新建线程。环境内指定的 `runtimeWorkspaceRoots` 优先，省略时使用该目录。模型和客户端仍须遵守沙盒和审批策略。

```jsonl
{"id":4,"method":"thread/settings/update","params":{"threadId":"THREAD_ID","environments":[]}}
{"id":5,"method":"thread/settings/update","params":{"threadId":"THREAD_ID","environments":[{"environmentId":"local","cwd":"/home/me/project"}],"model":"gpt-5.5","effort":"high"}}
```

空数组关闭执行环境。命令、进程输入、补丁和本机图片工具仍可出现在目录中，调用时直接返回未选择环境。上下文省略工作目录、文件系统、项目指令和项目技能，用户级指令仍然生效。`instructionSources` 列出实际选中的指令文件。已保存会话重新打开时保留关闭状态。在 `turn/start` 中重新指定 `cwd` 或工作区目录会选择本机环境。仅清空 `runtimeWorkspaceRoots` 保留本机工具。

已加载的会话历史、用户配置的 MCP 服务和客户端动态工具仍可包含外部信息。需要全新临时会话且只允许客户端工具时请使用 `isolatedDynamicTools`。

`thread/settings/update` 还可更新 `model`、`effort`、`summary`、`serviceTier`、协作模式和权限。当前实现要求没有活动回合，拒绝并发更改。生效后使用 `thread/settings/updated` 读取设置快照。

## 用户直接运行的命令

**仅限可信客户端。** `thread/shellCommand` 代表用户亲自发起的本机操作，在模型沙盒外运行。即使线程使用只读档位或 `approvalPolicy: "never"`，服务也不会再请求模型审批或弹出确认。编辑器应先展示命令与工作目录，向用户说明权限和数据去向并取得明确同意。不要把这个方法映射成模型工具，也不要自动执行模型、项目文件或插件返回的字符串。

```json
{"id":20,"method":"thread/shellCommand","params":{"threadId":"THREAD_ID","command":"git status --short","timeoutMs":10000}}
```

成功接收时返回 `{}`。空闲时启动一个独立回合，无需模型调用。活动的模型回合接收命令后，复用原 `turnId`，命令完成后将结果交给后续采样。通过 `item/started` 与 `item/completed` 中的 `commandExecution` 识别 `source: "userShell"`，按 `itemId` 合并 `item/commandExecution/outputDelta` 的 UTF-8 文本。请以完成事件中的状态和退出码判断执行结果。可用 `turn/interrupt` 中断整个回合。默认超时一小时，单条命令最多收集 1 MiB 输出，活动回合最多同时执行 8 条。隔离线程和未选择本地环境的线程拒绝此方法。

命令和结果会记入对话，后续模型请求可见。恢复和分叉只读取历史，不重放执行。需要命令与对话隔离时使用 `command/exec`，自行设置并核对沙盒策略。

## 子代理线程

`thread/loaded/list` 包含本次连接中仍存活的子线程。用 `thread/read`、`thread/turns/list` 或 `thread/items/list` 读取子线程。子回合的 `threadId` 指向子线程，`turn.rootTurnId` 关联主回合。编辑器要按线程和回合 ID 分发通知，子任务先完成不代表主任务完成。

- v1 的 `thread/list` 可传 `sourceKinds: ["subAgentThreadSpawn"]`。空闲子线程接受纯文本 `turn/start`，运行中接受 `turn/steer` 和 `turn/interrupt`。子线程继承主线程基础权限，不能在子线程启动请求中更改。
- v2 在父回合产生 `subAgentActivity`，用其中的 `agentThreadId` 定位子线程。`canAcceptDirectInput` 为 `false`，直接发起回合会收到 `-32600`。子任务的协作包不会作为普通用户消息回放。
- 当前子线程只驻留在主线程内存中。主线程关闭、回退或切换权限时一并回收。主线程历史里的工具活动可回放。

## 后台终端

开启 `experimentalApi` 后可在回合进行中或完成后管理指定 `threadId` 的后台终端。`thread/backgroundTerminals/list` 按数字编号递增返回 `data`，支持 `limit` 与 `cursor`。取下一页时原样传入 `nextCursor`。列表中的 `itemId` 指向命令事件，`processId` 与模型看到的终端编号相同。列表只包含仍在运行的命令，查询不会消费输出。

`thread/backgroundTerminals/terminate` 接受字符串 `processId`，返回 `terminated`。重复停止或传入其他会话的编号会得到 `false`。`thread/backgroundTerminals/clean` 清理本线程全部终端。它们不操作独立的 `command/exec` 实例或子代理终端。

## 文件差异

`item/started` 的 `fileChange` 展示提议的改动。应用补丁后，`item/completed` 按文件报告状态与改动。编辑器可用 `turn/diff/updated` 接收当前回合的完整统一差异，按 `threadId` 和 `turnId` **替换**上一次显示的文本。收到空字符串时清除预览。成功回合结束前可能再次收到最后一份非空差异。

这一视图只跟踪补丁程序实际完成的文本编辑。普通命令、用户和其他工具直接写入的文件不自动计入。内容来源是沙盒内的应用结果，含有文件原文，编辑器应当按工作区内容保护。会话日志里的回放条目只保留改动路径、类型和状态，文件预览内容不另行保存。单次改动报告超过 8 MiB、回合中跟踪的文本或差异超过 16 MiB、或无法确认完整结果时停止显示本回合的汇总，避免显示错误结果。中断后请检查工作区状态。

## 账号与登录

`account/read` 返回当前账号和 `requiresOpenaiAuth`。自定义提供方的 `account` 和 `userId` 均为空。ChatGPT 账号支持 `refreshToken: true`。任何客户端都不应记录认证参数、回调链接或设备码。

使用 `account/rateLimits/read` 单独查询额度。省略 `threadId` 时按服务启动配置选择提供方，传入时须是已加载的线程。查询不产生模型回合。

```json
{"id":21,"method":"account/rateLimits/read","params":{"threadId":"THREAD_ID","excludeResetCreditDetails":true}}
```

主额度在 `rateLimits`，全部额度在 `rateLimitsByLimitId`，各时间窗口的 `usedPercent` 表示已经使用的整数百分比。服务可能只提供月度 `individualLimit`。模型流也会发送 `account/rateLimits/updated` 通知，每次只包含一个 `rateLimits` 快照。按 `limitId` 区分，字段可能为空。支持通过初始化选项关闭通知，独立查询仍然可用。

ChatGPT 后端可提供重置积分数量，暂不查询逐条积分、兑换积分或启用 Luna Reserve。自定义提供方需要同源的 `usage_url`，缺少配置时返回 `-32600` 和 `data.reason: "usageUnavailable"`。仅有 OpenAI API Key 时不查询 ChatGPT 账户。请勿把返回的账户信息写入模型历史。

- 用 `account/login/start` 传入 `type: "chatgpt"`，客户端在浏览器中打开返回的 `authUrl`。无浏览器环境可用 `type: "chatgptDeviceCode"`，向用户展示返回的 `verificationUrl` 和 `userCode`。两种请求都返回 `loginId`。
- 用 `account/login/cancel` 携带 `loginId` 取消。客户端断开连接同样会终止待处理登录。最多等待十分钟。
- `type: "apiKey"` 需要随请求传入 `apiKey`。成功后 `account/login/completed` 的 `loginId` 为空。收到 `account/updated` 后可重新查询状态。退出使用 `account/logout`。环境变量提供的密钥须在启动进程的环境里移除。

为防止跨账号复用连接、审批和记忆，启动登录或退出会关闭已加载的 OpenAI 线程，发送 `thread/closed`。已持久化的线程可以重新打开。临时线程请先保存所需内容。自定义提供方的线程继续运行。尚未提供外部令牌注入、企业身份与多账号工作区路由。

## 编辑配置

读取 `config/read` 时，传入 `includeLayers: true` 可同时获取用户配置和本次会话的命令行覆盖。每层的 `version` 使用上游 `version_for_toml` 计算。只需要当前值时可用 `excludeOrigins: true`。服务只加载 CordiAct 私有目录中的用户文件和启动参数。`cwd` 不会引入仓库内的配置。模型服务的认证头、MCP 的命令和环境变量等不作为编辑器配置返回。当前没有企业托管的要求层。

保存单项用 `config/value/write`，传入 `keyPath`、`value`、`mergeStrategy` 和上次读取的用户层 `expectedVersion`。合并方式支持 `replace` 和 `upsert`，`null` 删除对应键。批量保存用 `config/batchWrite` 的 `edits` 数组。只允许写入用户配置，整批校验成功后一次替换文件。出现 `configVersionConflict` 必须重新读取并合并修改。返回 `okOverridden` 时，`overriddenMetadata` 给出覆盖来源和生效值。

默认在新线程使用新配置。批量写入时 `reloadUserConfig: true` 会刷新已有线程的技能、压缩提示词、审查模型和项目指令文件选项。账号、模型服务、信任和权限的修改请在新会话使用，服务级账号状态在重启编辑器服务后更新。

## 补充模型历史

调用 `thread/inject_items` 为已加载的空闲线程补充历史。请求成功后可开始新回合或进行独立审核。支持明文的用户、开发者和助手消息、代理消息、函数及自定义工具调用、输出和内嵌图片。工具调用只作为历史内容保留。客户端应先核对来源，禁止将不可信文本提升为开发者指令。含远程图片、工具声明、配置更新、加密字段或其他暂不支持内容的批次会整体拒绝。

```jsonl
{"id":7,"method":"thread/inject_items","params":{"threadId":"THREAD_ID","items":[{"item":{"type":"message","role":"user","content":[{"type":"input_text","text":"请保留原始文件。"}]},"retention":"always"}]}}
```

直接传 Responses 条目或用 `item` 和 `retention` 包装。默认 `default` 采用普通历史规则。需要明确保留时使用下表的值。带保留策略的工具调用和回执必须在同批请求里相邻、调用在前，并使用相同策略。原始条目的保留控制不负责清除模型摘要中已提及的信息。

| 策略 | 压缩后保留原文 | 新建子代理继承 |
|---|---|---|
| `always` | 是 | 是 |
| `alwaysInThread` | 是 | 否 |
| `alwaysInChildren` | 按普通历史规则处理 | 仍在上下文中时继承 |

## 规划和方案交接

规划模式下，模型用独占一行的 `<proposed_plan>` 和 `</proposed_plan>` 标记方案。编辑器会收到类型为 `plan` 的条目，按 `item/plan/delta` 流式展示。最终以 `item/completed` 的 `text` 为准，可能只保留最后一版。普通文本仍走消息事件。任务清单的 `turn/plan/updated` 是另一类通知。

客户端可在用户批准后将方案交给一个空闲的执行线程。声明 `experimentalApi`，对目标线程调用 `thread/prepareApprovedPlan`，传入完整的 `markdown`，可选 `attachmentPath` 必须是绝对路径。方法会返回 `prompt`。编辑器再用这一文本调用 `turn/start` 才会开始执行。

```jsonl
{"id":6,"method":"thread/prepareApprovedPlan","params":{"threadId":"THREAD_ID","markdown":"# 更新文档\n核对示例。","attachmentPath":"/home/me/project/plan.md"}}
```

在当前沙盒中能读取普通文件且内容逐字节一致时，提示中包含文件路径。校验只反映准备时的状态。请在发送前保持附件不变。无环境、符号链接、内容不符、缺失或不可读时使用请求中的正文，保留 UTF-8 字符边界，按当前模型预算分片存入会话。过长时拒绝整个请求，不截断方案。每次正文回退都会追加上下文，避免重复提交。

`turn/start`、`turn/steer` 的文本总量以及方案正文分别限制为 1,048,576 个 Unicode 标量。超限返回 `-32602` 和 `data.input_error_code: "input_too_large"`。方案回退还有独立的上下文上限，最多约 10,000 token。

## MCP 请求

使用 `mcpServerStatus/list` 查询本地配置的服务。带 `threadId` 时复用会话连接，接受 `serverName`、`cursor`、`limit` 和 `connectorId`。使用 `detail: "toolsAndAuthOnly"` 可以跳过资源列表。连接建立时会发送 `mcpServer/startupStatus/updated`，包括服务名和启动状态。用户配置的服务没有单独的 `environmentId`。HTTP 服务只公开来源地址，`httpUrl` 为空。查询目录可能启动受信任配置里的程序，启动前请核实用户设置。

`mcpServer/resource/read` 接收 `server`、`uri`，也可附带 `threadId`。暂不支持托管应用的账户路由。使用 `mcpServer/tool/call` 时必须传入已加载的 `threadId`、`server`、`tool` 和对象形式的 `arguments`。此入口供受信任客户端执行用户明确发起的操作，遵守配置里的工具允许和禁用名单。它不经过模型工具审批，客户端需自行确认授权。外部服务仍可发起提问，此时 `turnId` 为空。隔离动态工具的线程不会访问这些服务。

工具调用期间，外部服务可通过 `mcpServer/elicitation/request` 发起表单或网址确认。以 `threadId` 和 `turnId` 关联，确认服务名 `serverName`，按 `mode` 分别渲染 `requestedSchema` 或显示完整的 HTTPS 网址。字段标题和网址均来自外部服务。不要自动提交或打开链接。用户提交时可回复 `{"id":"server-1","result":{"action":"accept","content":{"label":"example"},"_meta":null}}`。网址确认时 `content` 传 `null`。拒绝或取消用 `decline` 或 `cancel`，不附表单数据。

输入期间线程带有 `waitingOnApproval` 标记。客户端收到对应的 `serverRequest/resolved` 后应关闭表单。必填项、类型、枚举或取值范围校验失败均视为拒绝。每个请求最多 64 个字段，输入和输出各限 64 KiB，等待最多 10 分钟。

## 客户端动态工具

编辑器在 `initialize` 声明 `capabilities.experimentalApi: true` 后，可以通过 `thread/start.dynamicTools` 对单个会话注册函数或命名空间。如下声明会把工具交给当前编辑器处理。

```json
{
  "dynamicTools": [
    {
      "type": "function",
      "name": "selected_files",
      "description": "List paths selected by the user in the editor",
      "inputSchema": {"type": "object", "properties": {}, "additionalProperties": false}
    }
  ]
}
```

调用时收到带请求 ID 的 `item/tool/call`。客户端按 `threadId`、`turnId`、`callId` 和可选的 `namespace` 分发 `tool` 和 `arguments`，以相同请求 ID 应答。文本结果示例为 `{"success":true,"contentItems":[{"type":"inputText","text":"src/main.ts"}]}`。也可返回 `structuredContent` 和 `success`，或失败时返回 `{"success":false,"errorMessage":"No selection"}`。动态工具在客户端执行，客户端负责参数校验、访问控制和用户确认。中断后应停止对应操作，已在外部系统完成的写入不会自动撤销。

命名空间包含 `type: "namespace"`、`name`、`description` 和 `tools`。其中的函数可设置 `deferLoading: true` 参与工具搜索。Code Mode 使用 `tools.命名空间__函数名`。普通持久会话会保存工具声明，恢复后由当前编辑器接收请求。子代理、自动审批、代码审查和记忆提取不会调用编辑器工具。

需要限定模型的工具范围时，在新建会话的同一请求中传入 `isolatedDynamicTools: true`、`ephemeral: true`、`environments: []`、`baseInstructions` 和 `developerInstructions`。模型只会接收指定的指令、输入和工具。没有项目环境、文件读取、命令、MCP、用户扩展、子代理、记忆和会话持久化。服务本身仍使用已配置的模型提供方。Code Mode 模型保留用于分发工具的隔离解释器。示例与错误处理见 [动态工具测试](../tests/dynamic_tools.py)。

## 已覆盖范围

| 功能 | 方法 |
|---|---|
| MCP 目录与调用 | `mcpServerStatus/list`、`mcpServer/startupStatus/updated`、`mcpServer/tool/call`、`mcpServer/resource/read` |
| MCP 提问 | `mcpServer/elicitation/request` 的 `form` 与 `url` |
| 动态工具 | `thread/start.dynamicTools`、`thread/start.isolatedDynamicTools`、`item/tool/call` |
| 功能开关 | `experimentalFeature/list`，支持会话配置、筛选和紧凑分页 |
| 本地配置 | `config/read`、`configRequirements/read`、`config/value/write`、`config/batchWrite` |
| 文件搜索 | `fuzzyFileSearch`，实验接口 `fuzzyFileSearch/sessionStart`、`sessionUpdate`、`sessionStop` |
| 独立审核 | 实验接口 `thread/guardianReview`，支持临时线程的 `rootEvidence` |
| 权限 | `permissionProfile/list`、`item/permissions/requestApproval` |
| 上下文 | `thread/inject_items`，支持明文条目与保留策略 |
| 方案交接 | 实验接口 `thread/prepareApprovedPlan`，`item/plan/delta` 与 `plan` 条目 |
| 协作模式 | 实验接口 `collaborationMode/list`，`turn/start` 与 `thread/settings/update` 的 `collaborationMode` |
| 初始化和目录 | `initialize`、`initialized`、`model/list`、`skills/list`、`skills/config/write`、`skills/changed` |
| 额度 | `account/rateLimits/read`、`account/rateLimits/updated`（通知） |
| 账号 | `account/read`、`account/login/start`、`account/login/cancel`、`account/logout` |
| 后台终端 | `thread/backgroundTerminals/list`、`thread/backgroundTerminals/terminate`、`thread/backgroundTerminals/clean`（实验） |
| 用户命令 | `thread/shellCommand`，客户端须确认沙盒外执行 |
| 独立命令 | `command/exec`、`command/exec/write`、`command/exec/resize`、`command/exec/terminate` |
| 会话 | `thread/start`、`thread/list`、`thread/loaded/list`、`thread/read`、`thread/turns/list`、`thread/resume`、`thread/fork`、`thread/unsubscribe` |
| 恢复事件流 | 实验接口 `thread/events/replay`，以及 `thread/resume` 的 `eventCursor` / `includeEventStream` |
| 历史与归档 | `thread/items/list`、`thread/name/set`、`thread/revert`、`thread/archive`、`thread/unarchive` |
| 生成与补充指令 | `turn/start`、`turn/steer`、`turn/interrupt`、`thread/compact/start` |
| 环境与设置 | `thread/settings/update`、`thread/settings/updated`、本地和空环境选择 |
| 文件改动 | `turn/diff/updated`、`item/fileChange/requestApproval` |
| 代码审查 | `review/start`，支持 `inline` |
| 目标 | `thread/goal/get`、`thread/goal/set`、`thread/goal/clear` |

- `fuzzyFileSearch` 使用 `query` 和 `roots` 搜索路径，返回前 50 个文件或目录，`indices` 按字素计数。相同 `cancellationToken` 会替换之前的请求。启用 `capabilities.experimentalApi` 后，客户端可以用 `sessionId` 和 `roots` 建立索引，以 `sessionId` 和 `query` 更新查询，并接收 `fuzzyFileSearch/sessionUpdated` 和 `fuzzyFileSearch/sessionCompleted`。关闭索引时传入 `sessionId`。
- 启用 `capabilities.experimentalApi` 后，`thread/start`、`thread/fork`、`thread/resume` 和 `turn/start` 可带 `runtimeWorkspaceRoots`。传入现有目录的绝对路径列表，替换当前会话的工作区目录，后续回合沿用。空数组不授予工作区写入，档案单独授权的路径及临时目录规则仍然生效。列表变更会收回旧进程和临时授权。工作目录及项目指令的信任范围保持原样。重新加载关闭的线程时请再次提供列表。
- `command/exec` 接受 `command` 字符串数组，默认 10 秒超时，stdout 和 stderr 各保留最多 1 MiB。传入唯一的 `processId` 可启用 `streamStdin`、`streamStdoutStderr` 或 `tty`。命令运行期间通过 `command/exec/outputDelta` 通知传递 Base64 字节，结束时原请求返回退出码。示例见 [tests/commands.py](../tests/commands.py)。
- `review/start` 传入 `threadId` 和 `target`，后者的 `type` 可取 `uncommittedChanges`、`baseBranch`（附 `branch`）、`commit`（附 `sha` 和可选 `title`）或 `custom`（附 `instructions`）。在原线程接收 `enteredReviewMode`、`exitedReviewMode` 和已格式化的 `agentMessage`。可通过 `turn/interrupt` 中断。审查不会自动执行修复。
- `thread/revert` 传入 `threadId` 和 `beforeTurnId`。中断正在执行的回合，将持久化历史替换成指定回合之前的内容，清空临时授权和代码单元。工作区文件保持原样。返回的 `thread.turns` 为空，使用返回的游标按降序读取保留的回合和条目。临时线程不支持回退。
- `thread/turns/list` 默认倒序，`thread/items/list` 默认正序，均支持 `limit`、`cursor`、`sortDirection`。按回合读取条目时可以提供 `turnId` 和排除指定条目的 `{"type":"item","itemId":"..."}` 游标。已归档的会话需要在 `thread/list` 指定 `archived: true` 后才会列出。
- 启用 `capabilities.experimentalApi` 后，已加载线程可以调用 `thread/events/replay`，传入 `threadId`、可选的数字 `cursor` 和 `limit`，返回 `{threadId, cursor, nextCursor, reset, events}`。每个事件含单调递增的 `sequence`、`emittedAtMs`、`method` 和不可变的 `params`。服务只在内存中保留最近 4,096 个通知，默认通知格式不会增加序列字段。事件参数可能包含会话文本，只能发送给已经通过 daemon 认证的宿主，不应写入浏览器日志或跨用户存储。`thread/resume` 传入 `eventCursor` 或 `includeEventStream: true` 时，会在恢复响应后向当前连接发送 `thread/events/replayed`，参数使用同样的页面结构。`reset: true` 表示游标早于保留窗口，客户端应以 `thread/resume` 返回的完整线程和未完成条目重建视图。daemon 重启后事件序列从零开始，旧游标同样需要按 reset 流程处理。
- `skills/list` 返回已启用和已禁用的本地技能。设置 `enabled` 和 `name` 或 `path` 中的一项，调用 `skills/config/write` 更新用户设置。收到 `skills/changed` 后刷新目录。启用会移除指定选择器的禁用项，仍可能受其他选择器约束。
- `turn/start` 接受文本、本地图片、内嵌图片和技能选择。`{"type":"skill","name":"testing","path":"/绝对路径/SKILL.md"}` 只接受目录中已启用的名称和路径组合。通用 `mention` 不会读取文件。`turn/steer` 接受文本，必须带当前 `expectedTurnId`。同一线程一次只执行一个回合，多个线程可以并行。
- 日志按 CordiAct 私有目录隔离。CLI 会话可恢复消息、公开摘要和部分工具活动，编辑器会话还保留协议条目。视图中的历史和压缩后发给模型的上下文分开存储。临时线程不会写入会话目录。
- 支持 v2 的这部分字段与事件。原版的账户工作区信息、远程 WebSocket 监听、部分订阅通知、实验性参数和批量管理接口仍未移植。变更工作目录需要创建新会话。未知请求方法返回 `-32601`。
- 可运行示例见 [tests/app_server.py](../tests/app_server.py)。测试使用同一发布版的 [协议定义](https://github.com/openai/codex/tree/rust-v0.181.0-alpha.32/codex-rs/app-server-protocol/schema) 和独立的原版进程，仅连接回环地址。
