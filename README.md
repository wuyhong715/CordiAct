# CordiAct

[CordiAct](https://github.com/wuyhong715/CordiAct) 是 [CordiHost](https://github.com/wuyhong715/CordiHost) 的官方配套开源编程 Agent，也可以在普通 Linux 上独立运行。用终端发起任务，切换到图形工作台审阅差异，再回到终端检查测试结果。两端共享同一个回合。

**0.2.0-alpha.3** · [GitHub Actions 构建与验证](https://github.com/wuyhong715/CordiAct/actions/workflows/verify.yml) · [权限、沙盒与独立审批](docs/permissions.md) · [项目记忆与 Agent Team](docs/memory-and-teams.md) · [实现范围与限制](docs/alpha.md) · [Apache-2.0](LICENSE)

[![浅色工作台，输入框下方可直接查看项目、搜索代码、阅读文件和查看变更](docs/images/workbench.png)](docs/images/workbench.png)

打开项目即可输入任务。点击输入框内的模型名称选择推理路线，离线也能浏览和搜索代码。两端都可以按 `Ctrl+K` 搜索插件命令，按 `F4` 切换外观，按 `F6` 查看或调整权限。

[终端首页](docs/images/terminal-home.png) · [命令面板](docs/images/commands.png) · [阅读代码](docs/images/conversation.png) · [深色工作台](docs/images/dark.png) · [双端快捷键](docs/alpha.md#对话与快捷键)

Rust 底座负责会话、凭据、审批、执行与恢复。编程循环、上下文、模型适配、工具、技能与双端动作由 TypeScript 插件提供。官方循环和社区循环使用[同一套 SDK](packages/sdk/src/index.ts)，更换循环无需重编底座或客户端。原 Android 项目已迁至 [CordiPure](https://github.com/wuyhong715/CordiPure)。

| 终端 | 独立图形工作台 |
| --- | --- |
| [![终端中审阅 parser.py 的修改](docs/images/terminal.png)](docs/images/terminal.png) | [![工作台接管终端发起的任务，展示同一个修改](docs/images/approval.png)](docs/images/approval.png) |

两端都在审阅 `parser.py` 的空行修复。[原生客户端测试](tests/native.py)分别驱动 XTerm 中的离线社区循环和工作台中的官方循环，后者使用本地模拟模型。两次都在项目副本上添加回归测试、修改文件并复验。[查看双端接管过程](docs/cordihost.md#来宾实测)

## 选择权限和独立审批模型

工作台点输入框左下角的盾牌，或在任一端按 **F6**。新会话只读，需要写代码时可选逐项确认、工作区自动或模型审批。完全访问会解除命令隔离，需要额外确认，断开或移交控制权即撤销。

[![工作区自动档、独立审批设置与实际沙盒后端](docs/images/permissions.png)](docs/permissions.md)

- `/code` 开启逐项确认，`/permissions workspace` 自动处理项目内写入和断网命令。`/plan` 回到只读。
- 用 `/reviewer api 模型名` 或 `/reviewer chatgpt 模型名` 单独指定审批模型，再用 `/permissions review` 启用。每次只提交当前用户请求和待审操作，不附带主对话、记忆或工具。只有低风险允许结果会自动执行，明确拒绝即停止。未配置或结果不可靠时由你判断。独立请求可能产生额外用量。
- 沙盒在过滤后的项目副本中执行，成功后仅回写核对通过的文本文件。命令不能联网。运行 `cordiact doctor` 查看内核支持，隔离不可用时会阻止命令。需要真实 Git 目录或网络时，用 `/run --host 命令` 显式申请单次本机权限。MCP 和手机工具仍由你逐项确认。

[查看五档差异、Linux 后端、回写限制和脚本用法](docs/permissions.md)

## 让新会话沿用项目经验，让队友分工协作

| 项目记忆 · F3 | 团队协作 · F2 |
| --- | --- |
| [![管理自动生成的项目偏好](docs/images/memory.png)](docs/images/memory.png) | [![两个独立队友完成三项有依赖的任务](docs/images/team.png)](docs/images/team.png) |

- **长期记忆默认关闭。** 选好模型后用 `/memory on` 开启本项目当前路线的回忆和自动生成。回答完成后，后台模型抽取可复用事实、合并已有记忆并直接保存，无需审批。每轮最多额外请求两次，可能计费。未选模型或模型不可用时降级为本地原文提取。
- `/memory status` 查看生成状态，`/memory model local` 强制本地提取。`/memory show 编号` 查看来源，`/forget 编号` 遗忘。`/memory chat off` 仅停用本会话，`/memory off` 关闭本项目当前路线的记忆。
- 选定模型后，`/team plan 分别检查解析逻辑和测试覆盖` 请负责人分工。核对后用 `/team run` 执行。队友可直接通信、认领任务、等待依赖。`/team summary` 汇总结论，`/team auto 目标` 一次完成三步。团队可能产生多次模型费用。队友沿用会话权限，只读队友始终只读。
- [离线组队示例、开关、存储范围和恢复](docs/memory-and-teams.md)。截图来自[原生客户端测试](tests/native.py)。升级前请先备份会话库，数据格式将升级到版本 3。

## 安装与运行

在 [Actions](https://github.com/wuyhong715/CordiAct/actions/workflows/verify.yml) 选择成功的提交，下载匹配机器的 `CordiAct-linux-x86_64` 或 `CordiAct-linux-aarch64` 产物。CordiHost 的 Debian ARM64 来宾选择 `aarch64`。两种架构的构建基线都是 Debian 12（glibc 2.36），安装需要 Python 3.11+。解开产物 ZIP，把 `install.py`、`manifest.json`、`SHA256SUMS`、`INSTALL.txt` 和全部分卷放在**同一目录**。先确认来源可信，在该目录运行以下命令。

```sh
sha256sum -c SHA256SUMS
python3 install.py --check
python3 install.py
export PATH="$HOME/.local/bin:$PATH"
cordiact doctor
cordiact -C /path/to/project
```

独立的桌面入口是 `cordiact-gui -C /path/to/project`，也可以从 Linux 应用菜单启动。两端都能自动启动同一用户的底座。安装器在切换版本前会验证程序能否启动，并检查底座与 Agent 的握手。完整安装自带 Node.js 26 和编译后的 Agent。离线安装不需要 Rust、npm、pnpm 或模型账号。安装包也包含 CordiHost 精简桌面缺少的三个 XKB 键盘库。桌面需要 X11、字体和相应的系统库，详见[平台说明](docs/alpha.md#运行环境)。

## 在 CordiHost 里连接手机

使用支持 Agent 工具的 Debian 来宾。在 CordiHost 的「Agent 与目录」里选择要开放的目录，按需开启「本次会话访问」。在 CordiAct 的终端或工作台中逐行提交以下命令。

```text
/code
/cordihost --trust
/phone status
/phone dirs
/phone ls {"remote":"d1"}
```

连接会启动来宾内的 `/usr/local/bin/cordi mcp`。`/phone` 显示实际发现的工具，离线也可直接调用。本机每次调用需单独批准。手机文件以用户选择的目录别名为根，来宾交换目录固定为 `~/Share`。打开、分享和浏览器操作还要在手机前台确认。使用 `/mcp-stop` 断开，或用 `/plan` 回到只读。参见[宿主接口和限制](docs/cordihost.md)。

## 不用账号试一次真实修复

以下演示只操作示例副本。外部插件会先补回归测试，再运行 Python 单元测试确认失败，修复空行解析，最后重新验证。示例采用逐项确认，需要可用的命令沙盒和四次独立批准。

```sh
base="$HOME/.local/opt/cordiact/current"
example="$(mktemp -d)"
cp "$base"/examples/blank-lines/*.py "$example/"
cordiact -C "$example" plugins install "$base/examples/cordiact-example-test-first-0.1.0.tgz"
cordiact -C "$example" plugins
cordiact -C "$example"
```

1. 核对[示例插件源码](examples/test-first/index.ts)、权限和归档摘要，输入 `/enable --trust 包标识`。包标识包含版本和摘要前缀，可从 `/plugins` 复制。**可执行扩展与依赖需要本机代码级别的信任。**
2. 输入「修复空行解析」，先查看只读计划。输入 `/code`，再提交一次任务。
3. 终端用 `n` 和 `p` 翻页，按 `1` 再回车批准一次，`2` 再回车拒绝。图形端可打开同一项目接管。接管后原审批票据立即失效。
4. 用 `/test-changes` 单独复验，`/disable` 恢复官方循环。演示插件专用于该示例项目。

## 在自己的仓库中工作

默认离线、只读。`/inspect`、`/read 文件`、`/search 关键词` 和 `/skills` 均可离线使用。普通自然语言编程任务需要选择推理路线。

| 入口 | 操作 |
| --- | --- |
| ChatGPT 套餐 | `/login` 或「账号与模型 → Continue with ChatGPT」。登录后从 `/account` 选择获准模型，使用 `/model chatgpt 模型标识`。`/usage` 管理用量，`/logout` 退出。需要与底座共享本机回环的浏览器和符合条件的账号 |
| 独立 API | 启动底座前设置 `CORDIACT_API_KEY`，可选设置 `CORDIACT_API_BASE` 和 `CORDIACT_API_MODEL`。使用 `/model api 模型名`。请求按对应服务商规则计费 |
| 审查与执行 | `/permissions` 选择权限，`/sandbox` 查看边界。`/run 命令` 按当前档位调用 `/bin/sh -c`。本机命令可[配置开发工具目录](docs/alpha.md#在审批后使用开发工具) |
| 计划 | `/set-plan 计划内容`、`/edit-plan`、`/outline` 和 `/follow-plan`。两端共享版本，按当前模式执行 |
| 文件变更 | `/changes` 查看本会话的受控写入，`/changes 编号` 核对差异，`/restore 编号` 按当前权限恢复一次编辑。详见[恢复边界](docs/alpha.md#计划变更与恢复) |
| 会话 | `/resume 名称`、`/takeover`、`/cancel`、`/status`、`/history`、`/help`。终端 `Ctrl+C` 可取消活动任务，`/quit` 关闭客户端 |
| 插件 | `/install /绝对路径/包.tgz`、`/plugins`、`/enable --trust 包标识`、`/disable builtin:skills`、`/enable builtin:skills`、`/disable`、`/rollback --trust`。详见[外部包开发](docs/alpha.md#社区插件) |

SiWC 实现使用[开源客户端官方直连流程](https://developers.openai.com/siwc/token-sharing-open-source)。公开 CI 使用本地替身，真实账号、套餐推理与手机端浏览器回调需单独验收。本机命令和受信任的第三方进程可能访问项目以外的文件与网络。请使用独立、可信的用户环境。

## 用 TypeScript 开发插件

[跟着 SDK 示例添加一个动作](packages/sdk/README.md)。下载发行物或 Actions 里的 `SDK-and-native-evidence-*` 即可取得 SDK、测试工具和 `/markers` 模板。只需 Node、npm 和 TypeScript 就能在仓库外编写、离线测试并打包。默认模板只声明读取权限，会收紧整个组合的权限。

## 从源码开发

Linux 上使用 Rust 1.101.0、Node.js 26.15.1、pnpm 11.28.5、Python 3.11+、C/C++ 工具链、CMake 和 pkg-config。从源码启动图形工作台要准备[桌面运行库](docs/alpha.md#运行环境)，包括 Debian 的 `libxkbcommon-x11-0`。`scripts/node.sh 目标目录` 可按架构下载并校验官方 Node 发行物。若使用自定义工具目录，先将其 `bin` 加入 `PATH`。

```sh
pnpm install --frozen-lockfile --ignore-scripts
pnpm check
pnpm build
pnpm run pack:example
cargo build --locked -j1 --workspace
target/debug/cordiact -C examples/blank-lines
```

`pnpm run pack:example` 会在仓库之外，使用独立打包的 [SDK](packages/sdk) 与 [testkit](packages/testkit) 编译并测试 [test-first](examples/test-first)。归档输出到 `artifacts/`。目前没有向公共 npm 注册源发布这些包。

## 设计与验收

架构基线 0.2 描述目标和后续工作，已实现部分以[当前实现说明](docs/alpha.md)和对应提交的 Actions 结果为准。

- [总体架构](docs/architecture.md) · [Rust 与 TS 协议](docs/agent-runtime.md) · [技术选型](docs/technology.md)
- [插件机制](docs/plugins.md) · [SDK 设计](docs/plugin-sdk.md) · [两个客户端](docs/clients.md)
- [SiWC](docs/siwc.md) · [CordiHost 边界](docs/cordihost.md) · [验收计划](docs/verification.md)

编程体验参考 [Claude Code](https://code.claude.com/docs/en/how-claude-code-works)，插件组合借鉴 [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness)。CordiAct 自研循环和授权执行链，不依赖这两个产品运行。
