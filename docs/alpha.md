# CordiAct 0.1.0-alpha.1

[返回首页](../README.md) · [完整验证工作流](../.github/workflows/verify.yml)

本页说明当前代码。架构基线 0.2 的版本号单独计数。此版本可以在同一用户的 Linux 终端和独立 X11 窗口之间交接一轮编程任务。

## 运行环境

安装后运行 `cordiact doctor` 或 `cordiact doctor --json`。它在临时目录中启动发行 Agent 核对插件目录，测试 X11 连接与工作台依赖，检查 `cordi` 和 `xdg-open` 入口。它不打开账号存储、会话库或项目插件，也不发送模型请求。退出码表示底座和 Agent 是否可以握手。图形、手机和浏览器入口是可选项。入口存在仍需另行检验宿主权限与浏览器回调。

- 面向 glibc Linux x86_64 和 aarch64。Rust 程序在 Debian 12（glibc 2.36）内构建。同一份安装包在 Debian 12 和 Ubuntu 24.04 验证。精简系统请确保装有 `libgcc-s1 libstdc++6 libatomic1`。CordiHost 使用 Debian 13 ARM64 来宾。Android 本机 Bionic 终端不适用。
- 发行物自带 Node.js 26.15.1、ESM 和三个原生程序。安装器使用 Python 3.11+ 标准库。默认安装位置为 `~/.local/opt/cordiact`，入口在 `~/.local/bin`。`python3 install.py --prefix 绝对路径` 可另选位置。使用同一前缀加 `--remove` 可卸载安装器管理的版本。请先停止旧底座再换版本。
- `--check` 只验证分卷与重组结果，不会运行包内程序。正式安装会逐个校验文件，在临时目录中检查三个程序和 Node 的版本，并让底座与内置 Agent 握手。检查失败则保留原版本和启动入口。若出现 `GLIBC_` 版本错误，用 `getconf GNU_LIBC_VERSION` 核对运行环境。
- 图形工作台使用 X11 与 tiny-skia 软件渲染。安装包自带 `libxkbcommon.so.0`、`libxkbcommon-x11.so.0` 和 `libxcb-xkb.so.1`，只由工作台从私有目录加载。Debian 桌面还需 `libx11-6 libx11-xcb1 libxi6 libxcursor1 libxrandr2 xkb-data fonts-dejavu-core fonts-wqy-microhei`。从源码运行时另外安装 `libxkbcommon-x11-0`。若 X11 可连接但缺少动态库，`cordiact doctor --json` 会在 `x11_missing_library` 中给出库名。在线推理需要系统根证书和可用的网络或 HTTPS 代理。`xdg-open` 和同一网络环境的浏览器用于打开授权页面。
- 运行时按需拉起。没有客户端或任务时默认 120 秒后退出。调试时先在前台运行 `cordiactd --idle-seconds 0`。测试存储用 `--memory`，会话仅保留在此进程。套接字与状态在 `$XDG_STATE_HOME/cordiact` 或 `~/.local/state/cordiact`。可在启动前用 `CORDIACT_HOME` 指向新的绝对路径，目录必须由本人独占。
- 安装包的 SHA-256 用于发现传输错误。校验值与归档来自同一下载时仍需核对发布来源、提交和工作流身份。

## 一次任务

1. 两端以相同项目目录和会话名启动。首个客户端取得控制权，后来者默认观察。`-s 名称` 指定独立会话。`--observe` 强制观察。输入 `/takeover`、终端审批区的 `3` 加回车或工作台的接管按钮可以接管。
2. 默认只读。`/code` 放开提案，文件创建、唯一匹配编辑、命令和 MCP 调用仍逐项审批。审批五分钟内有效，接管会换发票据。用户拒绝时官方循环停止。非交互 `cordiact ask '任务'` 无法批准操作。
3. `/cancel` 终止活动回合。Rust 负责停止其管理的命令进程组，模型请求即使被取消也可能产生用量。关闭窗口会释放控制权，其他客户端可以接管。没有控制端时下一次派发会等待接管。
4. SQLite 记录提交 ID、操作键、执行意图和结果。运行时被强制终止后，缺少回执的操作保留为待核对，用户须核实实际结果。不会回放命令、模型请求或文件写入。`cordiact history --json` 可读最近一页，`--before 序号` 向前翻页。

同一底座一次运行一个 Agent 组合，其他任务可排队或取消。默认循环最多 12 次模型请求、96 次受控工具提议。文件为独立 UTF-8 普通文件，单个上限 512 KiB，读取单页最多 500 行或 24 KiB，统一差异最多 128 KiB。程序按参数数组运行，`/run` 明确调用系统 shell，默认超时 120 秒。标准输出、错误输出分别预览 64 KiB，超出后继续排空并提示省略量。

### 在审批后使用开发工具

获批命令默认使用 `/usr/local/bin:/usr/bin:/bin`，没有继承调用端的 `HOME`、模型密钥或其他环境变量。需要使用用户安装的 Cargo 或 pnpm 时，可以在启动底座前显式指定下列路径。路径以实际安装为准。

```sh
export CORDIACT_TOOL_PATH="$HOME/.cargo/bin:$HOME/.local/bin"
export CORDIACT_TOOL_HOME="$HOME"
cordiactd --idle-seconds 0
```

在另一个终端或图形工作台打开项目。进入执行模式，用 `/run cargo --version` 核对审批中的目录、`PATH`、`HOME` 和参数。工具目录优先于系统路径，只接受用冒号分隔的非空绝对路径。两个变量均可单独设置。已有底座需要重启才能读取新配置。配置只用于获批的命令，Agent 进程和 MCP 服务使用各自的独立环境。

程序仍以当前用户身份运行，能够访问本机文件和网络。设置 `HOME` 后，程序还可能自动加载个人配置与凭据。只加入可信的工具目录，必要时另建专用的主目录。启动失败会返回失败回执，未确认执行结果时才会要求人工核对。

### 阅读大项目

- `/inspect` 显示根目录的一页并读取 `AGENTS.md`。按提示用 `/inspect --offset=200` 继续。每页最多 200 项，单目录最多扫描 4096 个条目。
- `/read 文件路径` 超过一页时会提示下一条命令，如 `/read --line=501 文件路径`。单行超出 24 KiB 时会标出省略。`/search 关键词` 查找单行字面量，显示跳过和结果截断提示。
- 官方循环从根目录获取项目约定。模型读取嵌套文件时，工具按目录层级补充适用的 `AGENTS.md`。超过八层时提醒模型单独核对。项目文字没有审批权。

## 计划、变更与恢复

- 在只读模式下提出任务。工作台可将模型回答填入计划草稿，在「任务记录」中查看或编辑。两端都可以用 `/set-plan 计划内容` 保存，`/edit-plan` 载入当前版本继续修改，`/outline` 阅读，`/clear-plan` 清空。内容上限为 16 KiB。编辑稿带有基础版本，另一端已经提交新版时不能覆盖。
- 输入 `/follow-plan`，或在后面追加本次补充，才会把保存的计划作为任务交给循环。此动作仍遵循当前模式，不会自动进入执行模式。执行和审批期间须先结束或取消任务再改计划。
- 两端在底座接受提交后才清空对应输入。版本过期或提交被拒时可继续编辑。先核对新计划再合并草稿。草稿仅在本客户端内存中，切换项目、会话或退出前请自行保存。
- `/changes` 展示最近 24 次受控文件写入。`/changes 编号` 查看当时的统一差异，使用 `/restore 编号` 提议恢复一个已编辑文件的原文。编号可用操作 ID 的前 12 位，重名时要给出更长前缀。恢复要求执行模式和写入能力，核对现有内容和反向差异后单独审批，成功时会留下新的可恢复记录。
- 检查点包含受控编辑前的完整文件内容，保存在会话 SQLite 中。新建文件可查看差异，不能通过恢复自动删除。外部工具、命令和人工修改没有自动撤销记录。保留条数只针对检查点表，历史消息和操作回执独立保留。

## 模型与数据

| 路线 | 当前行为 |
| --- | --- |
| 离线 | 提供本地动作与已启用的离线插件，不会伪造模型回答 |
| SiWC | 首次登录动态注册，保存匿名实例标识和账号注册映射。使用 PKCE、state、nonce 与 OIDC 验证身份，按实际授予的 `chatgpt.tokens.use.direct` 权限决定能否使用套餐。选择账号目录中的模型，向 OpenAI 官方 Responses API 发送无状态流式请求。凭据不会下发到 TS Agent |
| 独立 API | 兼容 Chat Completions。基址默认 `https://api.openai.com/v1`，程序追加 `/chat/completions`。支持 HTTPS 或明确的 HTTP 回环 IP。配置自定义基址时只读取 `CORDIACT_API_KEY`，官方默认基址也允许 `OPENAI_API_KEY`。环境变量由底座启动时读取，更改后须重启底座 |

官方循环发送当前任务、插件构造的指令、项目约定和必要的工具结果。自动续接最多 16 个完整模型回合、共 48 KiB，按会话与推理路线隔离。SiWC 按经验证的账号注册区分，独立 API 按完整目标地址区分。同一 API 地址换模型或密钥仍属于同一路线。纯本地动作的结果、失败或取消的回合不会自动作为后续对话发送。模型仍可用获准工具重新读取项目数据。需要完全独立的对话时请新建会话。不要把密钥粘贴到提示词、命令行或工具输出。项目文件、操作回执与日志片段可能含敏感内容，SQLite 没有额外加密，须保护状态目录。内置路径限制无法识别所有机密文件。

默认只在进程中保留令牌。账号注册标签和实例标识会保留。需要跨重启保存令牌时，先在可信环境运行 `cordiactd --remember`。此模式用权限 0600 的本地文件存储，未集成系统钥匙串。偏好将跨重启保留，两个客户端的账号面板均会提示当前存储方式。要恢复仅内存保存，请先用 `/logout` 撤销授权，停止底座，随后运行 `cordiactd --forget` 清除本机保存的所有令牌。注册信息会保留。`/login 1` 使用第一个已登记账号重新授权。首次授权套餐会显示一次费用说明，确认后不再重复。`/usage` 打开 [ChatGPT 用量设置](https://chatgpt.com/settings/usage)。`/models` 刷新目录。`/logout` 清理当前授权并尝试远端撤销。

浏览器必须能访问底座所绑定的 `127.0.0.1`。系统未能启动浏览器时，在发起登录的终端输入 `/login-link`，或在工作台「账号与模型」中选择「查看本次授权链接」。链接只在发起端临时显示，取消、接管、完成或断开后清除。手动复制的链接可能留在剪贴板历史中，请勿分享。手机浏览器和 Debian 来宾的回环地址分离。当前尚未实现跨环境回调，请查阅[宿主边界](cordihost.md)。没有真实账号验收记录时，不把本地模拟请求视作套餐推理通过。

## 社区插件

第一次开发可直接使用 [SDK 自带的只读动作模板](../packages/sdk/README.md)。模板包含 TypeScript 入口、清单和可离线运行的测试。

- 参考 [test-first](../examples/test-first/index.ts)、[清单](../examples/test-first/cordiact.json)、[公共类型](../packages/sdk/src/index.ts)与[测试工具](../packages/testkit/src/index.ts)。`pnpm run pack:example` 将 SDK 与测试工具单独打包，在仓库外的临时目录离线安装，再对独立作者项目做严格类型检查、构建、模拟测试与 npm 打包。导入包时只使用预编译的 ESM。
- 归档必须含 `package/package.json`、`package/cordiact.json`、`package/plugin.mjs` 和 `package/LICENSE`。允许可选 README、NOTICE 和打包许可文件。禁止安装脚本、运行时包依赖、符号链接和其他路径。用 `/install npm:名称@确切版本` 从 npm 官方源安装，或直接导入本地 `.tgz`。上限 4 MiB。注册源下载会验证 SHA-512。归档的 SHA-256 标识本地内容。
- API 1 可以提供或依赖 `loop`、`context` 和 `model` 服务，注册工具、斜杠动作与清理函数。可同时加载多个外部包。同一 ID 换版本时替换该包，冲突或加载失败保留原配置。`/no-loop` 可诊断缺少循环的组合。`/disable` 恢复发行组合，`/rollback --trust` 可重新加载上一组外部归档。
- 在「插件管理」中单独切换发行插件，或用 `/disable builtin:skills` 和 `/enable builtin:skills`。缺少服务时，依赖该服务的内置插件会暂停。外部插件的依赖不满足会阻止加载新组合。`/disable` 恢复整套发行插件，`/rollback --trust` 回到上一次组合，并重新加载其中受信任的外部代码。
- 所有外部包和发行插件共用一个 Node 进程。底座对外部包声明的能力取交集。一个只声明 `read` 的扩展会收紧整个组合。Node 使用 `--permission`，清空继承环境并只开放必要的模块读取。共享系统用户的可执行插件、获批程序和本地工具仍需信任。进程隔离无法阻止所有越权系统行为，尤其要留意拥有 sudo 权限的来宾用户。
- `/skills` 查看项目的 `.agents/skills/名称/SKILL.md`，列出 YAML 头信息。`/skill 名称` 读取正文，`/skill 名称 任务` 将所选技能交给当前循环。技能内引用和脚本没有额外执行权。
- `/cordihost --trust` 使用来宾自带的 `/usr/local/bin/cordi mcp`。`/phone` 提供离线直调，连接及目录授权详见[宿主集成](cordihost.md#手机工具)。
- 执行模式下，`/mcp --trust ["/绝对路径/程序","参数"]` 直接启动用户信任的本机程序。当前仅支持 stdio 的初始化、单页工具列表及逐次审批的调用。`/mcp-stop` 关闭服务。计划模式不会向模型暴露 MCP 工具。

## 验收范围

[工作流](../.github/workflows/verify.yml) 对两种 Linux 架构分别执行锁定依赖构建、Rust 测试和 Clippy、TS 类型检查和 Vitest、离线真实发包、故障恢复、模拟模型、多步编程、stdio MCP、窄屏 PTY、Xvfb 双向接管、离线分卷安装及卸载。[IceWM 测试](../tests/desktop.py)还会启动带任务栏的 1024 × 640 桌面，对照可用区域检查整个工作台窗口，点击底部的「批准一次」并核对命令结果。产物包含可核对的提交号、依赖清单和许可证。随包的 Debian 键盘库由构建容器的 APT 安装，原版版权声明见 `share/licenses/debian`。具体通过状态见对应提交的 [Actions](https://github.com/wuyhong715/CordiAct/actions/workflows/verify.yml)。

当前仍待独立验证或后续实现的项目包括真实 SiWC 账号、生产模型兼容性、远端注册源实包、CordiHost 真机与低内存来宾、输入法候选框、ACP、Wasm、Git 变更归属和生成式协议类型。架构文档中的性能指标仍是验收目标。
