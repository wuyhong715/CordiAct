# Linux 内置工作区运行时

**状态：契约与验收基线（实现进行中）**  
**范围：** Android 应用内的 Linux 工作区。本文不把 Termux、SSH 宿主或远程 Harness 当作同一个运行时。

## 目标和边界

Linux 工作区为一个 CordiAct 工作区提供可持久化的项目目录、有限的进程执行和可恢复的作业记录。工作区 ID、项目内容、授权、运行时会话和作业账本属于 CordiAct 的工作区边界。运行时实现可以位于 `app` 或未来的 native 模块，`core` 只定义契约、不直接启动 Linux 进程。

运行时必须显式报告 `backendId`、`workspaceId`、`runtimeSessionId` 和能力版本。运行时选择不能由模型、命令文本或 UI 页面隐式改变。不可用的后端必须返回结构化失败，不能静默降级到权限更大的后端。

Android 设备验收构建打包 PRoot、guest ELF loader、原生离线启动器和签名 Debian rootfs。`cordiactLinuxBundle` 配置原生文件提取。默认工作区为 `OFF`，用户也可以明确授予 `FULL`。会话工具栏提供镜像安装与终端入口。Linux `/workspace` 直接绑定 CordiAct 工作区的规范根目录，项目导入、编辑、Git 和 Linux 命令因此使用同一份文件。旧的 Android QuickJS 项目验证器不再注册。`PACKAGE_MIRROR`、完整资源隔离及 AVF 待实现。

## 两层运行时

### PRoot 用户态运行时

PRoot 是设备兼容优先的用户态层。它在 Android 共享内核上使用已验证的 rootfs 和路径映射，为工作区提供 Linux 用户空间、`/workspace` 当前目录和受限进程树。PRoot 不提供独立内核或强隔离，不能宣称为虚拟机，也不能获得 Android root 权限。

- `linux_workspace_create` 省略网络策略时使用 `OFF`，审批界面展示生效策略。切换到 `FULL` 需要重新授权工作区。命令和 PTY 的网络参数必须与工作区匹配。
- 文件、进程、内存、命令时长和输出均由工作区 profile 限制。
- 命令以 `argv` 传入，契约层不解析 shell 字符串。工作目录必须是绝对安全路径，不能包含 `.`、`..`、反斜杠或 NUL。
- PRoot 的失败、被杀和无法对账均须进入 `FAILED`、`CORRUPT` 或作业 `UNKNOWN`，不能换用 AVF 或宿主 shell 继续执行。

### AVF 隔离层

AVF 是可选的强化层。它在 Android Virtualization Framework 提供的虚拟机内运行独立 Linux 内核和 rootfs，适用于需要比 PRoot 更强边界的工作区。AVF 的可用性、设备策略、镜像 ABI 和资源上限必须在启动前检查。

- 用户或工作区策略必须明确选择 `AVF`。设备不具备 AVF 条件时，安装或启动失败并保留原因。
- AVF 不继承 PRoot 的隐式权限。网络、共享目录、端口转发和调试通道各自需要声明和授权。
- UI 和审计记录展示实际运行时种类。PRoot 与 AVF 的结果不能在没有后端标识的情况下合并。
- AVF 的强隔离不替代应用策略层。每次命令、PTY、信号和文件导出仍经过工作区、会话和审批检查。

两层都实现 `LinuxWorkspaceRuntime`。`LinuxRuntimeKind`、`LinuxWorkspaceProfile` 和 `LinuxRuntimeSession` 是公共契约。Termux 继续作为外部应用适配器，见 [SSH 与 Termux 执行后端](0006-ssh-and-termux-execution-backends.md)，不能伪装成内置 PRoot 或 AVF。

## 离线网络策略

`OFF` 通过原生启动器清理继承的文件描述符，在执行 PRoot 前安装 seccomp 过滤器。子进程继承过滤器，新建 IPv4、IPv6 和 netlink socket、绑定或连接端点，以及向指定目标发送数据均被拒绝。匿名 Unix socketpair 仍可读写。普通命令和 PTY 共享相同的启动参数与策略。安装过滤器失败时，启动器返回错误并结束。

离线模式使用 PRoot 的 syscall-entry 跟踪，让内核在系统调用翻译后应用过滤器。PRoot 与 App 共享 UID，因此文件、凭据和资源的完整隔离由独立运行边界承担。

## 交互终端

`LinuxRuntimeSession.openPty` 和普通执行共用工作区预检、PRoot 参数、显式环境和 guest `prlimit`。原生传输分配内核主从 PTY，子进程建立控制终端并连接标准输入、标准输出及标准错误。初始窗口与 resize 使用 `TIOCSWINSZ`。上层按字节读取，并根据实际写入长度重试剩余输入。进程退出后仍可读完尾部输出，关闭句柄释放主端。PTY watcher 同时复核工作区磁盘用量和宿主进程树，资源超限会记录资源失败并终止终端。

会话工具栏的「Linux 工作区」可安装离线镜像、确认允许联网，并打开 `/workspace` 下的交互 Bash。`linux_project_task` 以 BUILD、TEST 或 DEBUG 操作标记同一工作区中的构建、测试和调试命令，要求当前会话存在项目绑定，并把项目注册代次、项目 guest 根和请求 cwd 纳入审批与作业回执。项目根被替换后，旧代次和越出项目根的命令都会拒绝。它使用与 `linux_exec` 相同的审批、配额、取消和作业回执。镜像安装、后台命令与终端共用工作区占用记录。终端随所属会话离开前台或窗口关闭而停止，进程退出回执进入作业账本。输入和屏幕输出留在当次终端中。

终端使用 APK 内置的 xterm.js 5.5.0 与 Fit 插件 0.10.0，通过仅限本地终端页面的 WebView 消息通道传送字节及尺寸。页面关闭联网并限制可加载资源，前一批输出渲染完成后才接收下一批。第三方 MIT 许可证随资源打包。[@xterm/xterm](https://www.npmjs.com/package/@xterm/xterm/v/5.5.0) · [@xterm/addon-fit](https://www.npmjs.com/package/@xterm/addon-fit/v/0.10.0)

每个运行时会话同时只持有一个命令或终端。终端支持有限的进程组信号，达到 profile 时限时终止进程。退出状态来自 `waitpid`，可区分退出码、终止信号与未知状态。

## 签名 rootfs 安装

设备验证工作流分别在原生 arm64 与 x86_64 Linux 上，从固定的 Debian 13.8 APT 快照构建开发镜像。APT 验证 Debian 仓库签名及软件包摘要，构建脚本另行锁定快照发布文件和 Node.js 24.19.0 的 SHA-256。镜像自带 Git、SSH 客户端、补丁、GCC/G++、Make、CMake、Ninja、GDB/GDBserver、strace、Python 3 和 venv、Node/npm 及 OpenJDK 21。镜像转换将绝对符号链接改为镜像内的相对链接，并移除目标缺失的链接及设备节点。

x86_64 Android 构建任务用 NDK 27.2 构建固定版本的 PRoot 和 talloc，检查 16 KiB ELF 对齐，再为两个 ABI 的镜像分别生成 P-256 签名和清单。

```sh
sudo python3 tools/linux-bundle/prepare.py rootfs \
  --abi x86_64 --output /path/to/images/rootfs-x86_64.tar.gz
python3 tools/linux-bundle/prepare.py bundle --android-sdk "$ANDROID_HOME" \
  --rootfs-dir /path/to/images --publisher-key /path/to/rootfs-publisher.pem \
  --output /path/to/new-bundle
```

该命令生成 `assets/`、`jniLibs/` 和 PRoot 对应源码。在 CI 中用 `-PcordiactLinuxBundle=/path/to/new-bundle` 传入 Gradle。设备验收使用单次生成的 P-256 密钥。Beta 工作流使用 `release-signing` 环境中的长期可信 `CORDIACT_LINUX_PUBLISHER_KEY_PEM` 生成随 APK 内置的签名 bundle，bundle 同时包含签名的撤销目录。远程镜像升级、密钥轮换与撤销来源仍待接入。

签名覆盖格式、镜像 ID、版本、ABI、压缩大小与 SHA-256。App 校验签名和归档字节后解包，拒绝越界路径、设备文件和无法解析到镜像内的符号链接。安装路径按工作区和签名元数据摘要确定。镜像目录和签名回执一起通过原子重命名发布，重开镜像时复核回执与当前发布公钥。旧的纯文本标记目录没有可用的签名回执。回执记录安装时验签的镜像身份，运行中对来宾文件的改动需要独立的运行时保护。

App 验证镜像目录后，`linux_status` 返回适配设备 ABI 的镜像及修订。启用工作区的 Linux 能力后，`linux_workspace_create` 按选中的镜像修订和网络策略请求审批。安装动作使用该会话所属工作区。镜像装好且运行器支持当前 profile 后才发布执行工具。每次命令审批绑定当前镜像修订和网络策略。远程分发、密钥轮换和撤销仍待接入。

rootfs 是运行时输入，不是普通下载缓存。发布物应包含签名 envelope 和内容 manifest。现有契约中的 `LinuxRootfsManifest` 至少固定以下字段：

| 字段 | 要求 |
|---|---|
| `id`、`version` | 小写、可审计、长度有界，作为安装和回滚的稳定引用 |
| `abi` | 仅接受设备支持的 `arm64-v8a` 或 `x86_64` |
| `sha256`、`sizeBytes` | 对解包前内容做完整摘要和大小核对 |
| `formatVersion` | 只接受已知格式版本，未知版本拒绝安装 |

签名 envelope 还应绑定签名算法、发行密钥 ID、manifest 字节、artifact URL 或内置资源版本和撤销信息。安装顺序固定为验证签名与密钥用途、检查 ABI 和格式、流式计算大小与 SHA-256、解包到临时目录、检查普通文件和链接边界、原子改名为不可变版本目录。任一环节失败都删除临时目录，保留旧的 `READY` 版本，并记录可诊断错误。运行时不能使用只有摘要而没有可信签名来源的 rootfs。

密钥轮换通过受信任的应用更新或签名目录完成。安装器已经在 manifest 验签和已安装版本检查前提供撤销判定，撤销目录接入后会拒绝可用列表、安装和已有版本重开。轮换、撤销、下载中断、磁盘不足和摘要不符都必须可重试且不会留下可启动的半安装版本。rootfs 的签名材料、私钥和用户凭据不得进入工作区日志、审批文本或命令环境。

## 状态与持久化

工作区状态使用 `NEW`、`INSTALLING`、`READY`、`STARTING`、`RUNNING`、`STOPPING`、`STOPPED`、`FAILED`、`CORRUPT`。合法迁移由 `LinuxWorkspaceTransitions` 约束。进程重启先读取持久状态和 rootfs 摘要，再决定继续观察、停止会话或标记未知，不凭 UI 显示推断运行成功。

作业状态使用 `PENDING`、`RUNNING`、`STOPPING`、`SUCCEEDED`、`FAILED`、`TIMED_OUT`、`CANCELLED`、`UNKNOWN`。`UNKNOWN` 是终态，表示宿主是否产生副作用无法核实。前台和后台命令共用 Android SQLite 的 `jobs` 表。启动恢复通过 `JobRegistry.reconcileOnStartup()` 把中断的 Linux 作业置为 `UNKNOWN`，并将关联的工作区置为 `FAILED`，等待用户检查和重新配置。重启时不会重发命令或信号。

作业快照至少保存工作区、owner session、argv、cwd、开始和结束时间、退出码或信号、输出位置和字节数、运行时会话 ID 以及诊断信息。账本保存后端、工作区、会话、rootfs SHA-256、argv、cwd、operation、background 意图、退出码或信号以及输出截断标志。设备端是否完成终止以运行器证据为准。

## 权限边界

- 工作区目录位于应用私有存储或 AVF 明确导出的目录。Linux 运行时使用与 `WorkspaceManagerPlugin` 相同的确定性工作区根目录，不创建第二份项目副本。不得通过 `cwd`、环境变量、符号链接或 `/proc` 路径逃逸到应用数据库、凭据、其他工作区或宿主任意目录。
- 启动前检查工作区磁盘用量。运行期间 watcher 复核工作区磁盘用量和宿主进程树大小，超限会终止命令并写入资源超限回执。guest `prlimit` 设置进程地址空间、CPU 时间和每个真实 UID 的进程数上限。默认地址空间为 4 GiB，可容纳 V8 和 HotSpot 的虚拟地址预留。PRoot 仍与 App 共享 UID 和内核，完整资源隔离仍需 AVF 或其他独立运行边界。
- `LinuxCommandSpec` 的 argv、环境、stdin、超时和输出均有上限。命令审批绑定工作区、owner session、操作 ID、实际 argv、cwd、网络策略和当时的 rootfs/项目修订。
- 取消作业的终态依赖底层进程终止证据。终端关闭、发送信号和终止确认应分别记录。
- 当前 PRoot 可选择 `OFF` 或经显式授权的 `FULL`。网络授权只调整进程发起连接的能力。
- PRoot 与 AVF 都不向工作区暴露 Android Binder、原始 socket、应用密钥、Shizuku/root 或通用 `eval`。需要这些能力的功能必须走独立的原生工具和审批路径。

## 验收清单

| 层次 | 必须证明 | 证据入口 | 当前状态 |
|---|---|---|---|
| core 契约 | manifest 校验、profile 上下限、路径和 argv 拒绝、状态迁移、作业终态 | 独立 JVM 的 `com.cordiact.core.linux.*` 契约测试 | 已有基础夹具，需按本清单扩展 |
| PRoot | 固定 rootfs 安装、无网络默认值、项目读写范围、取消和进程重启对账 | `BundledLinuxWorkspaceTest` 和工作区作业夹具 | 附带签名 Debian 基础镜像的设备测试待运行 |
| 离线网络 | 进程树继承、继承 socket 清理、命令和 PTY 拒绝连接、显式 FULL 连通 | `test-linux-offline.py` 和 `BundledLinuxWorkspaceTest` | 主机内核验证通过，Android 设备验收待运行 |
| 离线开发 | Git 提交和补丁、C/C++ 构建、Python venv、npm 与 Java 编译执行 | `development.sh`、`verify-rootfs.sh` 和 `BundledLinuxWorkspaceTest` | CI 原生双架构验收与设备验收 |
| 交互终端 | 控制终端、窗口调整、UTF-8 与 ANSI 显示、退出和信号 | `NativeLinuxPtyTest`、`LinuxTerminalViewTest`、`BundledLinuxWorkspaceTest` | 工作台入口已接入，Android 设备验收待运行 |
| AVF | 设备能力探测、独立内核/UID、资源限制、不可用时拒绝且不降级 | Android CI 和支持设备的 instrumentation | 适配器失败关闭，虚拟机服务待实现 |
| 签名发布 | 错签名、错误 ABI、摘要不符、半安装、撤销和轮换均失败关闭 | 签名 rootfs fixture 与安装日志 | 已接入 APK 资源签发和验签安装，远程发布待实现 |
| App 集成 | 工作区和会话权限、前后台和杀进程恢复、UNKNOWN 不重试、审计字段完整 | Android 单测、instrumentation 与 Compose 状态检查 | 持久作业回执已接入，设备验收待完成 |

完成验收至少需要一个无网络的小型 rootfs、一个包含成功/失败/超时/取消/未知的作业夹具、一次进程重启对账和一次错误签名安装。真实设备、AVF 支持和 APK 只通过 GitHub Actions 取证，不能用本地 APK 或 Termux 结果替代。

相关测试场景和记录格式见 [Linux 工作区测试契约](../testing/linux-workspace-runtime.md)。开发入口和本地 JVM 限制见 [开发环境与验证入口](../development.md)。
