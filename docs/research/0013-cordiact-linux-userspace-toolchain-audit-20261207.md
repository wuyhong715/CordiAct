# CordiAct 功能实现审查与 Linux 用户态工具链基线

本文以提交 `cb2ab4637c5bf1242080f395ae4a3d07403d3377` 和本轮工作树为审查基线。Linux 主机已具备用于开发、验证和扩展打包的入口。Android 内置 Linux 已接入签名镜像、PRoot 启动适配、作业账本和原生 PTY，能力状态为 `poc-only`。两条路径的发布证据独立。

## 总体判断

CordiAct 当前由 Android 产品宿主、JVM 领域模块、Node 开发宿主和远端适配器组成。`core` 持有领域契约，Android 负责 UI、持久化、系统权限和插件装配，Node 负责 Linux 宿主开发、扩展打包及部分远端宿主。以 Linux 用户态承载项目开发执行后，代码编辑、验证和任务回执将以同一工作区和项目修订为准。

现阶段可以确立以下工作分层。

| 层 | 实现方式 | 当前判断 |
|---|---|---|
| 领域与策略 | `core` 的 Kotlin/JVM 契约、工具准入、审批、作业和工作区模型 | 可作为跨平台真相源 |
| Linux 开发宿主 | `host-development` 的 Node CLI、独立 worktree、补丁审批、验证回执和 TLS 观察 | 已可作为 Linux 日常开发入口 |
| 扩展工具链 | `plugin-sdk` 的 TypeScript 类型、打包、签名目录和互操作校验 | 已可作为独立 Node 工具链 |
| 远端宿主 | Claude、Codex 和 Harness 连接器及各自宿主 | 已有协议和回归证据，权限仍归宿主 |
| Android 产品宿主 | Compose、SQLite、AIDL、JNI、WebView、系统服务和插件生命周期 | 已形成产品骨架，需 CI 和设备证据 |
| Android 内置 Linux | 签名 rootfs、PRoot 启动适配、SQLite 作业账本、JNI PTY | PRoot 已接入产品路径，设备发布证据待补齐；AVF 保持契约和失败关闭适配器 |

## 功能实现审查

### 对话、模型和回合

对话存储、会话生命周期、工具回合、上下文投影和压缩位于 `core` 与 `app` 的 conversation 包。`model-providers` 提供 DeepSeek、Anthropic、Gemini、OpenAI Responses 及兼容端点适配，Android 通过 `CordiActApplication` 装配 provider、会话和 Tool Manager。该层的主要优势是协议适配已经与工作区、工具和 UI 分离。

本地 JVM 测试覆盖回合、模型响应、上下文压缩和会话恢复。Android SQLite、Compose 和真实模型端点不属于同一证据层，必须继续由 Android Actions 或独立互操作工作流验证。

### 文件与项目开发

手机项目开发使用 `AndroidWorkspaceFileBackend`、项目引用、修订摘要和 `ProjectChangeSets`。变更在执行前绑定文件修订，支持多文件应用、冲突、部分完成和恢复。项目文件所在的 CordiAct 工作区根目录现在也是 Linux `/workspace` 的绑定源，避免 Android 副本与 Linux 副本分叉。旧的 Android QuickJS 项目验证器已从生产插件目录移除，固定 QuickJS 仅保留给独立的内置脚本 PoC。

Linux 开发宿主使用 `host-development`。它在基线提交上建立独立任务 worktree，将修改分为准备、批准、应用和回执阶段，并将验证绑定到差异修订和验证器配置。验证进程使用无 shell 的参数列表、临时 `HOME`、最小环境、独立进程组和有界输出。进程组终止无法确认时保持 `UNKNOWN`，不会自动重跑。

Linux 化后，App 的项目入口指向 Linux 工作区绑定的规范目录，文件读取、差异应用、Git 和验证共享该目录及其修订。现有 `core.development` 差异、审批和回执语义继续复用。旧 Android 项目命令和 CommonJS 验证不再作为执行后端，Linux `linux_exec`、`linux_project_task`、终端和持久作业回执是本地项目执行入口。构建、测试和调试作业在回执中保存 `operation`，Android 文档选择器继续负责导出。

### 插件、扩展包和 SDK

插件生命周期、工作区同意、会话插件、声明式扩展包和签名目录由 `core.plugin` 与 `app.plugin` 实现。`plugin-sdk` 提供 TypeScript 类型和 `cordiact-pack`、`cordiact-catalog`，包内容采用固定清单、能力声明、入口边界和签名发布。

插件运行时分为 Android 原生、声明式文本工具、隔离脚本和远端 Node 宿主。当前的 QuickJS JNI 和隔离服务是 PoC 或测试边界，不能把它们当成第三方脚本已经可以在生产路径执行的证据。Node 专属依赖、宿主文件系统、子进程和完整 Harness 继续留在 Linux 或远端宿主。

### 屏幕、浏览器、SSH、Termux 和特权通道

屏幕自动化由无障碍服务、主屏幕和后台虚拟显示驱动。浏览器工具基于应用内 WebView 会话，返回快照、截图和受限操作。SSH 使用固定主机指纹、凭据存储和作业探测。Termux 通过外部应用命令通道工作。Shizuku 和 Root 分别由特权服务与显式设置控制。

这些功能都经过 Tool Manager 的工具状态、能力、工作区可见性、执行元数据和审批。SSH、Termux、特权命令和设备写入不能被 Linux 用户态工作区替代。它们应继续作为显式 Android 或远端后端，并在工具结果中保留实际 backend 标识。

### 搜索、MCP、记忆、渲染和图片

搜索 provider 通过统一接口接入多个网络服务，带 SSRF 防护、超时和使用记录。MCP 客户端在 JVM 模块中实现 HTTP/JSON-RPC 和工具桥接，连接状态由 Android 插件管理。工作区记忆使用 Android 数据库存储、提取模型和文件投影。渲染使用 WebView 预览面和受限资源，图片生成通过 provider 工具保存到应用附件存储。

这些能力都适合以 Linux JVM 测试作为第一道验证，但 Android 存储、WebView、网络安全配置和模型凭据仍属于 Android 或远端证据。网络工具不得因为 Linux 工作区启用而获得隐式网络权限。

### 交互、附件、凭据和技能

Compose 工作台把对话、项目变更、作业和远端会话投影到 Android 界面，系统文档与分享入口接入附件。Linux 项目和终端将复用这套工作台的工作区选择与状态展示。项目产物经文件导出接口进入附件库，Android 继续管理媒体权限和分享生命周期。凭据由应用凭据库和受控 HTTPS 执行器提供，Linux 进程从最小环境启动，项目授权需要的凭据经专用通道提供。技能文档及上下文纳入会话和工作区选择，技能声明与进程权限分别授权。

### 远端会话和后台编排

Codex、Harness 和 Claude 的会话后端由 `core.remote` 定义，Android 负责连接状态、会话目录、受控命令和用户确认。Claude 宿主在 `host-claude` 中使用固定 SDK 和 TLS 服务。子 Agent、后台任务和作业注册位于 `core.subagent`、`core.jobs` 与 Android 服务。

远端会话的文件、线程和执行状态以宿主为准。Android 的断线恢复不能推断远端动作结果。Linux 本地作业应遵循同一原则，但必须由 Linux 运行时自己的作业账本提供状态证据。

### Android 内置 Linux 工作区

契约位于 [`LinuxRuntimeContracts.kt`](../../core/src/main/kotlin/com/cordiact/core/linux/LinuxRuntimeContracts.kt)。它定义 PRoot 与 AVF 两种 runtime kind、rootfs manifest、网络策略、工作区和作业状态、argv 命令、PTY、信号和恢复接口。`LinuxRuntimeContractsTest` 已覆盖字段和状态机的基础拒绝条件。

Android 侧由 `AndroidLinuxWorkspaceRuntime`、`LinuxTools`、`LinuxWorkspaceCatalog` 和 `LinuxCommandJobExecutor` 组成。设备验收工作流构建并打包双 ABI 的 PRoot、ELF loader、离线启动器和签名 Debian 镜像。App 从原生库目录启动运行时，安装器从资源读取当前 ABI 的签名镜像。`AvfLinuxWorkspaceRuntime` 返回不可用诊断。PRoot 支持默认 `OFF` 和显式授权的 `FULL`。

当前实现和待验证边界如下。

1. Linux 能力映射、workspace consent、inventory 和 readiness 已接入。设置页可在发布公钥已配置时启用安装。运行准入继续检查具体工作区的签名回执和 profile。
2. `linux_workspace_create` 已声明独立的 Linux 安装审批。rootfs 输入使用随包 P-256 发布公钥和签名归档。安装器已具备撤销判定注入点，线上签名目录和撤销来源待实现。
3. `SignedLinuxRootfsInstaller` 校验签名、归档大小和 SHA-256，再解包并发布工作区专用镜像目录。
4. `linux_workspace_create` 固定选择 PRoot。`linux_status` 返回镜像修订和网络策略。会话工具栏可以安装签名镜像、确认联网授权、查看后端、ABI 和资源 profile，并打开交互终端。
5. launcher 在启动前和执行期间检查工作区磁盘配额及宿主进程树大小。guest `prlimit` 的 `RLIMIT_AS` 与 `RLIMIT_CPU` 按进程计算，`RLIMIT_NPROC` 按真实 UID 计数。资源超限会终止进程并写入失败回执，PTY 使用相同的资源观察器。
6. `PRootLinuxProcessLauncher` 已清空宿主环境，只注入最小环境和显式 guest 变量，并将 workspace 绑定到 `/workspace`。`OFF` 用 seccomp 拒绝进程树的网络连接，`PACKAGE_MIRROR` 尚无后端。
7. PRoot session 通过 JNI 打开内核 PTY，三条标准流连接控制终端。工作台透过随包 xterm 页面显示终端，按窗口变化调整尺寸。关闭会话后记录进程退出，设备端交互验收仍待运行。
8. 前台和后台 Linux 作业共用 SQLite 作业回执，保存实际后端、工作区、会话、argv、cwd、rootfs 摘要、operation、background 意图、项目注册代次和项目 guest 根，以及输出截断标志。
9. 已观测的命令超时记为 `TIMED_OUT`，确认尚未启动的取消记为 `CANCELLED`。运行中的取消、进程退出后没有回执或其他结果无法核实的情况记为 `UNKNOWN`。
10. 重启对账会清理运行中工作区的失效会话标识，将工作区置为 `FAILED` 并等待重新配置。

将 `poc-only` 提升为 `implemented` 需要正式交付签名镜像和启动器、可强制执行的网络与资源边界、迁移 App 项目开发路径，以及覆盖整个开发流程的 Android 设备证据。当前 PRoot 与 App 共享内核和 UID，路径映射和资源参数适合受信任任务原型。执行不可信依赖和构建脚本需要独立隔离环境。

## Linux 用户态工具链决策

### 目标边界

Linux 用户态工具链承担日常开发控制面、扩展构建和可复现的项目验证。App 的目标流程从创建 Linux 工作区开始，支持项目导入或克隆、源码编辑和差异审查、依赖解析、交互终端、构建、测试、调试和产物导出。Android 应用继续负责对话和工作台、设备权限、凭据、通知、前后台生命周期及产物分享。SSH、Termux、Shizuku 和远端会话只由用户在相应入口明确选择。

开发工具链和设备内置 Linux 工作区共享以下概念。

- 工作区 ID、会话 ID、作业 ID 和操作 ID。
- argv、cwd、输入、输出上限、超时、网络策略和能力声明。
- 修订绑定、审批摘要、状态迁移、UNKNOWN 终态和审计字段。
- 通过 backend ID 区分 Linux 主机、Android PRoot、Android AVF、Termux、SSH 和远端宿主。

它们不共享进程、凭据、取消句柄或工作目录。Linux 宿主上的成功验证不能替代 Android PRoot 或 AVF 的设备证据。

### 版本基线

| 工具 | 基线 | 用途 |
|---|---|---|
| Linux | x86_64 或 arm64 用户态，普通用户运行 | 开发宿主和项目验证 |
| Git | 2.29 以上 | 基线提交、worktree 和差异 |
| JDK | Gradle 启动使用 21，JVM toolchain 使用 17 | Kotlin/JVM 和 Gradle |
| Gradle | Wrapper 9.8.2，分发地址和摘要固定 | JVM 验证和 Android 构建 |
| Kotlin | 2.4.21 | JVM、Android 和 Compose |
| Node.js | 24 | `host-development`、`plugin-sdk`、远端夹具 |
| Claude 宿主 | Node 22 以上，默认用 Node 24 验证 | 固定 Claude Agent SDK |
| Android SDK | Platform 36、Build Tools 36.0.0 | CI 编译和设备证据 |
| NDK | 27.2.12479018 | QuickJS JNI 和 native 构建 |
| CMake | 3.22.1 | Android native 构建 |
| QuickJS-NG | `third_party/quickjs-ng` 固定子模块提交 | 仅用于固定脚本 PoC，不承担项目执行 |

仓库根 [`.node-version`](../../.node-version) 统一声明 Node 24，供本地入口和主 CI 使用。`host-claude` 的最低运行版本仍为 22。固定的外部 Harness 构建夹具独立锁定 Node 24.19.0。

开发镜像采用 Debian 13.8 的 glibc 用户态，锁定 APT 快照与 Node.js 24.19.0。验收项目覆盖 Git、补丁、C/C++、Python venv、npm 和 OpenJDK 21。镜像同时提供 GDB/GDBserver 和 strace，设备端断点、单步及 ptrace 边界仍需验证。

### 日常入口

在 Linux 上先运行 [`tools/cordiact-linux`](../../tools/cordiact-linux) 的 `check` 检查环境，`bootstrap` 安装锁定的 Node 依赖，`all` 串行验证治理、JVM 和 Node。项目开发操作使用 [`host-development`](../../host-development/README.md) 的工作树和审批命令。

```sh
node host-development/cli.mjs --config /path/to/host.json create task-1 project COMMIT
node host-development/cli.mjs --config /path/to/host.json prepare task-1 patch-1 < edits.json
node host-development/cli.mjs --config /path/to/host.json apply task-1 patch-1 PATCH_APPROVAL
node host-development/cli.mjs --config /path/to/host.json plan-verification task-1 test-1 unit-tests
node host-development/cli.mjs --config /path/to/host.json verify task-1 test-1 TEST_APPROVAL
node host-development/cli.mjs --config /path/to/host.json diff task-1
```

这个入口负责隔离 worktree、字面参数、验证环境、进程组和回执。它不应直接读取 Android 私有目录，也不应把宿主环境变量作为项目配置的隐式来源。项目需要凭据时，使用验证预设中的显式非秘密环境变量名和宿主操作员配置。

### 分层验证门禁

| 门禁 | 命令或工作流 | 通过含义 |
|---|---|---|
| G0 治理 | `python3 tools/check-architecture-governance.py` | 模块依赖、能力状态和治理文件一致 |
| G1 JVM | `./gradlew -p verification/jvm --no-parallel --max-workers=1 test` | 七个 JVM 模块的契约和业务逻辑通过 |
| G1 Node | `npm test` 于 `plugin-sdk`、`host-development` 和 `host-claude` | 扩展、Linux 宿主和 Claude 宿主回归通过 |
| G1 互操作 | CI 的 `model-interoperability`、`native-remote` 和 Harness fixture | 跨进程协议、TLS、固定宿主版本通过 |
| G2 Android | `.github/workflows/android.yml` | Android 单测、native、Debug/Release 清单和模拟器证据通过 |
| G3 设备 | 专用设备工作流和真机记录 | 权限、后台、Termux、SSH、PRoot/AVF 实际行为通过 |
| G4 发布 | Beta workflow 和放行清单 | 签名、升级、回退、迁移和发布产物通过 |

本轮 Linux 用户态验证包括独立 JVM、Node SDK、host-development、Claude host、Linux 离线启动器和 Android Linux runtime 定向测试。Android 全量 JVM 测试已在 JDK 21 下通过，instrumentation 源码编译通过。NDK 完成 arm64-v8a 和 x86_64 的 PTY JNI 编译，Linux x86_64 主机使用系统命令通过原生 PTY 测试。离线启动器在 Linux 主机通过网络、描述符和子进程继承测试。Android 模拟器和真机的 PRoot 与终端界面验收仍待执行。

双 ABI 的 PRoot 和 ELF loader 已通过 NDK 构建及 16 KiB 对齐检查。两份 Debian 13 归档均通过签名和摘要校验，并在 Linux 主机用 App 的安装器完成解包和重新打开。含 Linux 构建输入时，Gradle 合并清单的 `extractNativeLibs` 为 `true`。设备执行证据由 Android Actions 的 `BundledLinuxWorkspaceTest` 提供。

两份 Debian 开发镜像已通过 App 安装器验签、解包和重开。x86_64 Linux 主机的 chroot 和 PRoot 5.5.0 都完成同一离线项目，覆盖 Git、C/C++、Python、npm 和 Java。Android 的验收步骤已接入相同夹具，Android PRoot 的执行结果以设备工作流为准。

## Linux 内置工作区的实施顺序

### L1 工作区授权与能力展示

能力映射、工作区同意、安装审批、镜像修订和网络策略已接入。工作台提供安装、网络授权和终端。还需展示完整资源 profile，并用设备测试验证从选择工作区到批准镜像和执行项目任务的流程。

### L2 完成 rootfs 交付链

双 ABI 开发镜像、归档格式转换和同一离线开发夹具已接入 CI。设备构建使用每次 CI 生成的签名密钥。正式发行仍需接入长期可信发行者、镜像升级和撤销，并完成设备验收。

### L3 实现真正的 PRoot 用户态后端

现有 launcher 使用最小环境、显式 `/workspace`、输出上限和 guest 资源参数。原生 PTY 具备进程组信号和退出回执。默认 `OFF` 已通过 Linux 内核验证。发布前还需在 Android 上执行命令和 PTY 网络验收，并验证包镜像限制、磁盘和进程树边界。

### L4 接通作业和恢复

Linux 命令已映射到现有持久 `JobStore`，重启时把中断的作业记为 `UNKNOWN`。还需将项目修订和输出引用贯穿项目操作、命令和终端，验证取消、超时与停止的实际进程树状态。

### L5 验证隔离并切换产品入口

AVF 只有在设备能力、独立内核、UID、资源、共享目录、端口和网络策略都有证据后才接入。用户选择的后端不可用时保留原因，原审批只对原后端有效。工作台、作业和审计展示实际 runtime kind。用同一合成 Git 项目贯穿导入或克隆、差异确认、构建测试、断点调试和产物导出，通过后切换 App 的项目开发默认入口并移除旧项目执行路由。

## 结论和验收标准

CordiAct 已可采用 `host-development`、`verification/jvm`、`plugin-sdk` 和固定 Node 宿主作为 Linux 日常开发工具链。Android 内置工作区的发布状态以 L1 至 L5 的验收和实际设备记录为准。

Linux 工作区进入可发布状态至少需要一次签名 rootfs 的错误签名和摘要不符测试、一次无网络 `argv` 执行、一次工作区外路径拒绝、成功/失败/超时/取消/未知五类作业证据、一次进程重启对账，以及 PRoot 或 AVF 的实际设备记录。每项记录都应带提交、rootfs 摘要、runtime kind、工作区和会话 ID、命令计数、网络请求数、输出截断和证据路径。
