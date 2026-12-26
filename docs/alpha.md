# CordiAct 0.1.0-alpha.1

[返回首页](../README.md) · [完整验证工作流](../.github/workflows/verify.yml)

本页说明当前代码。架构基线 0.2 的版本号单独计数。此版本可以在同一用户的 Linux 终端和独立 X11 窗口之间交接一轮编程任务。

## 运行环境

- 面向 glibc Linux x86_64 和 aarch64。构建环境是 Ubuntu 24.04。CordiHost 使用 Debian 13 ARM64 来宾。Android 本机 Bionic 终端不适用。
- 发行物自带 Node.js 26.15.1、ESM 和三个原生程序。安装器使用 Python 3.11+ 标准库。默认安装位置为 `~/.local/opt/cordiact`，入口在 `~/.local/bin`。`python3 install.py --prefix 绝对路径` 可另选位置。使用同一前缀加 `--remove` 可卸载安装器管理的版本。请先停止旧底座再换版本。
- 图形工作台使用 X11 与 tiny-skia 软件渲染。Debian 系统可安装 `libx11-6 libx11-xcb1 libxkbcommon-x11-0 libxi6 libxcursor1 libxrandr2 fonts-dejavu-core fonts-wqy-microhei`。在线推理需要系统根证书和可用的网络或 HTTPS 代理。`xdg-open` 和同一网络环境的浏览器用于打开授权页面。
- 运行时按需拉起。没有客户端或任务时默认 120 秒后退出。调试时先在前台运行 `cordiactd --idle-seconds 0`。测试存储用 `--memory`，会话仅保留在此进程。套接字与状态在 `$XDG_STATE_HOME/cordiact` 或 `~/.local/state/cordiact`。可在启动前用 `CORDIACT_HOME` 指向新的绝对路径，目录必须由本人独占。
- 安装包的 SHA-256 用于发现传输错误。校验值与归档来自同一下载时仍需核对发布来源、提交和工作流身份。

## 一次任务

1. 两端以相同项目目录和会话名启动。首个客户端取得控制权，后来者默认观察。`-s 名称` 指定独立会话。`--observe` 强制观察。输入 `/takeover`、终端审批区的 `3` 加回车或工作台的接管按钮可以接管。
2. 默认只读。`/code` 放开提案，文件创建、唯一匹配编辑、命令和 MCP 调用仍逐项审批。审批五分钟内有效，接管会换发票据。用户拒绝时官方循环停止。非交互 `cordiact ask '任务'` 无法批准操作。
3. `/cancel` 终止活动回合。Rust 负责停止其管理的命令进程组，模型请求即使被取消也可能产生用量。关闭窗口会释放控制权，其他客户端可以接管。没有控制端时下一次派发会等待接管。
4. SQLite 记录提交 ID、操作键、执行意图和结果。运行时被强制终止后，缺少回执的操作保留为待核对，用户须核实实际结果。不会回放命令、模型请求或文件写入。`cordiact history --json` 可读最近一页，`--before 序号` 向前翻页。

同一底座一次运行一个 Agent 组合，其他任务可排队或取消。默认循环最多 12 次模型请求、96 次受控工具提议。文件为独立 UTF-8 普通文件，单个上限 512 KiB，读取单页最多 500 行或 24 KiB，统一差异最多 128 KiB。程序按参数数组运行，`/run` 明确调用系统 shell，默认超时 120 秒。标准输出、错误输出分别预览 64 KiB，超出后继续排空并提示省略量。

## 模型与数据

| 路线 | 当前行为 |
| --- | --- |
| 离线 | 提供本地动作与已启用的离线插件，不会伪造模型回答 |
| SiWC | 首次登录动态注册，保存匿名实例标识和账号注册映射。使用 PKCE、state、nonce 与 OIDC 验证身份，按实际授予的 `chatgpt.tokens.use.direct` 权限决定能否使用套餐。选择账号目录中的模型，向 OpenAI 官方 Responses API 发送无状态流式请求。凭据不会下发到 TS Agent |
| 独立 API | 兼容 Chat Completions。基址默认 `https://api.openai.com/v1`，程序追加 `/chat/completions`。支持 HTTPS 或明确的 HTTP 回环 IP。配置自定义基址时只读取 `CORDIACT_API_KEY`，官方默认基址也允许 `OPENAI_API_KEY`。环境变量由底座启动时读取，更改后须重启底座 |

模型调用会发送当前任务、由插件构造的指令、最近的用户及助手消息、项目约定和必要的工具结果。切换模型或供应商后，若不希望发送先前对话，先新建会话。不要把密钥粘贴到提示词、命令行或工具输出。项目文件、操作回执与日志片段可能含敏感内容，SQLite 没有额外加密，须保护状态目录。内置路径限制无法识别所有机密文件。

默认只在进程中保留令牌。账号注册标签和实例标识会保留。需要跨重启保存令牌时，先在可信环境运行 `cordiactd --remember`。此模式用权限 0600 的本地文件存储，未集成系统钥匙串。偏好将跨重启保留，两个客户端的账号面板均会提示当前存储方式。要恢复仅内存保存，请先用 `/logout` 撤销授权，停止底座，随后运行 `cordiactd --forget` 清除本机保存的所有令牌。注册信息会保留。`/login 1` 使用第一个已登记账号重新授权。首次授权套餐会显示一次费用说明，确认后不再重复。`/usage` 打开 [ChatGPT 用量设置](https://chatgpt.com/settings/usage)。`/models` 刷新目录。`/logout` 清理当前授权并尝试远端撤销。

浏览器必须能访问底座所绑定的 `127.0.0.1`。手机浏览器和 Debian 来宾的回环地址分离。当前尚未实现跨环境回调，请查阅[宿主边界](cordihost.md)。没有真实账号验收记录时，不把本地模拟请求视作套餐推理通过。

## 社区插件

- 参考 [test-first](../examples/test-first/index.ts)、[清单](../examples/test-first/cordiact.json)、[公共类型](../packages/sdk/src/index.ts)与[测试工具](../packages/testkit/src/index.ts)。`pnpm run pack:example` 将 SDK 与测试工具单独打包，在仓库外的临时目录离线安装，再对独立作者项目做严格类型检查、构建、模拟测试与 npm 打包。导入包时只使用预编译的 ESM。
- 归档必须含 `package/package.json`、`package/cordiact.json`、`package/plugin.mjs` 和 `package/LICENSE`。允许可选 README、NOTICE 和打包许可文件。禁止安装脚本、运行时包依赖、符号链接和其他路径。用 `/install npm:名称@确切版本` 从 npm 官方源安装，或直接导入本地 `.tgz`。上限 4 MiB。注册源下载会验证 SHA-512。归档的 SHA-256 标识本地内容。
- API 1 可以提供或依赖 `loop`、`context` 和 `model` 服务，注册工具、斜杠动作与清理函数。可同时加载多个外部包。同一 ID 换版本时替换该包，冲突或加载失败保留原配置。`/no-loop` 可诊断缺少循环的组合。`/disable` 恢复发行组合，`/rollback --trust` 可重新加载上一组外部归档。
- 所有外部包和发行插件共用一个 Node 进程。底座对外部包声明的能力取交集。一个只声明 `read` 的扩展会收紧整个组合。Node 使用 `--permission`，清空继承环境并只开放必要的模块读取。共享系统用户的可执行插件、获批程序和本地工具仍需信任。进程隔离无法阻止所有越权系统行为，尤其要留意拥有 sudo 权限的来宾用户。
- `/skills` 查看项目的 `.agents/skills/名称/SKILL.md`，列出 YAML 头信息。`/skill 名称` 读取正文，`/skill 名称 任务` 将所选技能交给当前循环。技能内引用和脚本没有额外执行权。
- `/cordihost --trust` 使用来宾自带的 `/usr/local/bin/cordi mcp`。`/phone` 提供离线直调，连接及目录授权详见[宿主集成](cordihost.md#手机工具)。
- 执行模式下，`/mcp --trust ["/绝对路径/程序","参数"]` 直接启动用户信任的本机程序。当前仅支持 stdio 的初始化、单页工具列表及逐次审批的调用。`/mcp-stop` 关闭服务。计划模式不会向模型暴露 MCP 工具。

## 验收范围

[工作流](../.github/workflows/verify.yml) 对两种 Linux 架构分别执行锁定依赖构建、Rust 测试和 Clippy、TS 类型检查和 Vitest、离线真实发包、故障恢复、模拟模型、多步编程、stdio MCP、窄屏 PTY、Xvfb 双向接管、离线分卷安装及卸载。产物包含可核对的提交号、依赖清单和许可证。具体通过状态见对应提交的 [Actions](https://github.com/wuyhong715/CordiAct/actions/workflows/verify.yml)。

当前仍待独立验证或后续实现的项目包括真实 SiWC 账号、生产模型兼容性、远端注册源实包、CordiHost 真机与低内存来宾、输入法候选框、ACP、Wasm、可编辑计划与检查点、Git 变更归属和生成式协议类型。架构文档中的性能指标仍是验收目标。
