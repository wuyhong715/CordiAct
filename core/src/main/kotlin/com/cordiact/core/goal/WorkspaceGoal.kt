package com.cordiact.core.goal

import java.util.UUID

enum class GoalState { ACTIVE, PAUSED, COMPLETED, ARCHIVED }

/** Frozen when a foreground turn reads the current objective. */
data class GoalTurnReference(val workspaceId: String, val goalId: String, val revision: Long, val sessionId: String)

data class WorkspaceGoal(
    val id: String,
    val workspaceId: String,
    val objective: String,
    val state: GoalState,
    val sessionIds: Set<String>,
    val revision: Long,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
)

interface WorkspaceGoalStore {
    fun current(workspaceId: String): WorkspaceGoal?
    fun insert(goal: WorkspaceGoal): Boolean
    fun update(expectedRevision: Long, goal: WorkspaceGoal): Boolean
}

/** The caller supplies admission against the persisted session, for reads as well as edits. */
class WorkspaceGoals(
    private val store: WorkspaceGoalStore,
    private val isOpenUserSession: (workspaceId: String, sessionId: String) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun current(workspaceId: String, sessionId: String): WorkspaceGoal? {
        check(isOpenUserSession(workspaceId, sessionId)) { "当前会话无法访问工作区目标" }
        return store.current(workspaceId)
    }

    fun activeForTurn(workspaceId: String, sessionId: String): WorkspaceGoal? {
        if (!isOpenUserSession(workspaceId, sessionId)) return null
        return store.current(workspaceId)?.takeIf { it.state == GoalState.ACTIVE && sessionId in it.sessionIds }
    }

    fun create(workspaceId: String, sessionId: String, objective: String): WorkspaceGoal {
        check(current(workspaceId, sessionId) == null) { "请在目标面板编辑或归档当前目标" }
        val time = now()
        val goal = WorkspaceGoal(UUID.randomUUID().toString(), workspaceId, checkedObjective(objective),
            GoalState.ACTIVE, setOf(sessionId), 1, time, time)
        check(store.insert(goal)) { "工作区已有当前目标，请重新打开目标面板" }
        return goal
    }

    fun transition(goal: WorkspaceGoal, sessionId: String, state: GoalState): WorkspaceGoal =
        change(goal, sessionId) { current ->
            val valid = when (state) {
                GoalState.ACTIVE -> current.state == GoalState.PAUSED
                GoalState.PAUSED -> current.state == GoalState.ACTIVE
                GoalState.COMPLETED -> current.state == GoalState.ACTIVE || current.state == GoalState.PAUSED
                GoalState.ARCHIVED -> true
            }
            check(valid) { "当前目标状态无法执行此操作" }
            current.copy(state = state)
        }

    fun edit(goal: WorkspaceGoal, sessionId: String, objective: String): WorkspaceGoal =
        change(goal, sessionId) { current ->
            check(current.state != GoalState.COMPLETED) { "请归档已完成的目标，再新建目标" }
            current.copy(objective = checkedObjective(objective))
        }

    fun link(goal: WorkspaceGoal, sessionId: String): WorkspaceGoal =
        change(goal, sessionId) { current ->
            check(current.state != GoalState.COMPLETED) { "目标已完成" }
            current.copy(sessionIds = current.sessionIds + sessionId)
        }

    private fun change(goal: WorkspaceGoal, sessionId: String, apply: (WorkspaceGoal) -> WorkspaceGoal): WorkspaceGoal {
        val current = checkNotNull(current(goal.workspaceId, sessionId)) { "当前没有工作区目标" }
        check(current.id == goal.id && current.revision == goal.revision) { "目标已更新，请重新打开目标面板" }
        val updated = apply(current).copy(revision = current.revision + 1, updatedAtMillis = now())
        check(store.update(current.revision, updated)) { "目标已更新，请重新打开目标面板" }
        return updated
    }

    private fun checkedObjective(value: String): String = value.trim().also {
        require(it.isNotEmpty() && it.length <= MAX_OBJECTIVE_LENGTH) { "目标需要 1–$MAX_OBJECTIVE_LENGTH 个字符" }
    }

    companion object {
        const val MAX_OBJECTIVE_LENGTH = 4_000
    }
}
