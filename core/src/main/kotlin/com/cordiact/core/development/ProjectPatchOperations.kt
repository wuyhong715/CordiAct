package com.cordiact.core.development

enum class ProjectPatchState {
    PREPARED,
    WAITING_APPROVAL,
    APPLYING,
    APPLIED,
    REJECTED,
    STALE,
    CANCELLED,
    FAILED,
    UNKNOWN;

    val isTerminal: Boolean
        get() = this != PREPARED && this != WAITING_APPROVAL && this != APPLYING
}

enum class ProjectPatchReviewState { QUEUED, RUNNING, COMPLETED, FAILED, CANCELLED, UNKNOWN }

data class ProjectPatchAutomaticReview(
    val state: ProjectPatchReviewState,
    val sourceReplyId: String,
    val resultMessageId: String?,
)

data class ProjectPatchOperation(
    val id: String,
    val workspaceId: String,
    val sessionId: String,
    val projectId: String,
    val selectionId: String,
    val path: String,
    val line: Int,
    val expectedRevision: String,
    val resultDigest: String,
    val oldText: String?,
    val newText: String?,
    val state: ProjectPatchState,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val resultRevision: String? = null,
    val reason: String? = null,
    val automaticReview: ProjectPatchAutomaticReview? = null,
)

/** Durable receipt store. Terminal transitions erase the proposed edit fragments. */
interface ProjectPatchOperationStore {
    fun insert(operation: ProjectPatchOperation)
    fun get(id: String): ProjectPatchOperation?

    /** A session's newest operations first, ordered by creation time and then operation ID descending. */
    fun recent(workspaceId: String, sessionId: String, limit: Int): List<ProjectPatchOperation>
    fun transition(
        id: String,
        expected: ProjectPatchState,
        next: ProjectPatchState,
        updatedAtMillis: Long,
        resultRevision: String? = null,
        reason: String? = null,
    ): Boolean

    /** Operations that may need reconciliation at startup, before any turn starts. */
    fun interrupted(): List<ProjectPatchOperation>

    /** Marks PREPARED operations at or before the cutoff stale and erases their edit fragments. */
    fun expirePrepared(cutoffMillis: Long, updatedAtMillis: Long)

    companion object { const val MAX_RECENT_OPERATIONS = 20 }
}

interface ProjectPatchReviewStore : ProjectPatchOperationStore {
    fun queueReview(selection: SessionProjectSelection, proof: AppliedPatchReviewEvidence, sourceReplyId: String): Boolean
    fun transitionReview(
        workspaceId: String, sessionId: String, operationId: String, expected: ProjectPatchReviewState,
        next: ProjectPatchReviewState, resultMessageId: String? = null,
    ): Boolean
    fun recoverInterruptedReviews()
}
