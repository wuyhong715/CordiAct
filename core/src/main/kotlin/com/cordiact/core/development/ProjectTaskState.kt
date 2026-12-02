package com.cordiact.core.development

enum class ProjectTaskState { ACTIVE, PAUSED, BUDGET_EXHAUSTED, COMPLETED, CANCELLED, EXPIRED }

data class ProjectTaskVerification(val entry: String, val revision: String, val status: String)

data class ProjectTaskReceipt(
    val id: String,
    val workspaceId: String,
    val sessionId: String,
    val projectId: String,
    val selectionId: String,
    val plan: String,
    val paths: Set<String>,
    val verificationEntry: String?,
    val applicationBudget: Int,
    val applicationsUsed: Int,
    val verificationsUsed: Int,
    val expiresAtMillis: Long,
    val processId: String,
    val state: ProjectTaskState,
    val latestVerification: ProjectTaskVerification? = null,
) {
    val applicationsRemaining: Int get() = (applicationBudget - applicationsUsed).coerceAtLeast(0)
    val verificationBudget: Int get() = if (verificationEntry == null) 0 else applicationBudget + 2

    internal fun belongsTo(selection: SessionProjectSelection): Boolean =
        workspaceId == selection.workspaceId && sessionId == selection.sessionId && projectId == selection.projectId &&
            selectionId == selection.selectionId
}

data class ProjectChangeReceipt(val id: String, val paths: List<String>, val state: ChangeSetState)

data class ProjectDevelopmentStatus(val task: ProjectTaskReceipt?, val changes: List<ProjectChangeReceipt>)
