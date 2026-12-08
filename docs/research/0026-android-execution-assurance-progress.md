# Android 任务运行保障：首批实施（2026-11-17）

基线 main fc605a0，前台实施，未提交/推送/打包。工作目录 /workspace/CordiAct。

## 已实现
- core/jobs/ExecutionPresence.kt：独立于持久化生命周期的进程内执行阶段，按来源合并；来源清空不会清除其他来源，前台资格显式表达。
- ExecutionPresenceHost：统一 Job/自动化投影；标准低重要性通知、点击回主界面、锁屏通用文案。前台服务请求失败时降级普通通知（请求被接受不等于服务已成功启动）。
- AutomationTaskRuntime：准备、模型、工具执行阶段发布，finally 清理；异常 sessionId 进入失败处理。
- AgentExecutionManager 不再独立停止整个服务，交由统一投影仲裁。
- AgentExecutionService：通知返回入口和锁屏脱敏；API35 timeout 停止服务，不重放外部动作；停止使用 startService 发送 STOP；移除旧固定30分钟 wake lock，不以 CPU 锁代替执行窗口。

## 边界和待办
- 现有持久化 TaskRunState 和 recoverInterrupted 复用，未新增安全自动续跑、租约、幂等回执。
- 自动化任务仍依赖现有 WorkManager 窗口，不宣称 dataSync FGS 资格；既有 Job 路径仍沿用前台服务，下一阶段须按工作类型审计资格。
- 等待审批阶段枚举已定义，尚未连接审批生命周期；不能把它当已支持。
- timeout 只停止服务，不意味着底层任务已安全取消或保存检查点。未做超时后的重启抑制及运行条件状态反馈。
- 当前 compileSdk35，未接 Android Live Updates、OEM 岛/云；未引入厂商或推送 SDK。
- 暂无通知内敏感操作，只有打开主界面，不绕过审批。
- 未做 APK/CI/真机验收；后台、锁屏、通知拒绝、FGS超时需要后续真机验证。

## 验证
- `cd /workspace/.verify-integration && sh gradlew :core:test --tests '*ExecutionPresenceTest' --tests '*AutomationServiceTest' --console=plain`：3+13测试通过。
- `cd /workspace/CordiAct && sh /workspace/spike/local_compile.sh`：App Kotlin编译通过，不构建APK。
- `git diff --check` 通过。

## 第二批：审批边界与超时抑制
- ObservingApprovalGateway 委托真实网关，不改变审批结果；同步工具派发期间的 requestApproval 发布 WAITING_USER，结束/异常回到 TOOL，再回 MODEL。ThreadLocal 只归属同步线程，不猜测跨线程归属；自动审批瞬时决策也经过该边界，不等于一定在等人工。
- FGS timeout 持久化阻止再次拉起；普通状态更新不解除，实际 MainActivity.onResume 才解除。通知显示额度耗尽提示；即使通知发布失败也 finally 停止服务。
- 这不是底层 Job 的取消/检查点保障，也未实现跨进程任务租约；超时标记不承诺系统预算已经恢复。
- 针对性测试共21项通过（审批观察4、审批队列回归1、执行状态3、自动化13）。App Kotlin编译通过；无APK/真机验收。

## 第三批：持久化工具执行边界
- AutomationRun 添加可选 executionCheckpoint，旧存储无字段仍可读取；存储执行阶段、时间及随机工具边界 token，不存工具参数/密钥/模型输出。
- claim 写 PREPARING；MODEL/TOOL/WAITING_USER 阶段真实写盘，重复阶段不重复写。
- 工具调用前 beginTool 持久化 pending token，写盘失败不执行工具；同步派发正常返回后 completeTool 清除 token（只证明派发返回，非外部成功收据）。抛错保留 token，禁止直接跳回 MODEL 或将任务标为成功。
- recoverInterrupted 对未结工具明确记 external effects unknown/do not replay，保留 token，不重新排队。进程中异常结束的任务同样保留未知外部效果诊断。
- 取消与派发返回竞争时允许记录已有工具返回，但不复活 CANCELLED 状态。未实现 exactly-once、跨进程租约、工具专属幂等键或自动安全续跑。
- 新增2项服务测试验证重开存储/中断恢复、token校验、未结边界成功门禁及取消竞争；相关测试共23项曾通过，最后修改后重新验证自动化15项及App Kotlin编译。

## PR与第四批：运行时独占所有权
- PR #79，分支 feat/android-execution-assurance；首提交3acb3f3远端CI已成功，Android build首次查询仍在运行。
- AutomationExecutionLease 使用 FileChannel.tryLock，运行时读取任务快照/中断恢复前获取，进程生命周期内持有；失败关闭文件句柄，进程死亡由OS释放，不使用过期时间偷锁，不删除锁文件。
- 该锁保护采用同一路径的Android任务运行时，不能约束绕过它的独立AutomationService写入者，也不是工具端幂等/执行一次保证。
- 独占/释放测试与自动化15项共16项通过；App Kotlin编译与diff检查通过。未做独立子进程崩溃释放或真机验收。

## 第五批：后台资格及真实服务回执（PR79合并后）
- 分支feat/android-runtime-conditions，基线main 02b7c76，本批尚未提交推送。
- 当前SHELL/SSH/TERMUX/SUBAGENT JobKind以及前台 Linux 命令均不能证明dataSync资格，不再无差别启动dataSync服务；显式后台 Linux BUILD/TEST/DEBUG 任务通过独立的 snapshot 资格函数进入现有用户可见窗口。该资格不改变 Job 的状态语义，也不允许未知结果自动重放。
- ForegroundReceiptGate区分REQUESTED/ACTIVE/REJECTED/TIMED_OUT/STOPPED；只有startForeground返回后才确认ACTIVE，过期requestId回执不能复活已停止请求；启动拒绝不随状态更新反复重试，实际用户回到前台才允许重新请求。
- ExecutionPresenceHost.conditions暴露StateFlow，包括前台回执、通知是否允许、资格与预算阻塞；通知允许不等于已展示。不含网络/锁屏状态，UI未消费该flow，OEM联动仍未实现。
- 未收到服务回执的REQUESTED超时检测尚待补充；现有工作类型不获资格，正常运行走普通通知路径。
- 6项策略/回执/投影测试通过；App Kotlin编译通过；无APK/真机验收。

## 第六批：请求超时与设备条件采样
- FGS请求10秒未收到成功/失败回执转START_TIMEOUT，停止服务并阻止状态更新自动重试；旧超时回调/迟到回执不能影响新requestId，用户回到前台可重试。此为应用侧检测，不延长Android系统自己的FGS时限。
- 有活动任务时注册默认网络回调、屏幕/解锁/省电广播，结束后注销；conditions记录网络validated、设备锁定、省电、后台受限及采样时间，读取失败为null，不把条件直接改写成任务失败。网络validated不是模型服务可达性。
- 新增ACCESS_NETWORK_STATE普通权限，不弹权限申请。后台受限仅随这些事件/状态更新采样，非持续实时监视；条件flow尚未接UI。
- 7项策略/回执/投影测试通过，App Kotlin编译及diff检查通过；尚无Android回调生命周期/真机验证。
