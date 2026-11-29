package com.cordiact.app.conversation

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.cordiact.core.inbox.DeliveredParentMessage
import com.cordiact.core.inbox.InboxItem
import com.cordiact.core.inbox.InboxItemKind
import com.cordiact.core.inbox.ParentAgentInbox
import com.cordiact.core.inbox.ParentMessageClaim
import com.cordiact.core.inbox.ParentMessageStatus
import com.cordiact.core.subagent.ChildRunState
import java.util.UUID

internal class AndroidParentAgentInbox(
    private val database: () -> SQLiteDatabase,
) : ParentAgentInbox {
    override fun enqueue(
        workspaceId: String,
        senderSessionId: String,
        childSessionId: String,
        message: String,
        createdAtMillis: Long,
        maxPending: Int,
    ): Long {
        require(message.isNotBlank() && maxPending > 0)
        return transaction { db ->
            val target = db.rawQuery(
                "$OWNER_QUERY WHERE child.session_id = ? AND parent.session_id = ? AND child.workspace_id = ? AND run.state != ?",
                arrayOf(childSessionId, senderSessionId, workspaceId, ChildRunState.CLOSED.name),
            ).use { it.moveToFirst() }
            require(target) { "Unknown child" }
            val pending = db.rawQuery(
                "SELECT COUNT(*) FROM $TABLE WHERE recipient_session_id = ? AND state IN (?, ?)",
                arrayOf(childSessionId, QUEUED, CLAIMED),
            ).use { it.moveToFirst(); it.getLong(0) }
            check(pending < maxPending) { "The child's message queue is full" }
            db.insertOrThrow(TABLE, null, ContentValues().apply {
                put("recipient_session_id", childSessionId)
                put("sender_session_id", senderSessionId)
                put("body", message)
                put("created_at", createdAtMillis)
                put("state", QUEUED)
            })
        }
    }

    override fun messageStatus(
        workspaceId: String,
        senderSessionId: String,
        childSessionId: String,
        messageId: Long,
    ): ParentMessageStatus? = database().rawQuery(
        "SELECT receipt.state $OWNED_CHILD " +
            "JOIN $TABLE receipt ON receipt.recipient_session_id = child.session_id AND receipt.sender_session_id = parent.session_id " +
            "WHERE receipt.seq = ? AND child.session_id = ? AND parent.session_id = ? AND child.workspace_id = ?",
        arrayOf(messageId.toString(), childSessionId, senderSessionId, workspaceId),
    ).use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        when (cursor.getString(0)) {
            QUEUED -> ParentMessageStatus.QUEUED
            CLAIMED -> ParentMessageStatus.DELIVERING
            DELIVERED -> ParentMessageStatus.DELIVERED
            UNKNOWN -> ParentMessageStatus.OUTCOME_UNKNOWN
            CANCELLED -> ParentMessageStatus.CANCELLED
            else -> error("Unsupported child message state")
        }
    }

    override fun claim(
        childSessionId: String,
        turnMessageId: String,
        limit: Int,
        admits: (List<InboxItem>) -> Boolean,
    ): ParentMessageClaim? {
        require(limit > 0)
        return transaction { db ->
            val sender = db.rawQuery(
                "$OWNER_QUERY JOIN conversation_messages input ON input.session_id = child.session_id " +
                    "WHERE child.session_id = ? AND input.message_id = ? AND input.role = 'USER' AND run.state = ?",
                arrayOf(childSessionId, turnMessageId, ChildRunState.RUNNING.name),
            ).use { if (it.moveToFirst()) it.getString(0) else null } ?: return@transaction null
            check(!db.rawQuery("SELECT 1 FROM $TABLE WHERE recipient_session_id = ? AND state = ? LIMIT 1",
                arrayOf(childSessionId, CLAIMED)).use { it.moveToFirst() }) { "A model round already claimed this child's messages" }
            val candidates = db.query(TABLE, ITEM_COLUMNS,
                "recipient_session_id = ? AND sender_session_id = ? AND state = ?",
                arrayOf(childSessionId, sender, QUEUED), null, null, "seq ASC", limit.toString(),
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toItem()) } }
            var count = 0
            while (count < candidates.size && admits(candidates.subList(0, count + 1))) count++
            val items = candidates.take(count)
            if (items.isEmpty()) return@transaction null

            val id = UUID.randomUUID().toString()
            val values = ContentValues().apply {
                put("state", CLAIMED)
                put("claim_id", id)
                put("turn_message_id", turnMessageId)
            }
            items.forEach { item -> check(db.update(TABLE, values, "seq = ?", arrayOf(item.seq.toString())) == 1) }
            ParentMessageClaim(id, items)
        }
    }

    override fun settle(claim: ParentMessageClaim, delivered: Boolean) {
        transaction { db ->
            val child = claim.items.first().sessionId
            db.update(TABLE, ContentValues().apply {
                put("state", if (delivered) DELIVERED else UNKNOWN)
                if (!delivered) putNull("body")
            }, "recipient_session_id = ? AND claim_id = ? AND state = ?", arrayOf(child, claim.id, CLAIMED))
            pruneReceipts(db, child)
        }
    }

    override fun release(claim: ParentMessageClaim) {
        transaction { db ->
            val child = claim.items.first().sessionId
            val closed = db.rawQuery("SELECT 1 FROM conversation_agent_runs WHERE session_id = ? AND state = ?",
                arrayOf(child, ChildRunState.CLOSED.name)).use { it.moveToFirst() }
            db.update(TABLE, ContentValues().apply {
                put("state", if (closed) CANCELLED else QUEUED)
                if (closed) putNull("body")
                putNull("claim_id")
                putNull("turn_message_id")
            }, "recipient_session_id = ? AND claim_id = ? AND state = ?", arrayOf(child, claim.id, CLAIMED))
            if (closed) pruneReceipts(db, child)
        }
    }

    override fun delivered(childSessionId: String): List<DeliveredParentMessage> = database().query(
        TABLE, ITEM_COLUMNS + "turn_message_id", "recipient_session_id = ? AND state = ? AND body IS NOT NULL",
        arrayOf(childSessionId, DELIVERED), null, null, "seq ASC",
    ).use { cursor ->
        buildList { while (cursor.moveToNext()) add(DeliveredParentMessage(cursor.getString(5), cursor.toItem())) }
    }

    override fun recoverInterruptedClaims() {
        transaction { db ->
            val interrupted = db.query(TABLE, arrayOf("recipient_session_id"), "state = ?", arrayOf(CLAIMED),
                "recipient_session_id", null, null).use { cursor -> buildList {
                while (cursor.moveToNext()) add(cursor.getString(0))
            } }
            db.update(TABLE, ContentValues().apply { put("state", UNKNOWN); putNull("body") }, "state = ?", arrayOf(CLAIMED))
            interrupted.forEach { pruneReceipts(db, it) }
        }
    }

    private fun Cursor.toItem() = InboxItem(
        seq = getLong(0), kind = InboxItemKind.PARENT_MESSAGE, sessionId = getString(1), sourceId = getString(2),
        heading = "Parent agent message", body = getString(3), createdAtMillis = getLong(4),
    )

    private inline fun <T> transaction(action: (SQLiteDatabase) -> T): T {
        val db = database()
        db.beginTransaction()
        try {
            return action(db).also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        private const val TABLE = "conversation_parent_messages"
        private const val QUEUED = "QUEUED"
        private const val CLAIMED = "CLAIMED"
        private const val DELIVERED = "DELIVERED"
        private const val UNKNOWN = "UNKNOWN"
        private const val CANCELLED = "CANCELLED"
        private const val MAX_RECENT_RECEIPTS = 64
        private const val MAX_HISTORY_BODIES = 8
        private val ITEM_COLUMNS = arrayOf("seq", "recipient_session_id", "sender_session_id", "body", "created_at")
        private const val OWNED_CHILD = """FROM conversation_sessions child JOIN conversation_sessions parent
              ON parent.session_id = child.parent_session_id AND parent.workspace_id = child.workspace_id
              AND parent.session_archived_at IS NULL AND child.session_archived_at IS NULL
            JOIN workspaces workspace ON workspace.workspace_id = child.workspace_id AND workspace.archived_at IS NULL
            JOIN conversation_agent_runs run
              ON run.session_id = child.session_id AND run.parent_session_id = parent.session_id"""
        private const val OWNER_QUERY = "SELECT parent.session_id $OWNED_CHILD"

        fun create(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE (
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                recipient_session_id TEXT NOT NULL REFERENCES conversation_sessions(session_id) ON DELETE CASCADE,
                sender_session_id TEXT NOT NULL REFERENCES conversation_sessions(session_id) ON DELETE CASCADE,
                body TEXT,
                created_at INTEGER NOT NULL,
                state TEXT NOT NULL CHECK(state IN ('$QUEUED','$CLAIMED','$DELIVERED','$UNKNOWN','$CANCELLED')),
                claim_id TEXT,
                turn_message_id TEXT REFERENCES conversation_messages(message_id) ON DELETE CASCADE,
                CHECK(state NOT IN ('$QUEUED','$CLAIMED') OR body IS NOT NULL),
                CHECK(state NOT IN ('$CLAIMED','$DELIVERED','$UNKNOWN') OR
                      (claim_id IS NOT NULL AND turn_message_id IS NOT NULL))
            )""".trimIndent())
            db.execSQL("CREATE INDEX IF NOT EXISTS conversation_parent_messages_recipient ON $TABLE(recipient_session_id, state, seq)")
        }

        fun discardQueued(db: SQLiteDatabase, child: String) {
            db.update(TABLE, ContentValues().apply {
                put("state", CANCELLED)
                putNull("body")
            }, "recipient_session_id = ? AND state = ?", arrayOf(child, QUEUED))
            pruneReceipts(db, child)
        }

        private fun pruneReceipts(db: SQLiteDatabase, child: String) {
            db.execSQL("""UPDATE $TABLE SET body = NULL WHERE recipient_session_id = ? AND state = '$DELIVERED'
                AND seq NOT IN (SELECT seq FROM $TABLE WHERE recipient_session_id = ? AND state = '$DELIVERED'
                    ORDER BY seq DESC LIMIT $MAX_HISTORY_BODIES)""".trimIndent(), arrayOf(child, child))
            db.execSQL("""DELETE FROM $TABLE WHERE recipient_session_id = ? AND state IN ('$DELIVERED','$UNKNOWN','$CANCELLED')
                AND seq NOT IN (SELECT seq FROM $TABLE WHERE recipient_session_id = ? AND state IN ('$DELIVERED','$UNKNOWN','$CANCELLED')
                    ORDER BY seq DESC LIMIT $MAX_RECENT_RECEIPTS)""".trimIndent(), arrayOf(child, child))
        }
    }
}
