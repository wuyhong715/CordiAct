package com.cordiact.app.conversation

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.cordiact.core.subagent.AgentRunRecord
import com.cordiact.core.subagent.AgentRunStore
import com.cordiact.core.subagent.ChildNotice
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
            putNotice(run.notice, run.noticeAcknowledged)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict(TABLE_AGENT_RUNS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            run.notice?.let { notice -> AndroidAgentRunNoticeStore.insert(db, notice, run.startedAtMillis, run.noticeAcknowledged) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun updateState(sessionId: String, state: ChildRunState, diagnostic: String?) {
        updateState(sessionId, state, diagnostic, null)
    }

    override fun updateState(sessionId: String, state: ChildRunState, diagnostic: String?, notice: ChildNotice?) {
        val values = ContentValues().apply {
            put(COL_RUN_STATE, state.name)
            put(COL_RUN_DIAGNOSTIC, diagnostic)
            notice?.let { putNotice(it, false) }
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.update(TABLE_AGENT_RUNS, values, "$COL_RUN_SESSION_ID = ?", arrayOf(sessionId))
            notice?.let { AndroidAgentRunNoticeStore.insert(db, it, System.currentTimeMillis()) }
            if (state == ChildRunState.CLOSED) {
                AndroidParentAgentInbox.discardQueued(db, sessionId)
                AndroidAgentRunNoticeStore.acknowledgeChild(db, sessionId)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun pendingNotices(): List<ChildNotice> = AndroidAgentRunNoticeStore.pending(readableDatabase)

    override fun acknowledgeNotices(parentSessionId: String, ids: List<String>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            AndroidAgentRunNoticeStore.acknowledge(db, parentSessionId, ids)
            val placeholders = ids.joinToString(",") { "?" }
            db.execSQL(
                "UPDATE $TABLE_AGENT_RUNS SET $COL_RUN_NOTICE_ACKNOWLEDGED = 1 " +
                    "WHERE $COL_RUN_NOTICE_PARENT = ? AND $COL_RUN_NOTICE_ID IN ($placeholders)",
                arrayOf(parentSessionId, *ids.toTypedArray()),
            )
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
            return running.map { record ->
                val diagnostic = record.diagnostic ?: "the app was closed while this task was running"
                val notice = ChildNotice(
                    id = "abandoned:${record.sessionId}",
                    parentSessionId = record.parentSessionId,
                    childSessionId = record.sessionId,
                    label = record.label,
                    state = ChildRunState.ABORTED,
                    summary = "A delegated task did not finish: the app was closed while \"${record.label}\" was still running.",
                    body = "Its Session still holds everything it wrote before the app stopped.",
                )
                val values = ContentValues().apply {
                    put(COL_RUN_NOTICE_ID, notice.id)
                    put(COL_RUN_NOTICE_PARENT, notice.parentSessionId)
                    put(COL_RUN_NOTICE_CHILD, notice.childSessionId)
                    put(COL_RUN_NOTICE_LABEL, notice.label)
                    put(COL_RUN_NOTICE_STATE, notice.state.name)
                    put(COL_RUN_NOTICE_SUMMARY, notice.summary)
                    put(COL_RUN_NOTICE_BODY, notice.body)
                    put(COL_RUN_NOTICE_ACKNOWLEDGED, 0)
                }
                db.update(TABLE_AGENT_RUNS, values, "$COL_RUN_SESSION_ID = ?", arrayOf(record.sessionId))
                AndroidAgentRunNoticeStore.insert(db, notice, System.currentTimeMillis())
                record.copy(state = ChildRunState.ABORTED, diagnostic = diagnostic, notice = notice)
            }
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
        notice = getColumnIndex(COL_RUN_NOTICE_ID).takeIf { it >= 0 && !isNull(it) }?.let {
            ChildNotice(
                id = getString(it),
                parentSessionId = getString(getColumnIndexOrThrow(COL_RUN_NOTICE_PARENT)),
                childSessionId = getString(getColumnIndexOrThrow(COL_RUN_NOTICE_CHILD)),
                label = getString(getColumnIndexOrThrow(COL_RUN_NOTICE_LABEL)),
                state = runCatching { ChildRunState.valueOf(getString(getColumnIndexOrThrow(COL_RUN_NOTICE_STATE))) }
                    .getOrDefault(ChildRunState.UNTRACKED),
                summary = getString(getColumnIndexOrThrow(COL_RUN_NOTICE_SUMMARY)),
                body = getColumnIndex(COL_RUN_NOTICE_BODY).takeIf { index -> index >= 0 && !isNull(index) }?.let(::getString),
            )
        },
        noticeAcknowledged = getColumnIndex(COL_RUN_NOTICE_ACKNOWLEDGED)
            .takeIf { it >= 0 && !isNull(it) }?.let { getInt(it) != 0 } ?: false,
    )

    private fun ContentValues.putNotice(notice: ChildNotice?, acknowledged: Boolean) {
        if (notice == null) return
        put(COL_RUN_NOTICE_ID, notice.id)
        put(COL_RUN_NOTICE_PARENT, notice.parentSessionId)
        put(COL_RUN_NOTICE_CHILD, notice.childSessionId)
        put(COL_RUN_NOTICE_LABEL, notice.label)
        put(COL_RUN_NOTICE_STATE, notice.state.name)
        put(COL_RUN_NOTICE_SUMMARY, notice.summary)
        put(COL_RUN_NOTICE_BODY, notice.body)
        put(COL_RUN_NOTICE_ACKNOWLEDGED, if (acknowledged) 1 else 0)
    }
}
