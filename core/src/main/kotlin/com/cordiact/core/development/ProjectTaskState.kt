package com.cordiact.core.development

enum class ProjectTaskState { ACTIVE, PAUSED, BUDGET_EXHAUSTED, COMPLETED, CANCELLED, EXPIRED }

data class ProjectTaskReceipt(
    val id: String,
    val workspaceId: String,
    val sessionId: String,
    val projectId: String,
    val selectionId: String,
    val plan: String,
    val paths: Set<String>,
    val applicationBudget: Int,
    val applicationsUsed: Int,
    val expiresAtMillis: Long,
    val processId: String,
    val state: ProjectTaskState,
) {
    val applicationsRemaining: Int get() = (applicationBudget - applicationsUsed).coerceAtLeast(0)

    internal fun belongsTo(selection: SessionProjectSelection): Boolean =
        workspaceId == selection.workspaceId && sessionId == selection.sessionId && projectId == selection.projectId &&
            selectionId == selection.selectionId
}

data class ProjectChangeReceipt(val id: String, val paths: List<String>, val state: ChangeSetState)

data class ProjectDevelopmentStatus(val task: ProjectTaskReceipt?, val changes: List<ProjectChangeReceipt>)
