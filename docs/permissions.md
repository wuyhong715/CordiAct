# 权限、命令沙盒与独立审批模型

[返回首页](../README.md) · [运行环境](alpha.md) · [团队与记忆](memory-and-teams.md) · [插件接口](../packages/sdk/README.md)

在工作台点输入框左下角的盾牌，或在终端和工作台按 **F6**。新会话默认只读。当前控制端可以在任务结束后切换权限。终端用方向键或数字选择，按回车应用。打开权限页会保留草稿。

[![工作台的权限与沙盒面板](images/permissions.png)](images/permissions.png)

[深色权限页](images/permissions-dark.png) · [配置独立审批模型](images/reviewer.png)

## 选择权限

| 档位 | 交互命令 | 项目写入和普通命令 | 本机命令 |
| --- | --- | --- | --- |
| 只读计划 | `/plan` 或 `/permissions read-only` | 禁止写入和运行程序 | 禁止 |
| 逐项确认 | `/code` 或 `/permissions manual` | 每次由你批准，命令在断网沙盒内运行 | 每次由你批准 |
| 工作区自动 | `/permissions workspace` | 项目内自动执行，命令在断网沙盒内运行 | 每次由你批准 |
| 模型审批 | `/permissions review` | 独立模型逐项审查，低风险可放行，命令仍在断网沙盒内运行 | 每次由你批准 |
| 完全访问 | `/permissions full --confirm` | 自动执行，命令默认直接使用当前 Linux 用户权限 | 无需另行批准 |

所有档位保留文件工具的相对路径、版本和受保护路径校验，以及插件声明的能力上限。完全访问下的本机命令可以直接读写该用户能够访问的数据，包括项目外的文件和凭据，也能联网。只在信任项目、扩展和任务时开启。GUI 和 TUI 都有专门的确认页。切回其他档位、断开连接或接管会撤销完全访问。接管和断开还会取消该档位的在途回合。已经发生的外部操作无法撤回。

其他档位和审批模型按项目与会话保存。旧会话的 `plan` 保持只读，`code` 迁移到逐项确认。升级后先退出旧底座，再用同一构建的终端、工作台和底座。`/sandbox` 查看当前边界，`/status` 核对主模型。`F5` 和 `cordiact history --json` 可查看记录。

## 单独选择审批模型

在权限页选择「配置模型」，确认接收数据的服务商和模型 ID。API 使用底座的 `CORDIACT_API_BASE` 和 `CORDIACT_API_KEY`，ChatGPT 使用当前 SiWC 账号的套餐模型目录。无需把凭据填进模型输入框。也可以输入下列命令，把占位符换成可用的模型 ID。

```text
/reviewer api <审批模型ID>
/permissions review
/run python3 -B -m unittest
```

- 选择套餐模型用 `/reviewer chatgpt <模型ID>`。`/reviewer off` 清除审批模型，模型审批档随即转人工。改变主模型不会替换审批模型。可以明确选择同一个模型 ID，两次调用的上下文仍然分开。
- **审批可能产生额外用量。** 即使主模型处于离线模式，明确配置的在线审批模型也会在模型审批档收到审查请求。每轮包括全部队友最多 12 次，每次最多等待 30 秒。取消、超时或服务错误也可能计费。切换 API 地址或套餐账号后，须重新选择审批模型。相同 API 地址切换密钥仍属于同一路线。
- Rust 为每项申请建立新的无工具会话，仅传本次用户请求、操作 ID、边界以及文件差异或程序与参数。不会附带主模型对话、项目约定、团队消息、长期记忆、工作目录或工具目录。文件差异和命令本身仍可能包含敏感信息。明显的密钥特征、过长的内容和缺少模型能力的插件会直接转人工。启发式检查无法识别所有秘密。
- 模型要返回匹配本次 ID 的 `allow`、`ask` 或 `deny`，附风险等级和简短理由。只有 `allow` 且风险为 `low` 能放行。明确拒绝时停止该项，不再自动申请。中高风险的放行建议、请求人工判断、回复格式错误、未知字段、工具调用、服务异常、超时和额度耗尽均转人工。无批准则不执行。
- 人工票据只用一次，五分钟后失效。接管会更换票据，丢弃未完成的模型审批。接管后的同一轮后续自动授权也改由新控制端确认。操作、审批来源、理由、编号和执行结果可以在记录中交叉核对。审批记录不重复保存原请求和差异，普通会话消息与工具回执仍按[存储说明](alpha.md#模型与数据)保存在本机。
- `/team auto` 的独立审批使用用户提交的原始团队目标。手动任务板的 `/team run` 在模型审批档直接转人工，防止把自动分工的文字当成用户授权。只读队友始终只读。长期记忆的自动生成仍由独立开关控制，默认关闭，开启后无需逐条批准。

CordiAct 参考 [Codex 的沙盒与审批设计](https://developers.openai.com/codex/agent-approvals-security/) 和 [独立复核机制](https://openai.com/safety-alignment/auto-review/)，使用自研策略和你选定的可用模型。模型可能误判，文件和命令边界由 Rust 与操作系统强制执行。

## 命令的实际范围

| 命令 | 行为 |
| --- | --- |
| `/run 命令` | 调用 `/bin/sh -c`，遵守当前档位 |
| `/run --read-only 命令` | 用只读项目副本执行，临时目录可写，不回写项目 |
| `/run --workspace 命令` | 强制使用断网的项目副本，成功后复核并回写合规文本 |
| `/run --host 命令` | 单次申请直接在真实项目中运行，有本机文件和网络权限。无需切换整个会话 |

只读计划禁止所有命令，包括带 `--read-only` 的命令。完全访问仍可显式指定较窄的范围。沙盒失败不会自动重试、申请更高权限或改用本机执行。需要真实 Git 元数据、用户安装的工具链、依赖目录、网络或二进制输出时，先评估单次本机访问的风险。只有本机命令使用[开发工具路径](alpha.md#在审批后使用开发工具)。

### 环境和文件回写

1. 每次命令先建立私有副本，再请求授权。按目录描述符读取独立普通文件，跳过符号链接、硬链接、受保护路径、状态目录和跨设备目录。`.git`、`.env`、`.ssh`、`.codex`、`.cordiact` 等不进入副本。`.agents` 中的项目技能可以读取，禁止通过文件工具或命令回写修改。`node_modules`、`target`、`.venv`、`.gradle`、`build`、`dist`、`__pycache__` 和常见 Python 工具缓存视为临时目录，不复制也不回写。
2. 沙盒仅开放必要的系统程序、运行库及数据、临时目录和项目副本。`PATH=/usr/bin:/bin`。`HOME` 和 `TMPDIR` 指向随本次命令清理的临时目录。命令通过 seccomp 系统调用白名单运行，子进程继承相同约束。不能创建网络和 Unix 套接字。主模型、独立审批模型、登录服务和已信任的 MCP 服务有各自的传输边界。
3. 每次扫描最多 16,384 项、96 MiB，单文件最多 8 MiB。命令限时 120 秒，标准输出和错误各显示前 64 KiB。取消、超时、非零退出、只读副本都不会回写。命令成功后最多回写 64 个 UTF-8 文本文件、总计 2 MiB，单文件不超过 512 KiB，单个差异不超过 128 KiB。新文件权限为 0600，已有文件保留原有权限。不回写删除、重命名、空目录、权限变更或二进制文件。
4. 回写前先检查整批候选文件，再逐文件检查原内容、版本和身份并提交。检测到冲突会停止。多个文件的提交不具有整体原子性，提交中途出错时请核对已写入的内容。`/changes` 与 `/restore` 只覆盖受控文件工具，命令修改需要自行核对。

### 内核与故障诊断

运行 `cordiact doctor`，另用 `cordiact -C . permissions --json` 查看当前底座的后端、自检状态和实际策略。优先使用 Linux [Landlock](https://docs.kernel.org/userspace-api/landlock.html) ABI 3 及以上和 [seccomp](https://docs.kernel.org/userspace-api/seccomp_filter.html)。内核缺少完整文件截断限制时，底座会先试验系统提供的 [Bubblewrap](https://github.com/containers/bubblewrap) 和同一套 seccomp 规则。Debian 12 等较旧的内核可安装 `bubblewrap`，要求 `/usr/bin/bwrap` 可用并允许创建用户命名空间。不要为了运行命令关闭系统安全策略。

启动底座前可将 `CORDIACT_SANDBOX_BACKEND` 设为 `auto`、`landlock` 或 `bubblewrap`。指定单个后端时只检测该后端。可写副本、只读副本和边界检查均通过才允许沙盒命令。后端不可用仍可使用文件工具。沙盒限制文件内容读写、执行和套接字创建，无法隐藏全部文件元数据或保证资源完全隔离。它也不隔离明确受信任的扩展、MCP 服务和本机命令。

`/mcp --trust` 和 `/cordihost --trust` 仍要求显式信任可执行程序，调用已连接的工具始终单独人工确认。CordiHost 手机侧的目录授权、分享、打开和浏览器确认保持原有流程。

## 终端脚本

```sh
cordiact -C . permissions --json
cordiact -C . permissions workspace
cordiact -C . ask '/run --read-only python3 -B -m unittest'
cordiact -C . permissions read-only
```

`cordiact reviewer` 查看设置，`cordiact reviewer api <模型ID>` 设置，`cordiact reviewer off` 清除。非交互 `ask` 遇到人工审批时拒绝该项并以失败状态退出。直接提交 `/run` 时，缺少成功回执、程序非零退出或回写失败也会得到非零退出码。确需一次完全访问时，`ask` 需要同时传入 `--full-access` 和 `--confirm`，任务结束断开后自动失效。不能用 `cordiact permissions full` 持久开启完全访问。
