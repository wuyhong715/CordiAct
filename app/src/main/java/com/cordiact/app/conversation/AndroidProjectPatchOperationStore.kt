package com.cordiact.app.conversation

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.cordiact.core.development.AppliedPatchReviewEvidence
import com.cordiact.core.development.CodeReviewSnapshot
import com.cordiact.core.development.ProjectPatchAutomaticReview
import com.cordiact.core.development.ProjectPatchOperation
import com.cordiact.core.development.ProjectPatchOperationStore
import com.cordiact.core.development.ProjectPatchReviewState
import com.cordiact.core.development.ProjectPatchReviewStore
import com.cordiact.core.development.ProjectPatchState
import com.cordiact.core.development.SessionProjectSelection
import com.cordiact.model.providers.ConversationTurnService
import org.json.JSONObject

internal class AndroidProjectPatchOperationStore(
    private val database: () -> SQLiteDatabase,
) : ProjectPatchReviewStore {
    override fun insert(operation: ProjectPatchOperation) {
        require(operation.state == ProjectPatchState.PREPARED)
        val db = database()
        db.beginTransaction()
        try {
            val validOwner = db.rawQuery(
                "SELECT 1 FROM conversation_sessions s JOIN workspaces w ON w.workspace_id = s.workspace_id " +
                    "WHERE s.session_id = ? AND s.workspace_id = ? AND s.session_kind = 'USER' AND s.delegation_depth = 0 " +
                    "AND s.parent_session_id IS NULL AND s.session_archived_at IS NULL AND w.archived_at IS NULL",
                arrayOf(operation.sessionId, operation.workspaceId),
            ).use { it.moveToFirst() }
            check(validOwner) { "Project patch session is unavailable" }
            db.insertOrThrow(TABLE, null, ContentValues().apply {
                put("operation_id", operation.id)
                put("workspace_id", operation.workspaceId)
                put("session_id", operation.sessionId)
                put("project_id", operation.projectId)
                put("selection_id", operation.selectionId)
                put("path", operation.path)
                put("start_line", operation.line)
                put("expected_revision", operation.expectedRevision)
                put("result_digest", operation.resultDigest)
                put("old_text", operation.oldText)
                put("new_text", operation.newText)
                put("state", operation.state.name)
                put("created_at", operation.createdAtMillis)
                put("updated_at", operation.updatedAtMillis)
                put("result_revision", operation.resultRevision)
                put("reason", operation.reason)
            })
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun get(id: String): ProjectPatchOperation? = database().query(
        TABLE, COLUMNS, "operation_id = ?", arrayOf(id), null, null, null,
    ).use { if (it.moveToFirst()) it.operation() else null }

    override fun recent(workspaceId: String, sessionId: String, limit: Int): List<ProjectPatchOperation> {
        require(limit in 1..ProjectPatchOperationStore.MAX_RECENT_OPERATIONS)
        return database().query(
            TABLE, COLUMNS, "workspace_id = ? AND session_id = ?", arrayOf(workspaceId, sessionId),
            null, null, "created_at DESC, operation_id DESC", limit.toString(),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.operation()) } }
    }

    override fun transition(
        id: String,
        expected: ProjectPatchState,
        next: ProjectPatchState,
        updatedAtMillis: Long,
        resultRevision: String?,
        reason: String?,
    ): Boolean = database().update(TABLE, ContentValues().apply {
        put("state", next.name)
        put("updated_at", updatedAtMillis)
        put("result_revision", resultRevision)
        put("reason", reason)
        if (next.isTerminal) {
            putNull("old_text")
            putNull("new_text")
        }
    }, "operation_id = ? AND state = ?", arrayOf(id, expected.name)) == 1

    override fun interrupted(): List<ProjectPatchOperation> = database().query(
        TABLE, COLUMNS, "state IN (?, ?)",
        arrayOf(ProjectPatchState.WAITING_APPROVAL.name, ProjectPatchState.APPLYING.name),
        null, null, "updated_at, operation_id",
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.operation()) } }

    override fun expirePrepared(cutoffMillis: Long, updatedAtMillis: Long) {
        database().update(TABLE, ContentValues().apply {
            put("state", ProjectPatchState.STALE.name)
            put("updated_at", updatedAtMillis)
            put("reason", "Patch proposal expired")
            putNull("old_text")
            putNull("new_text")
        }, "state = ? AND created_at <= ?", arrayOf(ProjectPatchState.PREPARED.name, cutoffMillis.toString()))
    }

    override fun queueReview(selection: SessionProjectSelection, proof: AppliedPatchReviewEvidence, sourceReplyId: String): Boolean {
        require(sourceReplyId.isNotBlank() && proof.projectId == selection.projectId)
        return database().update(TABLE, ContentValues().apply {
            put("review_state", ProjectPatchReviewState.QUEUED.name)
            put("review_source_reply_id", sourceReplyId)
        }, "operation_id = ? AND workspace_id = ? AND session_id = ? AND project_id = ? " +
            "AND selection_id = ? AND path = ? AND expected_revision = ? AND result_revision = ? AND state = ? " +
            "AND review_state IS NULL AND EXISTS (SELECT 1 FROM conversation_messages " +
            "WHERE message_id = ? AND session_id = ? AND role = 'ASSISTANT')",
            arrayOf(proof.operationId, selection.workspaceId, selection.sessionId, proof.projectId, selection.selectionId,
                proof.path, proof.oldRevision, proof.newRevision, ProjectPatchState.APPLIED.name, sourceReplyId, selection.sessionId),
        ) == 1
    }

    override fun transitionReview(
        workspaceId: String, sessionId: String, operationId: String, expected: ProjectPatchReviewState,
        next: ProjectPatchReviewState, resultMessageId: String?,
    ): Boolean {
        require(when (expected) {
            ProjectPatchReviewState.QUEUED -> next in QUEUED_TRANSITIONS
            ProjectPatchReviewState.RUNNING -> next in RUNNING_TRANSITIONS
            else -> false
        })
        require((next == ProjectPatchReviewState.COMPLETED) == !resultMessageId.isNullOrBlank())
        return database().update(TABLE, ContentValues().apply {
            put("review_state", next.name)
            put("review_result_message_id", resultMessageId)
        }, "operation_id = ? AND workspace_id = ? AND session_id = ? AND review_state = ?",
            arrayOf(operationId, workspaceId, sessionId, expected.name)) == 1
    }

    override fun recoverInterruptedReviews() {
        val db = database()
        db.beginTransaction()
        try {
            val running = db.query(TABLE, COLUMNS, "review_state = ?", arrayOf(ProjectPatchReviewState.RUNNING.name),
                null, null, null).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.operation()) } }
            for (operation in running) {
                val sourceReplyId = checkNotNull(operation.automaticReview).sourceReplyId
                val saved = db.rawQuery(
                    "SELECT message_id, metadata_json FROM conversation_messages WHERE session_id = ? AND role = 'ASSISTANT' " +
                        "AND instr(metadata_json, ?) > 0 ORDER BY message_order DESC",
                    arrayOf(operation.sessionId, ConversationTurnService.APPLIED_PATCH_REVIEW_ORIGIN),
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val metadata = cursor.getString(1)
                        if (!ConversationTurnService.isAppliedPatchReview(metadata)) continue
                        val proof = CodeReviewSnapshot.restore(metadata) as? AppliedPatchReviewEvidence ?: continue
                        if (proof.operationId == operation.id && proof.projectId == operation.projectId &&
                            JSONObject(metadata).optString("source_reply_id") == sourceReplyId) return@use cursor.getString(0)
                    }
                    null
                }
                transitionReview(operation.workspaceId, operation.sessionId, operation.id, ProjectPatchReviewState.RUNNING,
                    if (saved == null) ProjectPatchReviewState.UNKNOWN else ProjectPatchReviewState.COMPLETED, saved)
            }
            db.execSQL("UPDATE $TABLE SET review_state = 'CANCELLED' WHERE review_state = 'QUEUED'")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun Cursor.operation() = ProjectPatchOperation(
        id = getString(0), workspaceId = getString(1), sessionId = getString(2), projectId = getString(3),
        selectionId = getString(4), path = getString(5), line = getInt(6), expectedRevision = getString(7),
        resultDigest = getString(8), oldText = getString(9), newText = getString(10),
        state = ProjectPatchState.valueOf(getString(11)), createdAtMillis = getLong(12), updatedAtMillis = getLong(13),
        resultRevision = getString(14), reason = getString(15),
        automaticReview = getString(16)?.let {
            ProjectPatchAutomaticReview(ProjectPatchReviewState.valueOf(it), getString(17), getString(18))
        },
    )

    companion object {
        private const val TABLE = "conversation_project_patch_operations"
        private val COLUMNS = arrayOf(
            "operation_id", "workspace_id", "session_id", "project_id", "selection_id", "path", "start_line",
            "expected_revision", "result_digest", "old_text", "new_text", "state", "created_at", "updated_at",
            "result_revision", "reason", "review_state", "review_source_reply_id", "review_result_message_id",
        )
        private val QUEUED_TRANSITIONS = setOf(ProjectPatchReviewState.RUNNING, ProjectPatchReviewState.CANCELLED)
        private val RUNNING_TRANSITIONS = setOf(ProjectPatchReviewState.COMPLETED, ProjectPatchReviewState.FAILED,
            ProjectPatchReviewState.CANCELLED, ProjectPatchReviewState.UNKNOWN)

        fun create(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE (
                operation_id TEXT PRIMARY KEY NOT NULL,
                workspace_id TEXT NOT NULL REFERENCES workspaces(workspace_id) ON DELETE CASCADE,
                session_id TEXT NOT NULL REFERENCES conversation_sessions(session_id) ON DELETE CASCADE,
                project_id TEXT NOT NULL,
                selection_id TEXT NOT NULL,
                path TEXT NOT NULL,
                start_line INTEGER NOT NULL CHECK (start_line > 0),
                expected_revision TEXT NOT NULL,
                result_digest TEXT NOT NULL,
                old_text TEXT,
                new_text TEXT,
                state TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                result_revision TEXT,
                reason TEXT,
                review_state TEXT,
                review_source_reply_id TEXT,
                review_result_message_id TEXT
            )""".trimIndent())
            db.execSQL("CREATE INDEX IF NOT EXISTS project_patch_operations_session ON $TABLE(session_id, workspace_id, created_at DESC, operation_id DESC)")
            db.execSQL("CREATE INDEX IF NOT EXISTS project_patch_operations_interrupted ON $TABLE(state, updated_at)")
        }

        fun addReviewColumns(db: SQLiteDatabase) {
            val names = db.rawQuery("PRAGMA table_info($TABLE)", null).use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getString(1)) }
            }
            for (column in listOf("review_state", "review_source_reply_id", "review_result_message_id")) {
                if (column !in names) db.execSQL("ALTER TABLE $TABLE ADD COLUMN $column TEXT")
            }
        }
    }
}
