# Codex 子 Agent 与 Git 管理设计

源码基线为 Codex `065e18b04021008e2e7d504db8dc50275f589f73`。本地增量继续使用 CordiAct 的会话、后台子 Agent、工作区和 JGit。原生 Codex 回合中的子 Agent 仍由 Codex 宿主管理。

## 子 Agent 按事件等待

Codex v2 将消息送达和触发新回合分为 `send_message` 和 `followup_task`。等待针对本回合的输入活动，区分邮箱、新用户输入与超时。控制层保存父子身份、邮箱及常驻槽位，线程离开内存后仍可恢复。 [等待实现](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/core/src/tools/handlers/multi_agents_v2/wait.rs) · [消息触发新回合](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/core/src/tools/handlers/multi_agents_v2/followup_task.rs) · [常驻控制](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/core/src/agent/control/residency.rs)

CordiAct 已有后台 run、结束通知、回合边界注入和续跑。首个改动修复 `wait_children` 的服务契约。显式目标必须属于调用会话，陌生 ID 和其他会话的 ID 获得相同错误。等待持有各目标在调用时的回合标记，任一目标结束即返回所有直系后台子 Agent 的当前状态。省略目标时关注当前正在执行的子任务。超时使用单调时钟，调用取消不取消子任务。

中途消息与续跑是不同动作。如果后续开放中途送达，子回合需定义可接收消息的工具轮边界，持久化发送者、接收者、顺序与回执。继续使用孩子自己的上下文，按原有策略限定工具和授权范围。把这些规则放进现有会话运行时。

## Git 工作区与基线

Codex 的工作区状态探测在同一个 Git 调用里观测 HEAD 和变更，并处理受仓库配置影响的执行面。联接 worktree 通过共享 Git 管理目录标识同一仓库，并验证登记和反向链接。独立基线可把执行环境内的改动归属到一个明确起点。 [状态探测](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/git-utils/src/status.rs#L42-L97) · [worktree 身份](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/git-utils/src/worktree.rs#L14-L90) · [基线](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/git-utils/src/baseline.rs#L180-L255)

CordiAct 的「Git 树」已有提交和分支。此次增加受管理 `memory/` 的本地状态，显示观测 HEAD、暂存、未暂存、未跟踪、冲突和路径。状态读取前后比较 HEAD。读取失败、HEAD 改变或文件比较需要 Git clean filter 时显示状态未知。列表有上限，也显示总路径数。客户端用 JGit 只读查询并跳过子模块，索引与文件保持原样。

项目级 Git 管理由显式项目绑定和独立 worktree 承载。后续先验证宿主与项目身份、记录完整基线 SHA，随后在同一 worktree 观测 Git 状态、补丁及验证回执。把此状态投影到 Android 时复用现有会话与 Job；命令和文件写入的权限由项目宿主负责。现有记忆仓库范围保持为 `memory/`。 [开发路线图](../roadmap.md)
