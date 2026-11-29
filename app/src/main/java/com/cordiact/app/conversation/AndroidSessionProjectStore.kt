package com.cordiact.app.conversation

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.cordiact.core.development.ProjectInstructionRevision
import com.cordiact.core.development.RepositoryInstruction
import com.cordiact.core.development.SessionProjectSelection
import com.cordiact.core.development.SessionProjectStore
import org.json.JSONArray
import org.json.JSONObject

internal class AndroidSessionProjectStore(private val database: () -> SQLiteDatabase) : SessionProjectStore {
    override fun selection(sessionId: String): SessionProjectSelection? = database().query(
        TABLE, arrayOf("workspace_id", "project_id", "cwd", "trust_instructions", "instructions", "selection_id"),
        "session_id = ?", arrayOf(sessionId), null, null, null,
    ).use { row ->
        if (!row.moveToFirst()) return@use null
        val revisions = JSONArray(row.getString(4))
        SessionProjectSelection(row.getString(0), sessionId, row.getString(1), row.getString(2), row.getInt(3) != 0,
            List(revisions.length()) { index ->
                val entry = revisions.getJSONObject(index)
                ProjectInstructionRevision(entry.getString("path"), entry.takeUnless { it.isNull("revision") }?.getString("revision"),
                    RepositoryInstruction.Status.valueOf(entry.getString("status")))
            }, row.getString(5))
    }

    override fun save(binding: SessionProjectSelection) {
        val db = database()
        db.beginTransaction()
        try {
            val valid = db.rawQuery(
                "SELECT 1 FROM conversation_sessions s JOIN workspaces w ON w.workspace_id = s.workspace_id " +
                    "WHERE s.session_id = ? AND s.workspace_id = ? AND s.session_kind = 'USER' AND " +
                    "s.session_archived_at IS NULL AND w.archived_at IS NULL",
                arrayOf(binding.sessionId, binding.workspaceId),
            ).use { it.moveToFirst() }
            check(valid) { "Project session is unavailable" }
            val revisions = JSONArray()
            binding.approvedInstructions.forEach { source ->
                revisions.put(JSONObject().put("path", source.path).put("revision", source.revision ?: JSONObject.NULL)
                    .put("status", source.status.name))
            }
            val values = ContentValues().apply {
                put("session_id", binding.sessionId)
                put("workspace_id", binding.workspaceId)
                put("project_id", binding.projectId)
                put("cwd", binding.cwd)
                put("trust_instructions", binding.trustInstructions)
                put("instructions", revisions.toString())
                put("selection_id", binding.selectionId)
            }
            check(db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    override fun remove(sessionId: String) {
        database().delete(TABLE, "session_id = ?", arrayOf(sessionId))
    }

    companion object {
        private const val TABLE = "conversation_session_projects"

        fun create(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE (
                session_id TEXT PRIMARY KEY REFERENCES conversation_sessions(session_id) ON DELETE CASCADE,
                workspace_id TEXT NOT NULL REFERENCES workspaces(workspace_id) ON DELETE CASCADE,
                project_id TEXT NOT NULL,
                cwd TEXT NOT NULL,
                trust_instructions INTEGER NOT NULL CHECK (trust_instructions IN (0, 1)),
                instructions TEXT NOT NULL,
                selection_id TEXT NOT NULL
            )""".trimIndent())
        }
    }
}
