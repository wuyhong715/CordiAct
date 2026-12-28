# CordiAct

为 CordiHost 和 Linux 开发者提供的开源编程助手。当前版本 `0.3.0-alpha.2` 正从 [OpenAI Codex 0.181.0-alpha.32](https://github.com/openai/codex/releases/tag/rust-v0.181.0-alpha.32) 移植。Apache-2.0。

Rust 底座提供官方登录、Responses 流、进程、PTY、沙盒、补丁和 MCP 连接能力。TypeScript 插件负责编程对话、模型循环、工具调度、会话和终端交互。运行时不依赖已安装的 Codex 客户端，内置的 `app-server` 接口也由 TypeScript 实现。

**这是分阶段移植的首个版本。** 先建立官方行为基线，再迁移 CordiHost 专用扩展。旧版独立工作台和自研插件保留在 [history/cordiact-alpha3](https://github.com/wuyhong715/CordiAct/tree/history/cordiact-alpha3)。已实现范围、与原版的差异和验证方法见 [移植记录](docs/PORTING.md)。架构职责、依赖边界和发布门槛见 [架构治理](docs/ARCHITECTURE_GOVERNANCE.md)。

## 安装

在 CordiHost 上请打开 Debian 来宾，按[安装与手机工具指南](docs/CORDIHOST.md)选择 ARM64 包、诊断沙盒和配置可选的 MCP 连接。

从 [Actions](https://github.com/wuyhong715/CordiAct/actions/workflows/verify.yml) 的成功运行下载 `CordiAct-linux-x86_64` 或 `CordiAct-linux-aarch64`，解压后进入包含 `install.py` 的目录。需要 glibc 2.36 或更新版本、libssl3、libatomic、Git 和 Python 3.11 以上。安装包内置 Node 与 bubblewrap。Linux 内核和宿主须允许相应的沙盒能力。

```bash
sha256sum -c SHA256SUMS
python3 install.py --check
python3 install.py
export PATH="$HOME/.local/bin:$PATH"
cordiact doctor
```

可用 `--prefix 目录` 指定安装位置，`--remove` 保留账号与会话。与旧工作台并存时建议为此版本单独指定安装目录。

## 开始对话

```bash
cordiact login
cordiact login status
cordiact -C ~/project -s workspace-write -a on-request
```

没有图形浏览器的设备可用 `cordiact login --device-auth`。API Key 可通过 `OPENAI_API_KEY` 环境变量或标准输入提供。

```bash
printf '%s' "$OPENAI_API_KEY" | cordiact login --with-api-key
cordiact exec -m gpt-5.5 "说明这个项目的测试入口"
cordiact exec -s workspace-write --json "修复失败的测试并验证"
cordiact exec resume --last "总结刚才的改动"
cordiact fork --last
cordiact review --uncommitted
```

### 试做一次代码修改

安装包中有一个小型 Python 项目，现有实现会保留空白行。以下命令把示例复制到临时目录，再启动可交互的编程任务。需先配置好模型服务。这一步会产生模型用量。

```bash
project="$(mktemp -d)"
cp ~/.local/opt/cordiact/current/examples/blank-lines/*.py "$project/"
git -C "$project" init -q
cordiact -C "$project" -s workspace-write -a on-request \
  "让 records 跳过空白行，保留其余行的空格。先加回归测试，确认失败后修复，再运行所有测试。"
```

完成后用 `/diff` 检查改动。退出并运行 `cordiact -C "$project" resume --last` 可以继续原会话。自定义安装位置时请将 `~/.local` 改为对应目录。

### 终端交互

在支持备用屏幕的终端直接运行 `cordiact`。输入 `/` 搜索命令，`/model` 选择模型，`/effort` 设置思考强度。直接运行 `cordiact resume` 或 `cordiact fork` 可按标题搜索当前目录的会话。使用 `--no-alt-screen` 保留原终端的滚动记录。

| 操作 | 快捷键 |
|---|---|
| 搜索并插入当前目录里的文件路径 | 输入 `@` 和关键词，按 Tab 或 Enter 选择 |
| 搜索技能 | 输入 `$` 和名称，按 Tab 或 Enter 选择 |
| 发送或补充正在执行的回合 | Enter |
| 将输入留到下一轮 | 运行中按 Tab |
| 换行 | Ctrl+J 或 Alt+Enter |
| 搜索输入历史、切换计划模式 | Ctrl+R、Shift+Tab |
| 展开工具输出和模型公开摘要、回看对话 | Ctrl+T、PgUp / PgDn |
| 中断当前回合、关闭弹窗 | Esc |
| 选择较早的一轮对话并重新编辑 | 空输入时连按两次 Esc |
| 退出 | 空输入时 Ctrl+D 或 `/exit` |

输入 `/usage` 查看本次会话的令牌用量。`/status` 还会显示模型、权限和服务返回的额度窗口。使用 ChatGPT 登录或配置了 `usage_url` 时，`/status` 会向对应服务刷新额度，最多等待 5 秒，不发送对话或发起模型回合。刷新失败时会注明是否使用本次会话的旧数据。

用 `/side 问题` 或 `/btw 问题` 开启临时旁聊。也可只输入命令，稍后再提问。旁聊会把主会话历史交给模型作参考，不继承子代理、目标、临时授权和后台终端。输入 `/back` 或在空输入框按 Ctrl+D 返回主会话。旁聊不写入会话日志、长期记忆或 `-o` 文件，但仍会调用模型。两个会话共用工作目录，旁聊中执行的文件修改不会自动撤销。

输入 `/recap` 可让当前模型回顾近期进展。它最多取最近 8 轮已回答的可见对话和之后尚未回答的请求，不附带工具输出、图片、项目指令或记忆。回顾在临时会话里生成，不改写原历史，也不会传给下一轮。该命令会产生单独的模型用量，全屏模式下可按 Esc 取消。需要缩短后续请求中的上下文时用 `/compact`。

用 `/copy` 选择答复、代码块或引用。复制使用终端的 OSC 52，终端需允许访问剪贴板。用 `/export` 选择剪贴板或文件，也可直接输入 `/export 讨论记录.md`。它会导出压缩前后的可见对话、方案、公开摘要和已记录的工具活动。图片用编号表示。导出可能包含代码或命令输出，请在分享前检查内容。替换同名文件需手动确认。

输入 `/init` 使用官方模板生成项目指引。模板要求先检查当前目录的 `AGENTS.md`，已有文件保持原样。文件操作和普通回合一样受沙盒与审批约束。

用 `/pwd` 查看目录，`/cd ../other project` 切换目录，`/cd` 返回主目录。已保存的对话会在目标目录创建分支，原会话仍可恢复。目标目录的信任设置独立生效，切换时不传递临时授权。请先结束后台命令和子代理任务。临时会话与已保存的命名权限档案会话不支持切换。

输入 `!git status --short` 可直接运行自己的命令。**此入口按本机用户权限在模型沙盒外执行，即使当前模型只读也一样。** 核对命令与目录后手动键入 `yes`，回车或 Esc 取消。命令和输出会进入会话，并随之后的请求发送给模型，请勿输入密钥或输出敏感信息。空闲时单独执行不调用模型。全屏模式下也可在模型工作时插入，结果会交给同一回合继续处理。模型本身的权限保持不变。

`/ps` 列出当前会话的后台命令，`/stop` 或 `/clean` 停止这些命令。这些管理操作在本地完成，无需模型参与。

使用 `/diff` 查看暂存区、未暂存修改和未跟踪文件。没有首次提交的仓库也可使用。全屏模式下用 ↑↓ 滚动、←→ 横移，PgUp 或 PgDn 翻页，n 和 p 在文件间切换，按 Esc 返回。这里只展示本地 Git 差异，内容不会加入模型对话。

文件补全遵守 Git 忽略规则，插入相对路径，不附带文件内容。按 Esc 关闭候选框，Ctrl+Z 撤销替换。

回退从选中的用户消息开始移除后续对话，保留工作区文件。回合中的插话不能单独回退。希望保留完整历史时，先使用 `/fork`。已传给模型的内容及先前生成的独立记忆不随之删除。图片需重新附加。

用 `/new [名称]` 开始新对话，`/clear [名称]` 还会清屏，在行内模式会清除终端滚动缓冲区。原会话的日志和文件改动都会保留。新对话继承模型与权限档位，重新统计用量。临时会话不能命名。`/rollout` 显示当前已保存的会话日志路径。

可用 `/rename 名称` 命名，`cordiact resume 名称` 恢复最近活动的同名会话。`/archive` 归档当前会话并开启新对话，也可以运行 `cordiact archive ID`、`cordiact sessions --archived` 和 `cordiact unarchive ID`。

审批使用独立输入框。手动键入 `yes` 仅授权本次操作，直接回车或按 Esc 拒绝。粘贴内容和普通输入历史无法确认审批。临时权限请求使用 `turn` 或 `session`，可在确认前翻页查看详情。

`cordiact models` 查看发布版内置模型目录。模型名可包含一个服务商前缀，例如 `vendor/gpt-5.5`。完全不匹配的模型使用通用指令，直接列出工具，不声明专用补丁工具。实际可用模型取决于服务和账户。`/help` 列出终端命令，`Ctrl+C` 中断当前回合。`--ephemeral` 关闭会话持久化。`--json` 逐行输出线程、回合、工具与回复事件，`-o 路径` 保存最终回复。运行模型会按所选服务的计费方式产生用量。

### 代码审查

```sh
cordiact review --uncommitted
cordiact exec review --base main --json
cordiact review --commit HEAD --title "检查配置变更"
```

也可在对话中使用 `/review`、`/review --base main`、`/review --commit HEAD` 或 `/review 重点检查边界条件`。审查有独立的模型上下文，默认使用当前模型，可在配置顶层指定 `review_model`。审查遵守当前沙盒，禁止申请额外权限。完成后，原会话可以直接根据带路径和行号的审查意见继续工作。审查期间不会向终端输出未解析的模型增量。

## 编辑器接入

`cordiact app-server --listen stdio://` 在标准输入输出上提供 Codex v2 本地接口。编辑器可新建、恢复和分叉对话，接收增量回复、计划和用量，处理命令与补丁审批。命令行和编辑器共用本项目的会话目录。同一会话只允许一个写入方。

编辑器可以为每个会话提供动态工具，例如读取当前选区。指定 `isolatedDynamicTools` 可以建立只使用指定指令和客户端工具的临时会话。动态工具由编辑器执行，需要在编辑器侧完成权限检查。

当前仅覆盖常用方法，暂不支持远程连接。启动编辑器服务等同于将当前用户的本地操作权限交给客户端，仅连接可信工具。接入示例和兼容范围见 [本地协议](docs/APP_SERVER.md)。

### Web 工作台

仓库同时提供独立的 Web 工作台。它保留 Codex 风格的会话、对话、计划和审批布局，并增加了类似 DeepSeek Harness 的插件管理页。开发时运行 `corepack pnpm --dir packages/web dev`，发布静态目录运行 `corepack pnpm web:build`。页面通过宿主注入的 `window.cordiact.request` 调用本地 app-server，不直接接触凭据或绕过 Rust 沙盒。详细的桥接契约和职责边界见 [Web 工作台说明](docs/WEB_WORKBENCH.md)。

## 配置和权限

默认数据目录为 `~/.cordiact/codex`。`CORDIACT_HOME` 可将本版本的认证、配置、技能和会话放到单独位置。旧 CordiAct 的配置、SQLite 数据和 `~/.codex` 不会自动导入。

默认沙盒为 `read-only`。`workspace-write` 允许工作区和临时目录写入，同时限制网络与受保护的项目元数据。非交互会话拒绝需要人工决定的操作。`danger-full-access` 会关闭沙盒，仅限明确接受风险的环境。遇到宿主不支持沙盒时，使用 `doctor` 检查，程序不会自动切换到完全访问。

在 `$CORDIACT_HOME/config.toml` 中可指定模型和项目指令的信任范围。下面的本地服务示例要求服务实现 Responses SSE 接口。

```toml
model = "gpt-5.5"
model_provider = "local"
sandbox_mode = "workspace-write"
approval_policy = "on-request"

[model_providers.local]
name = "Local Responses"
base_url = "http://127.0.0.1:8080/v1"
wire_api = "responses"
# env_key = "LOCAL_MODEL_API_KEY"
# usage_url = "http://127.0.0.1:8080/v1/usage"

[projects."/home/me/project"]
trust_level = "trusted"
```

`usage_url` 仅适用于提供 Codex 月度美元用量接口的服务。请填写完整地址，协议、主机和端口需与 `base_url` 相同，仅回环地址允许 HTTP。查询只使用该服务显式指定的 `env_key`，不跟随重定向。

本地服务不会自动获得 OpenAI 登录凭据。受信任项目会读取从仓库根到工作目录的 `AGENTS.override.md` 或 `AGENTS.md`，以及 `.agents/skills/*/SKILL.md` 的技能目录。子目录可沿用最近 Git 仓库的信任设置，显式目录配置优先。用户规则文件放在 `rules/*.rules`。配置项覆盖范围见 [移植记录](docs/PORTING.md)。

### 功能开关

`cordiact features list` 显示 0.181.0-alpha.32 的 266 个配置开关和当前设置，加 `--json` 可查看默认值。这个目录包含已移除的开关、其他平台和依赖托管服务的功能。开关状态只表示配置值，实际可用范围见[移植记录](docs/PORTING.md)。用 `cordiact features enable 名称` 或 `cordiact features disable 名称` 更新用户配置，重新启动后生效。仅本次生效的设置仍使用 `--enable` 和 `--disable`。启用记忆前请查看下方的费用和数据说明。

| 开关 | 作用 |
|---|---|
| `memories` | 自动提取、合并与使用记忆，默认关闭 |
| `multi_agent`、`multi_agent_v2` | 子代理与第二代协作协议。具体模型可能默认选择第二代 |
| `goals` | 目标管理与续跑 |
| `request_permissions_tool`、`exec_permission_approvals` | 允许模型请求临时权限，审批仍由当前策略处理 |
| `default_mode_request_user_input` | 允许默认模式中的提问工具 |

### 本地技能

用户技能放在 `$CORDIACT_HOME/skills/名称/SKILL.md` 或 `~/.agents/skills/名称/SKILL.md`，项目信任后也会搜索从仓库根目录到当前目录的 `.agents/skills`。文档的 YAML 头部需要有 `name` 和 `description`。输入 `$testing` 点名，发送时会把已启用技能的正文作为上下文交给模型。同一条输入中重复点名只加载一次。

`[skills]` 下的 `include_instructions = false` 可以关闭自动目录提示，点名仍然有效。默认目录预算是模型上下文的 2%，`max_context_tokens` 可另行指定，最高为 10,000。可以按名称或用 `path` 指定文件绝对路径来禁用，后续规则覆盖先前匹配项。禁用只影响后续加载，历史消息中的内容依然保留。

```toml
[[skills.config]]
name = "testing"
enabled = false
```

### 长期记忆

记忆默认关闭。只对当前进程启用可运行 `cordiact --enable memories`。要持续使用，在用户配置的 `[features]` 中加入 `memories = true`。开启后，新的主会话会在后台把符合条件的历史交互发给所选模型，自动提取并合并，无需逐次审批。额外的模型调用可能产生费用。

新配置优先使用 Codex Memories v2。可分别指定提取和合并模型，未指定时，ChatGPT 使用发布版推荐模型，其他服务使用当前对话模型。默认只处理已空闲 6 小时的交互记录，每次启动最多处理 2 条。数据按当前工作目录和服务隔离。设置示例、仅使用已有记忆的方式及存储说明见[长期记忆](docs/MEMORIES.md)。

### 独立模型审核

默认人工审批。显式指定 `--approve-for-me` 会启用 Codex 的工作区写入、按需审批和独立审核预设。审核模型会看到近期会话证据与拟执行动作，并可调用只读工具。它能代用户批准沙盒外操作，实际执行仍由原会话负责。开启后会增加模型调用及费用，请只对可信模型服务启用。

```bash
cordiact --approve-for-me
cordiact exec --approve-for-me "运行测试并分析结果"
```

如需单独选择审核方式，可在配置顶层设置 `approvals_reviewer = "auto_review"`。设成 `"user"` 返回人工审批。`approval_policy = "never"` 不会进入模型审批。审核超时默认 90 秒，可用 `[auto_review]` 下的 `timeout_ms` 指定。无有效判断、超时或中止均不会放行。

### 多目录工作区

同时修改两个项目时，可用 `cordiact -C ~/project --add-dir ../shared -s workspace-write`。重复使用 `--add-dir` 可添加多个现有目录，相对路径从工作目录解析。目录由沙盒统一管理，只读档案仍保持只读。添加目录不会信任里面的指令或技能。权限档案中针对 `:workspace_roots` 的规则会应用于这些目录。

### 权限档案

对话中用 `/permissions` 选择档案，用 `/approve` 选择人工审批、独立审核模型或审批策略。也可以直接输入 `/permissions :workspace`、`/permissions :read-only` 或 `/approve auto_review`。切换前会列出权限范围，需要手动输入 `yes`。切换将停止当前子代理和后台命令，清空代码单元和临时授权。所选档案在本次终端进程内有效，打开新对话仍会保留，退出后恢复启动配置。用 `/permissions status` 查看详情。

内置档案有 `:read-only`、`:workspace` 和 `:danger-full-access`。可以在用户配置里为不同项目任务定义权限，使用 `--permission-profile 名称` 或顶层的 `default_permissions` 选中。不能同时指定 `-s` 和 `--permission-profile`。

```toml
[permissions.artifacts]
description = "只允许写入构建产物目录"
extends = ":read-only"

[permissions.artifacts.filesystem]
":workspace_roots" = { "out" = "write" }

[permissions.artifacts.network]
enabled = false
```

在项目内创建 `out/` 后，运行 `cordiact doctor --permission-profile artifacts --json` 检查解析结果。网络代理、按域名放行和凭据托管暂未移植。选择依赖这些功能的档案会报错。

可直接试运行一条沙盒命令，检查输入输出、路径权限和退出码。此入口不调用模型。

```bash
cordiact sandbox -P :read-only -- git status --short
cordiact sandbox -P artifacts -- sh -c 'printf ok > out/result'
```

两个上游实验功能都默认关闭。用 `--enable request_permissions_tool` 允许模型申请路径和网络权限，用户可授予一个回合或当前会话。用 `--enable exec_permission_approvals` 允许单次命令请求附加权限。授权仍在沙盒内生效，退出会话后不会复用，非交互运行不授予附加权限。

## 规划、子代理和目标

- 终端里用 `/plan 问题` 进入规划模式，模型可以提问并等待你的选择或自由输入。`/default` 返回默认模式。规划和任务清单可分开使用，任务清单默认关闭，在用户配置加入 `[tools.update_plan]` 和下一行 `enabled = true`，或临时指定 `--enable plan_tool`。规划模式约束模型行为，沙盒档位仍由 `-s` 指定。
- 模型交付方案后，可以选择在当前会话执行、只带方案到新会话执行，或继续规划。新会话会重新加载项目指令和已启用的技能，使用原有沙盒与审批设置。按 Esc 留在规划模式。已有排队消息时先处理排队内容。旁聊只提供当前会话执行与继续规划。
- 提示中可以明确要求使用子代理。子代理拥有单独的模型历史和进程句柄，和主线程共享项目文件及基础权限。临时授权不会传给子代理。可用 `--no-subagents` 禁用派发。
- 用 `/agents` 看本会话的任务概览，`/subagents` 看子代理。全屏模式可在任务执行中打开，用 ↑↓ 切换子代理、PgUp 和 PgDn 滚动、Esc 返回。空闲的 v1 子代理可按 `f` 发送后续问题。v2 子代理由父代理调度。
- v2 默认为主代理和 3 个并发子代理，支持多层任务。v1 默认最多打开 6 个子线程，深度为 1。在 `[agents]` 里设置 `max_concurrent_threads_per_session` 调整子线程数量，`max_depth` 仅限制 v1。使用 v2 的 `ultra` 思考强度时，官方模式提示允许模型主动分派子任务。子代理会产生额外模型用量。
- `/goal 目标内容` 设置持续目标，`/goal` 查看进度，`/goal pause`、`/goal resume`、`/goal clear` 管理目标。活跃目标会继续调用模型并产生用量。`--max-steps` 限制整次请求的采样轮数，`--disable goals` 关闭目标工具及续跑。
- `/trust` 可确认或撤销当前工作目录的指令和技能信任。它不会授权提升系统权限。撤销后可用 `/new` 开始新会话。

## MCP 服务

只配置可信服务。stdio 程序以当前用户身份启动，MCP 调用可能将参数发送给外部服务。检查配置用 `cordiact mcp list --json` 或终端 `/mcp`。配置列表只返回工具策略和传输类型等信息。

```bash
cordiact mcp add docs -- /absolute/path/to/server --stdio
cordiact mcp add remote --url https://example.org/mcp --bearer-token-env-var DOCS_TOKEN
cordiact mcp get docs
cordiact mcp remove remote
```

可直接编辑 `config.toml`，为服务器设置允许的工具和审批方式。下面的示例只允许检索工具。

```toml
[mcp_servers.docs]
command = "/absolute/path/to/server"
args = ["--stdio"]
enabled_tools = ["search"]
default_tools_approval_mode = "writes"

[mcp_servers.docs.tools.search]
approval_mode = "prompt"
```

`auto` 根据工具的只读、破坏性和外部访问标注选择是否审批，`writes` 对非只读调用询问，`prompt` 每次询问，`approve` 允许调用。服务方提供的标注需要自行判断是否可信。可用 `disabled_tools` 禁用指定工具。需要强制服务可用时，设置 `required = true`。

部分 MCP 服务会在工具运行中显示表单或请求网址确认。终端里按提示填写，可选项用 `/skip` 跳过，最后手动输入 `yes` 提交。网址需自行核实，程序不会打开浏览器。不要在表单输入密码、密钥或验证码。答复直接返回服务，CordiAct 不会把表单答复写入对话历史。服务返回的工具结果仍会发送给模型。非交互运行和 `-a never` 会拒绝这类请求。

## 源码开发

安装 Rust 1.101、Node 26.15.1、pnpm 11.28.5、Python 3.11+、C/C++ 工具链、CMake、pkg-config、libssl-dev、Git、curl 和 bubblewrap。首次拉取会验证 Codex 的提交与归档摘要。

```bash
python3 scripts/upstream.py
pnpm install --frozen-lockfile --ignore-scripts
pnpm check
pnpm build
cargo build --locked -j1
target/debug/cordiact --version
target/debug/cordiact doctor --json
```

[E2E 对照](tests/parity.py) 在隔离的临时 HOME 和本地模型服务上运行。[GitHub Actions](.github/workflows/verify.yml) 执行双架构完整验证和打包。开发插件请参阅 [TypeScript 插件指南](docs/PLUGINS.md)。

## 许可与来源

CordiAct 是独立移植项目。上游 OpenAI Codex 保留其 [Apache-2.0 许可](upstream/codex/LICENSE) 和 [版权声明](upstream/codex/NOTICE)。项目许可及修改声明见 [LICENSE](LICENSE) 和 [NOTICE](NOTICE)，发行包附第三方许可和依赖清单。
