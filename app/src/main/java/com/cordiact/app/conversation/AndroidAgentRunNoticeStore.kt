package com.cordiact.app.conversation

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.cordiact.core.subagent.ChildNotice
import com.cordiact.core.subagent.ChildRunState

/** Durable outbox for every background-child attempt, including multiple attempts per Session. */
internal object AndroidAgentRunNoticeStore {
    fun create(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE_AGENT_RUN_NOTICES (
            notice_id TEXT PRIMARY KEY NOT NULL,
            parent_session_id TEXT NOT NULL REFERENCES $TABLE_SESSIONS(session_id) ON DELETE CASCADE,
            child_session_id TEXT NOT NULL REFERENCES $TABLE_SESSIONS(session_id) ON DELETE CASCADE,
            label TEXT NOT NULL,
            state TEXT NOT NULL,
            summary TEXT NOT NULL,
            body TEXT,
            acknowledged INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL
        )""".trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS conversation_agent_run_notices_pending ON $TABLE_AGENT_RUN_NOTICES(parent_session_id,acknowledged,created_at)")
    }

    fun insert(db: SQLiteDatabase, notice: ChildNotice, createdAtMillis: Long, acknowledged: Boolean = false) {
        db.insertWithOnConflict(TABLE_AGENT_RUN_NOTICES, null, ContentValues().apply {
            put("notice_id", notice.id)
            put("parent_session_id", notice.parentSessionId)
            put("child_session_id", notice.childSessionId)
            put("label", notice.label)
            put("state", notice.state.name)
            put("summary", notice.summary)
            put("body", notice.body)
            put("acknowledged", if (acknowledged) 1 else 0)
            put("created_at", createdAtMillis)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun pending(db: SQLiteDatabase): List<ChildNotice> = db.query(
        TABLE_AGENT_RUN_NOTICES,
        arrayOf("notice_id", "parent_session_id", "child_session_id", "label", "state", "summary", "body"),
        "acknowledged = 0", null, null, null, "created_at ASC",
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toNotice()) } }

    fun acknowledgeChild(db: SQLiteDatabase, childSessionId: String) {
        db.update(TABLE_AGENT_RUN_NOTICES, ContentValues().apply { put("acknowledged", 1) },
            "child_session_id = ?", arrayOf(childSessionId))
    }

    fun acknowledge(db: SQLiteDatabase, parentSessionId: String, ids: List<String>) {
        if (ids.isEmpty()) return
        val args = Array(ids.size + 1) { index -> if (index == 0) parentSessionId else ids[index - 1] }
        val placeholders = ids.joinToString(",") { "?" }
        db.update(TABLE_AGENT_RUN_NOTICES, ContentValues().apply { put("acknowledged", 1) },
            "parent_session_id = ? AND notice_id IN ($placeholders)", args)
    }

    private fun Cursor.toNotice() = ChildNotice(
        id = getString(0),
        parentSessionId = getString(1),
        childSessionId = getString(2),
        label = getString(3),
        state = runCatching { ChildRunState.valueOf(getString(4)) }.getOrDefault(ChildRunState.UNTRACKED),
        summary = getString(5),
        body = if (isNull(6)) null else getString(6),
    )
}
