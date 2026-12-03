package com.cordiact.app.conversation

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteOpenHelper
import com.cordiact.core.context.CompactionRecord
import com.cordiact.core.context.ContextCompactionStore

internal class AndroidContextCompactionStore(private val database: SQLiteOpenHelper) : ContextCompactionStore {
    private val readableDatabase get() = database.readableDatabase
    private val writableDatabase get() = database.writableDatabase

    override fun insert(record: CompactionRecord) {
        writableDatabase.insertOrThrow(TABLE_CONTEXT_COMPACTIONS, null, compactionValues(record))
    }

    override fun replaceActive(record: CompactionRecord, expectedIds: Set<String>): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val current = listActive(record.sessionId).mapTo(hashSetOf()) { it.id }
            if (current != expectedIds) return false
            db.insertOrThrow(TABLE_CONTEXT_COMPACTIONS, null, compactionValues(record))
            current.forEach { supersede(it, record.id) }
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    private fun compactionValues(record: CompactionRecord) = ContentValues().apply {
        put(COL_COMPACTION_ID, record.id)
        put(COL_COMPACTION_SESSION_ID, record.sessionId)
        put(COL_COMPACTION_START_MESSAGE_ID, record.startMessageId)
        put(COL_COMPACTION_END_MESSAGE_ID, record.endMessageId)
        put(COL_COMPACTION_SUMMARY, record.summary)
        put(COL_COMPACTION_TOKENS_BEFORE, record.tokensBefore)
        put(COL_COMPACTION_TOKENS_AFTER, record.tokensAfter)
        put(COL_COMPACTION_FALLBACK_LEVEL, record.fallbackLevel)
        put(COL_COMPACTION_CREATED_AT, record.createdAt)
        put(COL_COMPACTION_SUPERSEDED_BY, record.supersededBy)
        put(COL_COMPACTION_ACTIVE, if (record.active) 1 else 0)
    }

    override fun listActive(sessionId: String): List<CompactionRecord> = readableDatabase.query(
        TABLE_CONTEXT_COMPACTIONS, COMPACTION_COLUMNS,
        "$COL_COMPACTION_SESSION_ID = ? AND $COL_COMPACTION_ACTIVE = 1",
        arrayOf(sessionId),
        null, null, "$COL_COMPACTION_CREATED_AT ASC",
    ).use { c -> buildList { while (c.moveToNext()) add(c.toCompactionRecord()) } }

    override fun getCompaction(id: String): CompactionRecord? = readableDatabase.query(
        TABLE_CONTEXT_COMPACTIONS, COMPACTION_COLUMNS,
        "$COL_COMPACTION_ID = ?",
        arrayOf(id),
        null, null, null,
    ).use { c -> if (c.moveToNext()) c.toCompactionRecord() else null }

    override fun supersede(id: String, supersededBy: String) {
        val values = ContentValues().apply {
            put(COL_COMPACTION_ACTIVE, 0)
            put(COL_COMPACTION_SUPERSEDED_BY, supersededBy)
        }
        writableDatabase.update(
            TABLE_CONTEXT_COMPACTIONS, values, "$COL_COMPACTION_ID = ?", arrayOf(id),
        )
    }

    private fun Cursor.toCompactionRecord(): CompactionRecord = CompactionRecord(
        id = getString(getColumnIndexOrThrow(COL_COMPACTION_ID)),
        sessionId = getString(getColumnIndexOrThrow(COL_COMPACTION_SESSION_ID)),
        startMessageId = getString(getColumnIndexOrThrow(COL_COMPACTION_START_MESSAGE_ID)),
        endMessageId = getString(getColumnIndexOrThrow(COL_COMPACTION_END_MESSAGE_ID)),
        summary = getString(getColumnIndexOrThrow(COL_COMPACTION_SUMMARY)),
        tokensBefore = getInt(getColumnIndexOrThrow(COL_COMPACTION_TOKENS_BEFORE)),
        tokensAfter = getInt(getColumnIndexOrThrow(COL_COMPACTION_TOKENS_AFTER)),
        fallbackLevel = getInt(getColumnIndexOrThrow(COL_COMPACTION_FALLBACK_LEVEL)),
        createdAt = getLong(getColumnIndexOrThrow(COL_COMPACTION_CREATED_AT)),
        supersededBy = getColumnIndex(COL_COMPACTION_SUPERSEDED_BY)
            .takeIf { it >= 0 && !isNull(it) }?.let { getString(it) },
        active = getInt(getColumnIndexOrThrow(COL_COMPACTION_ACTIVE)) == 1,
    )
}
