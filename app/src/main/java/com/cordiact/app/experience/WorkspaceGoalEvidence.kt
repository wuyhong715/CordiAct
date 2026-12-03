package com.cordiact.app.experience

import com.cordiact.app.CordiActApplication
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.goal.WorkspaceGoal

/** Read the original activity receipts of explicitly linked sessions. */
internal fun workspaceGoalEvidence(app: CordiActApplication, goal: WorkspaceGoal): List<String> {
    val workspace = goal.workspaceId
    val linked = goal.sessionIds.flatMap { id ->
        runCatching {
            val session = app.sessions.getSession(id)
                ?.takeIf { it.workspaceId == workspace && it.kind == SessionKind.USER && it.archivedAtMillis == null }
                ?: return@runCatching emptyList()
            val task = runCatching {
                val selection = app.conversationCatalog.sessionProjects.status(workspace, id).selection
                selection?.let { app.conversationCatalog.projectChangeSets?.developmentStatus(it)?.task }
            }.getOrNull()
            val jobs = app.conversationCatalog.jobRegistry.list(id)
            val agents = sessionAgentActivity(app, id)
            if (task == null && jobs.isEmpty() && agents.isEmpty()) return@runCatching emptyList()
            buildList {
                add(session.title.ifBlank { "关联会话" })
                task?.let { receipt ->
                    add("项目任务 ${receipt.id.take(8)} · 剩余应用 ${receipt.applicationsRemaining}")
                    receipt.latestVerification?.let { verification ->
                        add("验证记录 ${verification.status} · ${verification.entry} · 修订 ${verification.revision.take(12)}")
                    }
                }
                agents.take(5).forEach { add("子 Agent ${it.title} · ${it.status}") }
                jobs.take(5).forEach { add("后台任务 ${it.label} · ${it.state.name.lowercase()}") }
            }
        }.getOrDefault(emptyList())
    }
    return (app.goalStore.activity(goal) + linked).take(30)
}
