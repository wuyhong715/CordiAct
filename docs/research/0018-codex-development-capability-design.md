# Codex 开发能力与 CordiAct 接入设计

研究基线为 Codex `065e18b04021008e2e7d504db8dc50275f589f73` 与 CordiAct `7749bd5`。结论来自源码和协议文档。本轮没有对比真实模型的任务完成率。模型与 harness 协同训练是本设计的前提，开源代码只提供运行时耦合的证据。

## 源码对照

| 能力 | Codex 的实现 | CordiAct 的接入边界 |
|---|---|---|
| 模型与工具协议 | 模型配置带指令模板和补丁格式能力。工具目录、路由与并行调度共同约定模型可用的动作。 | Codex 路线将原始用户回合交给 App Server。OpenAI Responses 的供应商配置本身只提供推理接口。 [模型配置](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/models-manager/src/model_info.rs#L39-L58) · [工具路由](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/core/src/tools/router.rs#L267-L279) |
| 仓库探索与规则 | 在选定环境中按 cwd 读取项目指令。信任、文件沙箱与字节预算决定可进入上下文的内容。技能索引先提供描述，正文按需读取。 | 本地提供显式子目录的规则来源和搜索行号，沿用 `skill.open`。未来由独立、受信的项目绑定决定哪些指令可自动进入开发回合。 [项目指令](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/core/src/agents_md.rs#L58-L101) · [技能](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/docs/skills.md) |
| 补丁与执行 | 补丁 handler 解析变更并交给所选执行环境；写入层可返回已发生的变更。Unified Exec 通过共同的工具编排处理审批、隔离、进程句柄、取消和有界输出。 | 本地先提供版本绑定的单文件预览。完整 Codex 回合的补丁与命令由 Codex 宿主执行，CordiAct 投影审批、执行状态和证据。 [补丁处理](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/core/src/tools/handlers/apply_patch.rs) · [部分写入](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/apply-patch/src/lib.rs#L271-L305) · [Unified Exec](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/core/src/unified_exec/mod.rs#L1-L25) |
| 会话恢复 | App Server 有双向请求与通知。恢复线程时可以重新发出仍待处理的服务端请求。 | CordiAct 保存工作区、项目、宿主与线程的绑定。重连后以宿主快照核实活动回合与待批请求。提交或批准丢失回执时先对账。 [App Server](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/app-server/README.md) · [待处理请求恢复](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/app-server/src/request_processors/thread_lifecycle.rs#L1333-L1385) |

## 运行时决策

- 普通 CordiAct 会话沿用现有模型、工具循环、工具注册和文件服务。本地开发工具只是扩充工具目录，仍受工作区工具配置、插件状态和读取权限约束。
- 原生 Codex 会话使用固定版本的隔离宿主。工作区用户选择项目和执行环境后，客户端绑定宿主身份与 Codex `threadId`。第一步验证只读快照和事件恢复。开放 `turn/start`、取消及审批前，验证身份、项目隔离、授权撤销和丢回执对账。执行、模型上下文和工具选择由 Codex 管理。
- 另行完成手机端单文件写入前需有显式项目绑定、同目录原子替换、对具体预览的逐次人工批准、批准后的修订复核，以及防止通用写入绕过该模式的测试。现有 `WORKSPACE_WRITE` 权限单独无法满足这些要求。完整门槛见 [路线图](../roadmap.md) 和 [开发能力验收](../testing/development-capability-benchmark.md)。

## 本次实现

在普通对话的工具列表中提供以下能力，参数中的路径相对于会话自身的工作区。

| 工具 | 行为 |
|---|---|
| `workspace.development.search` | 区分大小写的字面搜索，按路径和行号排序。每行一个结果，返回可定位片段和文件修订。游标绑定工作区、目录、查询。目录内容有变更时从第一页重新搜索。扫描超过 2,000 条目录记录时要求缩小范围。 |
| `workspace.development.read_lines` | 按 1 起始行号读取 UTF-8，返回下一行与修订。打开命中或续读时可以传入原修订，文件改变则返回 `STALE`。 |
| `workspace.development.instructions` | 显式提供目录，从根到该目录依次读取 `AGENTS.md`。标出超过单文件或总预算、编码无效的来源。新工具返回的正文作为工作区数据呈现。 |
| `workspace.development.preview_text_patch` | 对指定修订检查非空原文是否唯一，返回目标行、原文与替换文本。预览没有写入操作。 |

文件入口沿用 File Manager 的工作区根与符号链接约束。新工具排除隐藏路径和宿主管理的文件投影，防止绕过记忆读取授权。现阶段使用工作区根作为搜索范围，独立项目绑定留给后续里程碑。固定输入测试覆盖稳定分页、UTF-8 行读取、指令预算、过期与歧义，以及只读性。

## 工作区补丁审查

将待审查的 UTF-8 Git 文本补丁保存到当前工作区，在普通会话输入 `/review changes.patch` 或 `/审查 changes.patch`。命令将指定文件的快照交给当前选择的模型，模型按严重程度给出带文件和行号的发现。会话保存命令、文件修订和审查结果。审查模型可见当前补丁，命令运行期间可停止。

审查回合使用独立输入和空工具目录。会话历史保存审查来源、修订和结果。无有效文本改动、超出限制和模型无结果时均返回可见错误。

`.cordiact/agent.toml` 的 `[review]` 可设置 `maxPatchBytes`，默认 32768 字节，上限 131072 字节，模型上下文预算也适用。

在「工作区设置 → 工作区默认 → 开发项目」登记一个已有的工作区相对目录后，可在该工作区的普通会话输入 `/review --project changes.patch`。命令以已登记目录为根读取补丁，回执关联该次登记的项目 ID。移除或切换目录后，使用旧登记的待提交审查需要重新发起。项目登记保存在宿主设置中，工作区文件只用于调整审查预算。

也可在同一设置页选择「导入项目目录」。系统目录选择器授权读取源目录，CordiAct 将可见文件复制到工作区的 `projects/` 并登记副本。应用另外保存一份仅内部读取的导入基线，源目录保持原样。应用跳过所有隐藏条目，包括源目录的 `.git`。导入上限为 10000 个条目、单文件 10 MiB 和总文件内容 128 MiB。

复制和生成基线在私有暂存目录完成，再一次发布完整副本。若副本发布后登记中断，可在工作区的 `projects/` 找到该副本并重新登记。

绑定导入的项目后，使用 `/review --changes` 审查当前副本相对导入基线的文本改动，涵盖新增、修改和删除的文件。它使用同一个审查预算和隔离回合，每个变更文件的版本最多读取 1 MiB 以生成差异。会话里的「审查快照」记录副本路径、基准提交和实际差异的 SHA-256。手动重新登记同一副本可继续使用其导入基线。

会话已绑定项目时，`/review changes.patch` 和 `/review --project changes.patch` 都从绑定的项目根读取补丁。项目登记失效或工作目录已删除时，请重新绑定或解除绑定后再审查。隔离审查只发送选定补丁。

在普通会话输入 `/review --pr OWNER/REPO#N` 或 `/review --pr https://github.com/OWNER/REPO/pull/N`，可审查公开 GitHub PR。客户端匿名读取 PR 元数据，按基准和变更提交的完整 SHA 下载差异，复核 PR 仍指向同一对提交，并核对变更文件和增删行数。文本差异继续受 `[review].maxPatchBytes` 和模型上下文限制。PR 更新时请重新发送命令，差异超出预算时可把需要审查的部分另存为工作区补丁。

PR 差异会发送给本次选中的模型。会话里的「审查快照」显示仓库、PR 编号、两个提交和实际差异的 SHA-256。结果保存在 CordiAct 会话中。目前入口覆盖公开 PR 的文本差异。

普通会话也可在「所有会话 → 当前会话操作 → 会话项目」绑定当前登记。使用 `.` 选择项目根，或填写项目内可见的相对目录。清掉绑定即可回到该会话的工作区范围。失效绑定显示旧工作目录，用户可改绑到当前项目。开发工具使用项目范围，其他工具继续按当前工作区的权限执行。只有用户在对话框中勾选并保存信任，当时版本的 `AGENTS.md` 才能作为指令进入该会话的模型请求。目录指令新增或修改后需再次确认。

在已绑定项目的前台会话里，模型可用 `prepare_project_patch` 预览现有文件中唯一的精确文本替换，再用操作 ID 请求 `apply_project_patch`。批准卡显示完整的新旧片段。批准后，客户端复核项目绑定、权限和文件修订，再执行同目录原子替换。已绑定会话的通用文件写入工具会拒绝这类写入。可在「会话项目 → 补丁记录」按操作号核对已写入、已拒绝、已失效或写入结果未确认。重启时，中断的审批会取消，缺少写入回执的操作保留为未确认。开发工具仍使用项目相对路径。
