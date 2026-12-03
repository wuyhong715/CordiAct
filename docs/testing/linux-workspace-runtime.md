# Linux 内置工作区测试契约

本文为 `core` 和 `app` 测试夹具的约定。它描述应固定和记录的输入，不表示运行时已经可用。所有夹具使用合成项目、无秘密 rootfs 和固定版本，不连接真实包镜像或真实远程主机。

## Core JVM 契约

测试应覆盖 `com.cordiact.core.linux` 的纯数据和状态机，不依赖 Android SDK、AVF、PRoot 二进制或本地 APK。建议的最小夹具包括：

1. `LinuxRootfsManifest` 拒绝错误 ID、空版本、不支持 ABI、非小写 SHA-256、非正大小和未知格式版本。
2. `LinuxWorkspaceProfile` 拒绝越过磁盘、内存、进程和时长上下限的值。网络默认是 `OFF`。
3. `LinuxCommandSpec` 拒绝空 argv、NUL、超长参数、非法 cwd、越界环境、stdin、超时和输出。不会把 shell 字符串拆解为 argv。
4. `LinuxWorkspaceTransitions` 和 `LinuxJobTransitions` 接受合法迁移，拒绝从终态复活、跳过安装或从 `UNKNOWN` 自动重试。
5. `LinuxJobSnapshot` 保留退出码、信号、截断、诊断和 runtime session。退出码与信号不能同时存在。

每个测试命名应说明输入和拒绝原因。失败断言应检查结构化异常或错误码，不能只比较本地语言错误文本。

## App/设备夹具

Android 夹具按以下顺序构造一个工作区：创建临时私有根目录、安装已签名的最小 rootfs fixture、启动指定 runtime kind、执行固定 argv、保存作业快照、停止并重新打开 store。夹具必须把 `workspaceId`、`ownerSessionId`、`runtimeSessionId`、rootfs 摘要和操作计数写入证据。

至少包含这些情形：

- 无网络执行 `printf` 或等价命令成功，访问工作区外路径失败。
- 包镜像策略只允许 fixture 镜像，`FULL` 必须有显式授权，默认 `OFF` 不产生网络请求。
- 预览或批准后修改 rootfs/项目修订时，执行标记 `STALE` 或拒绝，实际执行计数为零。
- 停止、超时、取消和杀进程分别产生相应作业状态。无法确认副作用时是 `UNKNOWN`，重启后不自动重发。
- 错误签名、错误 ABI、摘要不符、解包越界和磁盘不足不产生可启动目录，旧版本仍可核对。
- AVF 不可用时报告不可用原因。不得自动改用 PRoot 并继续执行原审批。

## 记录格式

测试报告保存 `fixtureVersion`、产品提交、rootfs manifest 摘要、runtime kind、设备/API、预期和实测状态、命令计数、网络请求数、输出截断标志和证据路径。日志只包含合成文本和摘要，不包含 rootfs 签名私钥、凭据或完整用户文件。

`PASS` 只表示本次实际执行满足契约。构建未运行、设备能力未知、进程副作用无法核实或日志缺失时记录 `NOT_RUN` 或 `UNKNOWN`。发布门槛要求越权访问和重复副作用均为零，所有标为成功的验证都有退出码和输入修订。

## 入口

纯 JVM 测试从 `CordiAct/verification/jvm` 入口运行，聚焦 Linux 契约时使用 `:core:test` 和对应测试类筛选。Android/AVF/PRoot 测试由 Android 主工作流或专用设备工作流运行。禁止把本地 APK、Termux 外部应用或 SSH 远端结果计作内置 Linux 工作区证据。
