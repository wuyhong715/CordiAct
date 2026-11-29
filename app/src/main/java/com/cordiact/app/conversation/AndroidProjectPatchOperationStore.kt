package com.cordiact.app.conversation

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.cordiact.core.development.ProjectPatchOperation
import com.cordiact.core.development.ProjectPatchOperationStore
import com.cordiact.core.development.ProjectPatchState

internal class AndroidProjectPatchOperationStore(
    private val database: () -> SQLiteDatabase,
) : ProjectPatchOperationStore {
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

    private fun Cursor.operation() = ProjectPatchOperation(
        id = getString(0), workspaceId = getString(1), sessionId = getString(2), projectId = getString(3),
        selectionId = getString(4), path = getString(5), line = getInt(6), expectedRevision = getString(7),
        resultDigest = getString(8), oldText = getString(9), newText = getString(10),
        state = ProjectPatchState.valueOf(getString(11)), createdAtMillis = getLong(12), updatedAtMillis = getLong(13),
        resultRevision = getString(14), reason = getString(15),
    )

    companion object {
        private const val TABLE = "conversation_project_patch_operations"
        private val COLUMNS = arrayOf(
            "operation_id", "workspace_id", "session_id", "project_id", "selection_id", "path", "start_line",
            "expected_revision", "result_digest", "old_text", "new_text", "state", "created_at", "updated_at",
            "result_revision", "reason",
        )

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
                reason TEXT
            )""".trimIndent())
            db.execSQL("CREATE INDEX IF NOT EXISTS project_patch_operations_session ON $TABLE(session_id, workspace_id, created_at DESC, operation_id DESC)")
            db.execSQL("CREATE INDEX IF NOT EXISTS project_patch_operations_interrupted ON $TABLE(state, updated_at)")
        }
    }
}
