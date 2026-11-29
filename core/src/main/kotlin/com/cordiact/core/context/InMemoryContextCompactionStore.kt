package com.cordiact.core.context

import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe in-memory store for compaction records, useful for testing and transient sessions.
 */
class InMemoryContextCompactionStore : ContextCompactionStore {
    private val records = ConcurrentHashMap<String, CompactionRecord>()

    @Synchronized override fun insert(record: CompactionRecord) {
        records[record.id] = record
    }

    @Synchronized override fun listActive(sessionId: String): List<CompactionRecord> {
        return records.values
            .filter { it.sessionId == sessionId && it.active }
            .sortedBy { it.createdAt }
    }

    @Synchronized override fun getCompaction(id: String): CompactionRecord? = records[id]

    @Synchronized override fun supersede(id: String, supersededBy: String) {
        val existing = records[id] ?: return
        records[id] = existing.copy(active = false, supersededBy = supersededBy)
    }

    @Synchronized override fun replaceActive(record: CompactionRecord, expectedIds: Set<String>): Boolean {
        val current = listActive(record.sessionId).mapTo(hashSetOf()) { it.id }
        if (current != expectedIds) return false
        insert(record)
        current.forEach { supersede(it, record.id) }
        return true
    }

    @Synchronized fun all(): List<CompactionRecord> = records.values.toList()
}
