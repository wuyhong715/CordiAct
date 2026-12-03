# Linux 内置工作区运行时

**状态：契约与验收基线（实现进行中）**  
**范围：** Android 应用内的 Linux 工作区。本文不把 Termux、SSH 宿主或远程 Harness 当作同一个运行时。

## 目标和边界

Linux 工作区为一个 CordiAct 工作区提供可持久化的项目目录、有限的进程执行和可恢复的作业记录。工作区 ID、项目内容、授权、运行时会话和作业账本属于 CordiAct 的工作区边界。运行时实现可以位于 `app` 或未来的 native 模块，`core` 只定义契约、不直接启动 Linux 进程。

运行时必须显式报告 `backendId`、`workspaceId`、`runtimeSessionId` 和能力版本。运行时选择不能由模型、命令文本或 UI 页面隐式改变。不可用的后端必须返回结构化失败，不能静默降级到权限更大的后端。

当前代码状态是过渡阶段。`core` 已有纯契约和基础状态机测试，Android 侧已有 PRoot 的启动边界、目录和作业接缝，默认 launcher 与 rootfs installer 均失败关闭。签名 rootfs 解包、独立 PRoot 进程和 AVF 服务尚未接入生产路径，这些接缝用于验证边界和状态，不代表 APK 已自带可独立启动的 Linux 用户空间。

## 两层运行时

### PRoot 兼容层

PRoot 是设备兼容优先的用户态层。它在 Android 共享内核上使用已验证的 rootfs 和路径映射，为工作区提供 Linux 用户空间、`/workspace` 当前目录和受限进程树。PRoot 不提供独立内核或强隔离，不能宣称为虚拟机，也不能获得 Android root 权限。

- 默认网络为 `OFF`。包镜像和完整网络分别对应显式的 `PACKAGE_MIRROR`、`FULL` 授权。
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

## 签名 rootfs 安装

rootfs 是运行时输入，不是普通下载缓存。发布物应包含签名 envelope 和内容 manifest。现有契约中的 `LinuxRootfsManifest` 至少固定以下字段：

| 字段 | 要求 |
|---|---|
| `id`、`version` | 小写、可审计、长度有界，作为安装和回滚的稳定引用 |
| `abi` | 仅接受设备支持的 `arm64-v8a` 或 `x86_64` |
| `sha256`、`sizeBytes` | 对解包前内容做完整摘要和大小核对 |
| `formatVersion` | 只接受已知格式版本，未知版本拒绝安装 |

签名 envelope 还应绑定签名算法、发行密钥 ID、manifest 字节、artifact URL 或内置资源版本和撤销信息。安装顺序固定为验证签名与密钥用途、检查 ABI 和格式、流式计算大小与 SHA-256、解包到临时目录、检查普通文件和链接边界、原子改名为不可变版本目录。任一环节失败都删除临时目录，保留旧的 `READY` 版本，并记录可诊断错误。运行时不能使用只有摘要而没有可信签名来源的 rootfs。

密钥轮换通过受信任的应用更新或签名目录完成。轮换、撤销、下载中断、磁盘不足和摘要不符都必须可重试且不会留下可启动的半安装版本。rootfs 的签名材料、私钥和用户凭据不得进入工作区日志、审批文本或命令环境。

## 状态与持久化

工作区状态使用 `NEW`、`INSTALLING`、`READY`、`STARTING`、`RUNNING`、`STOPPING`、`STOPPED`、`FAILED`、`CORRUPT`。合法迁移由 `LinuxWorkspaceTransitions` 约束。进程重启先读取持久状态和 rootfs 摘要，再决定继续观察、停止会话或标记未知，不凭 UI 显示推断运行成功。

作业状态使用 `PENDING`、`RUNNING`、`STOPPING`、`SUCCEEDED`、`FAILED`、`TIMED_OUT`、`CANCELLED`、`UNKNOWN`。`UNKNOWN` 是终态，表示宿主是否产生副作用无法核实。启动恢复通过 `LinuxJobStore.reconcileOnStartup()` 对账。对账前不得重发命令、批准、验证或信号。

作业快照至少保存工作区、owner session、argv、cwd、开始和结束时间、退出码或信号、输出位置和字节数、运行时会话 ID 以及诊断信息。输出文件在工作区私有目录内并受限额保护，超限时保留截断标志，不把截断结果标为通过。

## 权限边界

- 工作区目录位于应用私有存储或 AVF 明确导出的目录。不得通过 `cwd`、环境变量、符号链接或 `/proc` 路径逃逸到应用数据库、凭据、其他工作区或宿主任意目录。
- profile 的磁盘配额、进程上限、内存上限和最大命令时长在安装、启动和执行时都检查。命令自身可以进一步缩小上限，不能扩大 profile 上限。
- `LinuxCommandSpec` 的 argv、环境、stdin、超时和输出均有上限。命令审批绑定工作区、owner session、操作 ID、实际 argv、cwd、网络策略和当时的 rootfs/项目修订。
- PTY 只提供有界读写、resize 和有限信号。发送 `KILL`、关闭会话或取消作业写入状态账本，不能声称底层进程已经终止，除非获得确认。
- 网络策略是 `OFF`、`PACKAGE_MIRROR` 或经显式授权的 `FULL`。网络授权不授予文件、凭据、端口转发或 Android API 权限。
- PRoot 与 AVF 都不向工作区暴露 Android Binder、原始 socket、应用密钥、Shizuku/root 或通用 `eval`。需要这些能力的功能必须走独立的原生工具和审批路径。

## 验收清单

| 层次 | 必须证明 | 证据入口 | 当前状态 |
|---|---|---|---|
| core 契约 | manifest 校验、profile 上下限、路径和 argv 拒绝、状态迁移、作业终态 | 独立 JVM 的 `com.cordiact.core.linux.*` 契约测试 | 已有基础夹具，需按本清单扩展 |
| PRoot | 固定 rootfs 安装、无网络默认值、项目读写范围、取消和进程重启对账 | Linux 主机或设备夹具，记录实际 runtime kind | 有过渡适配器，尚未达到内置运行时验收 |
| AVF | 设备能力探测、独立内核/UID、资源限制、不可用时拒绝且不降级 | Android CI 和支持设备的 instrumentation | 适配器失败关闭，虚拟机服务待实现 |
| 签名发布 | 错签名、错误 ABI、摘要不符、半安装、撤销和轮换均失败关闭 | 签名 rootfs fixture 与安装日志 | 发布流程待实现 |
| app 集成 | 工作区/会话权限、前后台和杀进程恢复、UNKNOWN 不重试、审计字段完整 | Android instrumentation 与 Compose 状态检查 | 待实现 |

完成验收至少需要一个无网络的小型 rootfs、一个包含成功/失败/超时/取消/未知的作业夹具、一次进程重启对账和一次错误签名安装。真实设备、AVF 支持和 APK 只通过 GitHub Actions 取证，不能用本地 APK 或 Termux 结果替代。

相关测试场景和记录格式见 [Linux 工作区测试契约](../testing/linux-workspace-runtime.md)。开发入口和本地 JVM 限制见 [开发环境与验证入口](../development.md)。
