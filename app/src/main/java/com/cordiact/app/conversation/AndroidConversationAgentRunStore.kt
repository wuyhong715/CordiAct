package com.cordiact.app.conversation

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.cordiact.core.subagent.AgentRunRecord
import com.cordiact.core.subagent.AgentRunStore
import com.cordiact.core.subagent.ChildRunState

internal class AndroidConversationAgentRunStore(private val database: SQLiteOpenHelper) : AgentRunStore {
    private val readableDatabase get() = database.readableDatabase
    private val writableDatabase get() = database.writableDatabase

    override fun put(run: AgentRunRecord) {
        val values = ContentValues().apply {
            put(COL_RUN_SESSION_ID, run.sessionId)
            put(COL_RUN_PARENT_SESSION_ID, run.parentSessionId)
            put(COL_RUN_LABEL, run.label)
            put(COL_RUN_STATE, run.state.name)
            put(COL_RUN_STARTED_AT, run.startedAtMillis)
            put(COL_RUN_DIAGNOSTIC, run.diagnostic)
        }
        writableDatabase.insertWithOnConflict(
            TABLE_AGENT_RUNS, null, values, SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    override fun updateState(sessionId: String, state: ChildRunState, diagnostic: String?) {
        val values = ContentValues().apply {
            put(COL_RUN_STATE, state.name)
            put(COL_RUN_DIAGNOSTIC, diagnostic)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.update(TABLE_AGENT_RUNS, values, "$COL_RUN_SESSION_ID = ?", arrayOf(sessionId))
            if (state == ChildRunState.CLOSED) AndroidParentAgentInbox.discardQueued(db, sessionId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun runOf(sessionId: String): AgentRunRecord? = readableDatabase.query(
        TABLE_AGENT_RUNS, RUN_COLUMNS, "$COL_RUN_SESSION_ID = ?", arrayOf(sessionId),
        null, null, null,
    ).use { c -> if (c.moveToNext()) c.toAgentRun() else null }

    override fun runsOf(parentSessionId: String): List<AgentRunRecord> = readableDatabase.query(
        TABLE_AGENT_RUNS, RUN_COLUMNS, "$COL_RUN_PARENT_SESSION_ID = ?", arrayOf(parentSessionId),
        null, null, "$COL_RUN_STARTED_AT ASC",
    ).use { c -> buildList { while (c.moveToNext()) add(c.toAgentRun()) } }

    /**
     * Anything still RUNNING belongs to a process that is gone.
     *
     * There is exactly one app process, so at startup no run can legitimately be running yet.
     * Without this a child killed with the app would read as RUNNING forever and the parent would
     * wait on it indefinitely.
     */
    override fun abortRunning(): List<AgentRunRecord> {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val running = db.query(
                TABLE_AGENT_RUNS, RUN_COLUMNS, "$COL_RUN_STATE = ?", arrayOf(ChildRunState.RUNNING.name),
                null, null, "$COL_RUN_STARTED_AT ASC",
            ).use { c -> buildList { while (c.moveToNext()) add(c.toAgentRun()) } }
            running.forEach { record ->
                val values = ContentValues().apply {
                    put(COL_RUN_STATE, ChildRunState.ABORTED.name)
                    put(
                        COL_RUN_DIAGNOSTIC,
                        record.diagnostic ?: "the app was closed while this task was running",
                    )
                }
                db.update(
                    TABLE_AGENT_RUNS, values, "$COL_RUN_SESSION_ID = ?", arrayOf(record.sessionId),
                )
            }
            db.setTransactionSuccessful()
            return running.map { it.copy(state = ChildRunState.ABORTED) }
        } finally {
            db.endTransaction()
        }
    }

    private fun Cursor.toAgentRun() = AgentRunRecord(
        sessionId = getString(getColumnIndexOrThrow(COL_RUN_SESSION_ID)),
        parentSessionId = getString(getColumnIndexOrThrow(COL_RUN_PARENT_SESSION_ID)),
        label = getString(getColumnIndexOrThrow(COL_RUN_LABEL)),
        state = runCatching {
            ChildRunState.valueOf(getString(getColumnIndexOrThrow(COL_RUN_STATE)))
        }.getOrDefault(ChildRunState.UNTRACKED),
        startedAtMillis = getLong(getColumnIndexOrThrow(COL_RUN_STARTED_AT)),
        diagnostic = getColumnIndex(COL_RUN_DIAGNOSTIC)
            .takeIf { it >= 0 && !isNull(it) }
            ?.let { getString(it) },
    )
}
