# CordiAct Agent OS 与 Mission Workbench

本文把 Grok Build 的协作式构建体验、Claude Code Agent Teams 的团队原语、DeepSeek Harness 的插件边界和 Codex 的安全治理收敛成 CordiAct 的产品与运行时形态。它描述目标架构与当前首个实现切片，不能把尚未接入 Android 或尚未通过设备验证的能力显示成可用。

## 产品形态

CordiAct 的默认入口是 **Cordi 统筹者**。用户只描述目标，Cordi 负责理解、计划、调度、汇总和解释状态。实际工具动作由受策略约束的执行 Agent、工具插件或远端会话完成。

一次任务遵循：

```text
Mission → Plan → Run → Review → Apply
```

用户可以在运行中暂停、继续、停止或处理高风险审批。停止只阻止后续动作，不能把已经发生的外部副作用描述为已撤销。

### 运行模式

| 模式 | 适用任务 | 运行形态 |
|---|---|---|
| `Direct` | 单次查询、服务器维护、屏幕自动化、无障碍操作 | Cordi 选择一个工具链或执行 Agent，不创建完整团队 |
| `Team` | 开发、研究、测试、审查和多步骤交付 | Cordi 是 Lead，动态创建独立上下文的专长成员 |
| `Remote` | 需要 Node、子进程、完整 Harness 或长时间运行 | 手机保留身份、策略、审批和状态，远端负责执行 |

Team 的成员通过任务、结构化消息和版本化工件协作。父会话只接收摘要和引用，完整轨迹保留在子 Session 中。

## 全局架构

```text
Experience Plane
  Mission Home · Cordi Conversation · Team Board · Track · Artifacts · Approval · History
          │
Control Plane
  Workspace · Session Tree · Mission · Task Graph · Plugin Kernel · Policy · Consent
  Mailbox · Scheduler · Job Registry · Event Log · Audit · Recovery
          │
Execution Plane
  mobile-native · mobile-isolated-script · remote-mcp · mobile-cordis · harness-hosted
          │
Artifact Plane
  reports · patches · tests · screenshots · logs · evidence · Git/worktree
```

Control Plane 是本地最终参考监视器。插件不能自授予能力，远端返回不能直接变成本地设备动作，所有实际工具调用都重新经过本地 Policy Gate。

### 首个控制平面切片

`core.mission` 已提供以下不可变合同与内存参考实现：

- `MissionMode`、`MissionStatus`、`TaskStatus` 和 `AgentRole`
- Mission 预算、revision 和 Plan→Run 状态迁移
- DAG 依赖校验、环检测、任务 claim、lease、heartbeat 和过期拒绝
- `ArtifactRef`，使用 SHA-256、任务归属和 Workspace 作用域
- `EventEnvelope`，包含序列号、因果引用、策略结果和 payload 引用
- `CordiCoordinatorPlugin`，通过受保护插件生命周期暴露协调服务
- Mission 工具桥接 `create_mission`、`propose_plan`、`start_mission`、`claim_mission_task`、`heartbeat_mission_task`、`transition_mission_task`、`mission_status`、`mission_tasks`、`mission_artifacts` 和 `mission_events`。这些工具只改变受 lease/revision 保护的控制平面状态，实际设备、命令和网络执行仍由后续 Team/Job 适配器负责

`InMemoryCordiCoordinator` 负责控制平面规则，Android 通过 `AndroidMissionStateStore` 提供有界、原子替换的恢复快照。高容量 Mission 历史仍适合后续迁移到独立 SQLite 表。

## Agent Team 原语

统一子 Agent 运行时提供：

```text
spawn(clean_context)
fork(last_complete_turn)
send_message(queue_only)
followup_task(trigger_when_idle)
wait
interrupt
close
```

默认最大委派深度为 1。角色只能收窄父权限，子 Agent 的能力是父级能力、作用域和数据类别的交集。任务领取使用 lease 和 heartbeat，避免重复执行。大文本进入 Artifact Store，通过引用和分页读取。

## 插件合同

`UnifiedPluginManifest` 把工具、命令、模型 Provider、搜索 Provider、MCP、Agent Profile、Workflow、UI Lens、Artifact Renderer 和设备能力放进同一贡献模型。Manifest 声明：

- `id`、版本、API 版本和依赖
- `mobile-native`、`mobile-isolated-script`、`remote-mcp`、`mobile-cordis` 或 `harness-hosted` 执行目标
- 请求能力、Workspace 作用域、数据类别和风险等级
- 贡献类型、配置 Schema、签名和保护级别

Manifest 是声明，不是授权。未知能力、未知目标、未经验证的 Cordis 签名、受保护命名空间和能力不足的贡献都 fail-closed。`mobile-cordis` 只能映射到隔离运行目标，不能回退到宿主进程内执行。

Android 按工具注册的实际作用域查询准入。全局内置插件和 MCP 使用持久生命周期与当前运行状态，声明包查询精确工作区的实时准入，会话试用查询精确会话。各路径负责自己的安装事务、批准和恢复。`plugin_manager list` 和插件诊断区分启用意图与实际运行。诊断使用被动观测。

工作区声明包、可信内核与 MCP 每次新启动都分配进程运行代次。审批和调用继续绑定宿主实际发布的注册，目录或诊断中的代次仅用于观察。同一制品重新启用后，旧调用仍持有旧的注册。Mission 协调器在其内核实例成功启动时发布工具组，撤回先关闭旧组的准入，再注销注册。

有界包脚本沿用 Android 隔离服务，通过 `mobile-isolated-script` 描述。HTTP MCP 以 `remote-mcp` 描述，现有连接配置保留在生命周期存储。Harness 与通用 Cordis 的接入条件见后续阶段。

## 安全与恢复不变量

- 每次调用都重新检查 Workspace、Session、能力、风险、预算、目标和 revision。
- 审批等待期间 revision 变化会使旧请求失效。
- 插件停用或代次撤回会阻断新调用并清理注册。
- 进程被杀死、Doze、断网和远端失联产生 `ABORTED`、`UNKNOWN` 或待对账状态。
- Job、Session、Task、Artifact 和事件都带明确 owner，禁止跨 Workspace 引用。
- 所有计划、授权、执行、结果、错误和恢复写入追加式审计记录。

## 分期实现

1. **控制平面合同** 已完成 Mission、Task、Artifact、Event 和统一插件 Manifest 的 JVM 切片。
2. **Android 适配** 接入 Mission/Task/Artifact 持久化、Plugin Kernel 装配和前台 Job Registry。
3. **Team 工作台** 增加 Mission Home、Team Board、任务状态、预算、事件轨道和 Artifact Shelf。
4. **插件生态** 接入签名 Manifest、MCP 原子换代、Agent Profile、Workflow 和兼容性矩阵。
5. **Remote Lane** 完成 Gateway 认证、重连、取消、背压、远端错误和本地二次授权。
6. **Mobile Cordis** 只有在隔离服务、能力代理、资源限制、恢复和真机证据全部通过后开放。

完整 Android 编译、APK、模拟器和真机验证通过 GitHub Actions 完成。本地不打包 APK。
