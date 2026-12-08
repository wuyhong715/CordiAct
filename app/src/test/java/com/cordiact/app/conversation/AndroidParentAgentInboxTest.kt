package com.cordiact.app.conversation

import android.content.Context
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.inbox.ParentMessageStatus
import com.cordiact.core.subagent.AgentRunRecord
import com.cordiact.core.subagent.ChildRunState
import com.cordiact.core.workspace.DEFAULT_WORKSPACE_ID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidParentAgentInboxTest {
    private val database = "parent-agent-inbox-test.db"
    private lateinit var context: Context
    private lateinit var store: AndroidConversationSessionStore
    private lateinit var inputId: String

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(database)
        store = AndroidConversationSessionStore(context, database)
        store.ensureDefault(1L)
        store.create("parent", DEFAULT_WORKSPACE_ID, "Parent", 2L)
        store.create("child", DEFAULT_WORKSPACE_ID, "Child", 3L,
            parentSessionId = "parent", kind = SessionKind.SUBAGENT, depth = 1)
        store.put(AgentRunRecord("child", "parent", "Child", ChildRunState.RUNNING, 3L))
        inputId = store.append("child", MessageRole.USER, "Initial task", 4L).id
    }

    @After
    fun tearDown() {
        store.close()
        context.deleteDatabase(database)
    }

    @Test
    fun migratesVersionElevenWithoutReplacingSessionsOrRuns() {
        store.writableDatabase.execSQL("DROP TABLE conversation_parent_messages")
        store.writableDatabase.version = 11
        reopen()

        assertEquals(DATABASE_VERSION, store.writableDatabase.version)
        assertEquals("parent", store.get("child")?.parentSessionId)
        assertEquals(ChildRunState.RUNNING, store.runOf("child")?.state)
        assertEquals(inputId, store.messages("child").single().id)
        val id = enqueue("after upgrade")
        assertEquals(id, store.parentAgentInbox.claim("child", inputId, 1)?.items?.single()?.seq)
    }

    @Test
    fun restartKeepsQueuedMessagesAndNeverReplaysAnUnconfirmedClaim() {
        val uncertainId = enqueue("possibly seen")
        val queuedId = enqueue("queued before restart")
        assertEquals(ParentMessageStatus.QUEUED, status(uncertainId))
        val abandoned = checkNotNull(store.parentAgentInbox.claim("child", inputId, 1))
        assertEquals(uncertainId, abandoned.items.single().seq)
        assertEquals(ParentMessageStatus.DELIVERING, status(uncertainId))
        reopen()
        store.parentAgentInbox.recoverInterruptedClaims()
        store.abortRunning()
        assertEquals(ParentMessageStatus.OUTCOME_UNKNOWN, status(uncertainId))
        assertEquals(ParentMessageStatus.QUEUED, status(queuedId))
        assertNull(store.parentAgentInbox.claim("child", inputId, 1))
        val followUpId = store.append("child", MessageRole.USER, "Follow up", 8L).id
        store.updateState("child", ChildRunState.RUNNING)
        val delivered = checkNotNull(store.parentAgentInbox.claim("child", followUpId, 2))
        assertEquals(listOf(queuedId), delivered.items.map { it.seq })
        assertEquals("parent", delivered.items.single().sourceId)

        store.parentAgentInbox.settle(abandoned, delivered = true) // stale receipts cannot change UNKNOWN
        store.parentAgentInbox.settle(delivered, delivered = true)
        store.parentAgentInbox.settle(delivered, delivered = true)
        reopen()
        val receipt = store.parentAgentInbox.delivered("child").single()
        assertEquals(followUpId, receipt.turnMessageId)
        assertEquals("queued before restart", receipt.item.body)
        assertEquals(ParentMessageStatus.OUTCOME_UNKNOWN, status(uncertainId))
        assertEquals(ParentMessageStatus.DELIVERED, status(queuedId))
        assertEquals(listOf(inputId, followUpId), store.messages("child").map { it.id })
        assertNull(store.parentAgentInbox.claim("child", followUpId, 3))
    }

    @Test
    fun rejectsForeignOrClosedChildrenAndCountsClaimedMessagesAgainstCapacity() {
        store.create("stranger", DEFAULT_WORKSPACE_ID, "Stranger", 2L)
        val strangerMessage = store.append("stranger", MessageRole.USER, "My task", 4L)
        assertThrows(IllegalArgumentException::class.java) {
            store.parentAgentInbox.enqueue(DEFAULT_WORKSPACE_ID, "stranger", "child", "foreign", 5L, 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.parentAgentInbox.enqueue("foreign-workspace", "parent", "child", "foreign", 5L, 1)
        }
        val id = enqueue("first", maxPending = 1)
        assertNull(status(id, sender = "stranger"))
        assertNull(status(id, child = "stranger"))
        assertNull(status(id, workspaceId = "foreign-workspace"))
        assertNull(store.parentAgentInbox.claim("child", strangerMessage.id, 1))
        val claim = checkNotNull(store.parentAgentInbox.claim("child", inputId, 1))
        assertThrows(IllegalStateException::class.java) { enqueue("full", maxPending = 1) }
        store.parentAgentInbox.release(claim)
        val retried = checkNotNull(store.parentAgentInbox.claim("child", inputId, 1))
        assertEquals(id, retried.items.single().seq)
        val untouched = enqueue("still queued")

        store.updateState("child", ChildRunState.CLOSED)
        store.parentAgentInbox.release(retried)
        assertThrows(IllegalArgumentException::class.java) { enqueue("closed") }
        assertNull(store.parentAgentInbox.claim("child", inputId, 3))
        assertEquals(ParentMessageStatus.CANCELLED, status(id))
        assertEquals(ParentMessageStatus.CANCELLED, status(untouched))
    }

    @Test
    fun deliveredStatusOutlivesItsBodyAndExpiresWithTheReceipt() {
        val first = enqueue("first")
        repeat(65) { index ->
            if (index > 0) enqueue("message $index")
            val claim = checkNotNull(store.parentAgentInbox.claim("child", inputId, 1))
            store.parentAgentInbox.settle(claim, delivered = true)
            if (index == 9) {
                assertEquals(ParentMessageStatus.DELIVERED, status(first))
                assertNull(store.parentAgentInbox.delivered("child").find { it.item.seq == first })
            }
        }
        assertNull(status(first))
    }

    @Test
    fun claimLeavesDeferredGuidanceQueuedInFifoOrder() {
        val first = enqueue("first")
        val second = enqueue("second body is too costly")
        val third = enqueue("third")
        val inbox = store.parentAgentInbox
        assertNull(inbox.claim("child", inputId, 3) { false })
        assertEquals(ParentMessageStatus.QUEUED, status(first))

        val admitted = checkNotNull(inbox.claim("child", inputId, 3) { items -> items.sumOf { it.body.orEmpty().length } <= 10 })
        assertEquals(listOf(first), admitted.items.map { it.seq })
        assertEquals(ParentMessageStatus.QUEUED, status(second))
        assertEquals(ParentMessageStatus.QUEUED, status(third))
        inbox.settle(admitted, delivered = true)

        assertNull(inbox.claim("child", inputId, 3) { items -> items.sumOf { it.body.orEmpty().length } <= 10 })
        val later = checkNotNull(inbox.claim("child", inputId, 3))
        assertEquals(listOf(second, third), later.items.map { it.seq })
        assertEquals("second body is too costly", later.items.first().body)
    }

    private fun enqueue(message: String, maxPending: Int = 16): Long =
        store.parentAgentInbox.enqueue(DEFAULT_WORKSPACE_ID, "parent", "child", message, 5L, maxPending)

    private fun status(id: Long, sender: String = "parent", child: String = "child", workspaceId: String = DEFAULT_WORKSPACE_ID) =
        store.parentAgentInbox.messageStatus(workspaceId, sender, child, id)

    private fun reopen() {
        store.close()
        store = AndroidConversationSessionStore(context, database)
    }
}
