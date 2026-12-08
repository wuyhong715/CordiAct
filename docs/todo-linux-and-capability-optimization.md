# CordiAct 能力优化待办与开发计划

本文作为当前开发排期入口。目标是继续优化 CordiAct 已有能力，并把 Linux 用户态工作区作为项目开发、构建、测试和调试的主执行路径。

## 当前主线

### P0：Linux 后台任务

现有 `linux_exec` 已能提交后台 Job 并保存作业回执，Linux origin 现在会持久化明确的 `background` 请求。后台命令仍依赖 App 进程内 worker，进程被系统回收后只能对账为 `UNKNOWN`。下一阶段按以下顺序收口。

- [x] 将 Linux 后台任务的启动契约独立出来，明确 `background`、前台终端和项目任务的区别。请求已保存 workspace、session、operation、rootfs 修订、argv、cwd、网络策略、资源 profile 和后台意图。
- [ ] 为 Linux Job 增加执行窗口状态，区分 App 进程存活、前台服务已确认、服务启动超时和系统终止。服务回执不能改变已经结算的 Job。
- [x] 为用户发起的 Linux BUILD、TEST、DEBUG 后台任务接入现有 Android 前台执行资格门。只有明确 `background=true` 的项目任务获得 `dataSync` 窗口，前台命令和旧回执仍走普通通知。
- [ ] 保留 `JobRegistry` 作为唯一作业账本。WorkManager 只负责唤醒和补偿检查，不直接承载长时间 PRoot 进程。
- [ ] 实现 Linux 作业中心的列表、分页输出、进度行、取消、停止确认和资源超限诊断。作业中心只能显示账本证据，不根据通知推断成功。
- [ ] 完成进程重启、锁屏、通知拒绝、后台限制、前台服务超时和低存储夹具。无法确认底层副作用时写入 `UNKNOWN`，禁止自动重发。
- [ ] 在 Android API 29、35 和支持的真机上验证 5 分钟构建、超时、取消、进程树超限和输出读取。

退出条件是同一 Linux 项目可以在前台启动 BUILD 或 TEST，离开 App 后仍有可观察的执行窗口，返回 App 能读取连续输出和最终状态。杀进程或服务超时后必须得到可解释的 `UNKNOWN` 或失败回执。

### P0：已有能力的稳定性优化

- [ ] 对话、模型和工具回合统一检查 session、workspace、plugin generation 和审批代次。恢复时先重读状态，再决定继续观察或结束。
- [ ] 项目变更统一使用修订摘要、原子写入和可回退差异。把 Linux 项目任务的 operation 与项目修订写入同一回执。
- [ ] 插件启用、停用、撤回和版本升级继续使用代次校验。后台任务与子 Agent 不继承前台插件试用和审批。
- [ ] 远端、SSH、Termux 和本地 Linux 继续保留独立 backend ID、凭据边界、取消句柄和恢复语义。
- [ ] 为工作台补充统一的计划卡、待办卡、作业卡和证据卡。计划本身不授予执行权限，执行仍走工具准入和审批。

### P1：Linux 开发能力扩展

- [ ] 为 `linux_project_task` 增加项目预设和可审计的 BUILD、TEST、DEBUG 参数模板。当前已绑定项目注册代次和项目 guest 根，模板与调试参数仍待实现。
- [ ] 将 GDB、GDBserver 和 strace 接入受限 DEBUG 任务，并记录调试通道、端口和退出原因。
- [ ] 设计安全的 `PACKAGE_MIRROR` 后端。没有固定镜像、证书和网络过滤证据前保持失败关闭。
- [ ] 为 rootfs 加入远程撤销目录、镜像升级、密钥轮换和旧版本回退演练。
- [ ] 评估 AVF 的设备矩阵、共享目录、网络和资源边界，未获得独立内核证据前继续保持适配器失败关闭。

## 每个待办的交付格式

每项改动都需要同时更新实现、契约测试、Android 或 Linux 验证入口和对应文档。记录提交、workspace、session、operation、rootfs 摘要、argv、cwd、网络策略、资源 profile、输出截断和证据路径。

本地验证使用 `tools/cordiact-linux all`、Linux runtime 定向测试和纯 JVM 入口。Android 编译、APK、模拟器和真机证据通过 GitHub Actions 获取。没有退出码、服务回执或设备记录的结果只能标记为 `NOT_RUN` 或 `UNKNOWN`。
