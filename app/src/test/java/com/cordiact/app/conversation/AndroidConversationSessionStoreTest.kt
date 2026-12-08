package com.cordiact.app.conversation

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.cordiact.core.attachment.AttachmentId
import com.cordiact.core.attachment.Interpretation
import com.cordiact.core.attachment.MessagePart
import com.cordiact.core.context.CompactionRecord
import com.cordiact.core.conversation.AGENT_PRESET_SYSTEM_METADATA
import com.cordiact.core.conversation.FORK_INHERITED_USER_METADATA
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.development.ProjectInstructionRevision
import com.cordiact.core.development.RepositoryInstruction
import com.cordiact.core.development.SessionProjectSelection
import com.cordiact.core.workspace.DEFAULT_WORKSPACE_ID
import com.cordiact.core.workspace.DEFAULT_WORKSPACE_NAME
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidConversationSessionStoreTest {
    private lateinit var context: Context
    private lateinit var store: AndroidConversationSessionStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(TEST_DATABASE)
        store = AndroidConversationSessionStore(context, TEST_DATABASE)
        store.ensureDefault(1L)
    }

    @After
    fun tearDown() {
        store.close()
        context.deleteDatabase(TEST_DATABASE)
    }

    @Test
    fun sessionsAndMessagesPersistAndStayWorkspaceScoped() {
        store.createWorkspace("workspace-a", "Alpha", workspaceRoot("workspace-a"), 2L)
        store.createWorkspace("workspace-b", "Beta", workspaceRoot("workspace-b"), 3L)
        val session = store.create("session-1", "workspace-a", "First chat", 10)
        val first = store.append(session.id, MessageRole.USER, "Hi", 20)
        val second = store.append(session.id, MessageRole.ASSISTANT, "Hello", 30)
        assertNotEquals(first.id, second.id)
        assertEquals(30L, store.get(session.id)?.updatedAtMillis)
        // The first user message names the conversation; ordering still follows activity.
        assertEquals("Hi", store.get(session.id)?.title)
        assertEquals(listOf(session.copy(updatedAtMillis = 30, title = "Hi")), store.list("workspace-a"))
        assertTrue(store.list("workspace-b").isEmpty())

        store.close()
        store = AndroidConversationSessionStore(context, TEST_DATABASE)

        assertEquals(session.id, store.get(session.id)?.id)
        assertEquals(listOf(first, second), store.messages(session.id))
    }

    @Test
    fun sameMillisecondTurnsKeepTheirOrderAndForkThroughTheExactReply() {
        val workspace = DEFAULT_WORKSPACE_ID
        val source = store.create("same-millisecond-source", workspace, "Source", 20)
        val first = store.append(source.id, MessageRole.USER, "First request", 25)
        val firstReply = store.append(source.id, MessageRole.ASSISTANT, "First reply", 25)
        val second = store.appendWithParts(source.id, MessageRole.USER, "Second request",
            listOf(MessagePart.Text("Second request")), 25)
        val secondReply = store.append(source.id, MessageRole.ASSISTANT, "Second reply", 25)
        val last = store.append(source.id, MessageRole.USER, "A pending request after the clock changed", 24)
        store.close()
        store = AndroidConversationSessionStore(context, TEST_DATABASE)

        assertEquals(listOf(first, firstReply, second, secondReply, last), store.messages(source.id))
        val selected = store.fork(source.id, workspace, "same-millisecond-first", 30, firstReply.id)
        val latest = store.fork(source.id, workspace, "same-millisecond-latest", 31)
        assertEquals(listOf(first.content, firstReply.content), store.messages(selected.id).map { it.content })
        assertEquals(listOf(first.content, firstReply.content, second.content, secondReply.content),
            store.messages(latest.id).map { it.content })
        val appended = store.append(latest.id, MessageRole.USER, "Continue after fork", 25)
        assertEquals(appended, store.messages(latest.id).last())
        assertTrue(store.messages(latest.id).all { it.createdAtMillis == 25L })
    }

    @Test
    fun versionFourteenBackfillsMessageOrderFromRowIdsWithoutChangingAttachmentsOrTimestamps() {
        val workspace = DEFAULT_WORKSPACE_ID
        val session = store.create("legacy-order", workspace, "Source", 10)
        val first = store.append(session.id, MessageRole.USER, "First request", 21)
        val firstReply = store.append(session.id, MessageRole.ASSISTANT, "First reply", 20)
        store.writableDatabase.execSQL(
            "INSERT INTO conversation_attachments(attachment_id, workspace_id, blob_key, mime_type, display_name, " +
                "byte_size, sha256, state, created_at) VALUES ('legacy-attachment', ?, 'blob', 'image/png', 'image.png', 1, 'digest', 'READY', 11)",
            arrayOf(workspace),
        )
        val second = store.appendWithParts(session.id, MessageRole.USER, "Second request",
            listOf(MessagePart.Text("kept part"), MessagePart.Attachment(AttachmentId("legacy-attachment"), Interpretation.VISION)), 20)
        val secondReply = store.append(session.id, MessageRole.ASSISTANT, "Second reply", 20)
        val affected = CompactionRecord("reordered", session.id, firstReply.id, secondReply.id,
            "Legacy summary", 50, 25, 0, 22, null, true)
        store.insert(affected)
        val stableSession = store.create("legacy-stable", workspace, "Stable", 10)
        val stableFirst = store.append(stableSession.id, MessageRole.USER, "Stable request", 20)
        val stableReply = store.append(stableSession.id, MessageRole.ASSISTANT, "Stable reply", 21)
        val stable = affected.copy(id = "unchanged", sessionId = stableSession.id,
            startMessageId = stableFirst.id, endMessageId = stableReply.id)
        store.insert(stable)
        val db = store.writableDatabase
        db.execSQL("DROP INDEX conversation_messages_order")
        db.execSQL("ALTER TABLE conversation_messages DROP COLUMN message_order")
        db.execSQL("CREATE INDEX conversation_messages_session ON conversation_messages(session_id, created_at, message_id)")
        db.version = 14
        store.close()
        store = AndroidConversationSessionStore(context, TEST_DATABASE)

        assertEquals(DATABASE_VERSION, store.writableDatabase.version)
        assertEquals(listOf(first, firstReply, second, secondReply), store.messages(session.id))
        assertFalse(store.readableDatabase.rawQuery("PRAGMA foreign_key_check", null).use { it.moveToFirst() })
        assertTrue(store.listActive(session.id).isEmpty())
        assertEquals(affected.copy(active = false), store.getCompaction(affected.id))
        assertEquals(listOf(stable), store.listActive(stableSession.id))
        val appended = store.append(session.id, MessageRole.USER, "Continue after upgrade", 20)
        assertEquals(appended, store.messages(session.id).last())
        val fork = store.fork(session.id, workspace, "legacy-order-fork", 30, firstReply.id)
        assertEquals(listOf(first.content, firstReply.content), store.messages(fork.id).map { it.content })
    }

    @Test
    fun forkCopiesOnlyTheSelectedSettledPrefixAndKeepsAttachmentReferences() {
        val workspace = DEFAULT_WORKSPACE_ID
        val source = store.create("source", workspace, "Source", 10)
        store.append(source.id, MessageRole.SYSTEM, "System instructions", 11, AGENT_PRESET_SYSTEM_METADATA)
        store.writableDatabase.execSQL(
            "INSERT INTO conversation_attachments(attachment_id, workspace_id, blob_key, mime_type, display_name, " +
                "byte_size, sha256, state, created_at) VALUES ('source-attachment', ?, 'blob', 'image/png', 'image.png', 1, 'digest', 'READY', 11)",
            arrayOf(workspace),
        )
        val parts = listOf(MessagePart.Text("Before"),
            MessagePart.Attachment(AttachmentId("source-attachment"), Interpretation.VISION), MessagePart.Text("After"))
        store.appendWithParts(source.id, MessageRole.USER, "Attachment prompt", parts, 12)
        repeat(5) { store.append(source.id, MessageRole.USER, "Same time $it", 12) }
        store.append(source.id, MessageRole.TOOL, "Runtime message", 13)
        val firstAnswer = store.append(source.id, MessageRole.ASSISTANT, "First answer", 14,
            """{"outputLimitReached":true,"trace":{"tools":[{"id":"source-execution"}]}}""")
        store.append(source.id, MessageRole.USER, "Second prompt", 15)
        val lastAnswer = store.append(source.id, MessageRole.ASSISTANT, "Second answer", 16)
        store.append(source.id, MessageRole.USER, "Unanswered prompt", 17)
        val committed = store.messages(source.id)
        store.setSessionPinned(source.id, true, 20)

        val selected = store.fork(source.id, workspace, "selected-fork", 25, firstAnswer.id)
        val latest = store.fork(source.id, workspace, "latest-fork", 26)
        store.close()
        store = AndroidConversationSessionStore(context, TEST_DATABASE)

        val copied = store.messages(selected.id)
        val prefix = committed.takeWhile { it.id != firstAnswer.id }.filter { it.role != MessageRole.TOOL } + firstAnswer
        assertEquals(prefix.map { Triple(it.role, it.content, it.createdAtMillis) },
            copied.map { Triple(it.role, it.content, it.createdAtMillis) })
        assertTrue(copied.all { it.sessionId == selected.id && it.id !in committed.map { sourceMessage -> sourceMessage.id } })
        assertEquals(AGENT_PRESET_SYSTEM_METADATA, copied.first().metadataJson)
        assertEquals(parts, copied.single { it.content == "Attachment prompt" }.parts)
        assertTrue(copied.filter { it.role == MessageRole.USER }.all { it.metadataJson == FORK_INHERITED_USER_METADATA })
        assertEquals("""{"outputLimitReached":true}""", copied.last().metadataJson)
        assertEquals(lastAnswer.content, store.messages(latest.id).last().content)
        assertEquals(committed, store.messages(source.id))
        assertNull(store.get(selected.id)?.pinnedAtMillis)
        assertNull(store.get(selected.id)?.parentSessionId)
        assertTrue(store.listChildren(source.id).isEmpty())
    }

    @Test
    fun forkRejectsCrossWorkspaceDelegatedArchivedAndUnsettledSourcesAtomically() {
        val workspace = DEFAULT_WORKSPACE_ID
        val source = store.create("source", workspace, "Source", 10)
        val unanswered = store.append(source.id, MessageRole.USER, "Still waiting", 11)
        assertThrows(IllegalArgumentException::class.java) { store.fork(source.id, workspace, "no-answer", 20) }
        store.append(source.id, MessageRole.ASSISTANT, "Done", 12)
        assertThrows(IllegalArgumentException::class.java) { store.fork(source.id, workspace, "wrong-boundary", 20, unanswered.id) }
        store.createWorkspace("other", "Other", workspaceRoot("other"), 13)
        assertThrows(IllegalArgumentException::class.java) { store.fork(source.id, "other", "wrong-workspace", 20) }
        val delegated = store.create("delegate", workspace, "Internal", 10, source.id, SessionKind.SUBAGENT, "task", 1)
        store.append(delegated.id, MessageRole.ASSISTANT, "Internal reply", 14)
        assertThrows(IllegalArgumentException::class.java) { store.fork(delegated.id, workspace, "delegated-fork", 20) }
        store.archiveSession(source.id, 21)
        assertThrows(IllegalArgumentException::class.java) { store.fork(source.id, workspace, "archived-fork", 22) }
        assertEquals(listOf(source.id), store.list(workspace).map { it.id })
        assertTrue(store.list("other").isEmpty())
    }

    @Test
    fun forkSkipsFailedAndCancelledReplyBoundariesAfterReopen() {
        val workspace = DEFAULT_WORKSPACE_ID
        val source = store.create("source", workspace, "Source", 10)
        store.append(source.id, MessageRole.USER, "First prompt", 11)
        val failed = store.append(source.id, MessageRole.ASSISTANT, "Failed reply", 12, """{"replyFailure":"FAILED"}""")
        store.append(source.id, MessageRole.USER, "Second prompt", 13)
        val completed = store.append(source.id, MessageRole.ASSISTANT, "Completed reply", 14)
        store.append(source.id, MessageRole.USER, "Third prompt", 15)
        val cancelled = store.append(source.id, MessageRole.ASSISTANT, "Cancelled reply", 16, """{"replyFailure":"CANCELLED"}""")
        store.close()
        store = AndroidConversationSessionStore(context, TEST_DATABASE)

        for (reply in listOf(failed, cancelled)) {
            assertThrows(IllegalArgumentException::class.java) { store.fork(source.id, workspace, "invalid", 21, reply.id) }
        }
        val fork = store.fork(source.id, workspace, "fork", 22)
        val messages = store.messages(fork.id)
        assertEquals(completed.content, messages.last().content)
        assertEquals(failed.metadataJson, messages.single { it.content == failed.content }.metadataJson)
        assertTrue(messages.none { it.content == cancelled.content })
    }

    @Test
    fun sessionProjectUpgradesPersistsAndForksWithIndependentSelection() {
        val source = store.create("source", DEFAULT_WORKSPACE_ID, "Source", 10)
        store.append(source.id, MessageRole.USER, "Prompt", 11)
        store.append(source.id, MessageRole.ASSISTANT, "Answer", 12)
        store.writableDatabase.execSQL("DROP TABLE conversation_session_projects")
        store.writableDatabase.version = 12
        store.close()
        store = AndroidConversationSessionStore(context, TEST_DATABASE)
        assertNull(store.sessionProjectStore.selection(source.id))
        assertEquals("Answer", store.messages(source.id).last().content)
        val binding = SessionProjectSelection(DEFAULT_WORKSPACE_ID, source.id, "project", "src", true, listOf(
            ProjectInstructionRevision("AGENTS.md", "revision", RepositoryInstruction.Status.AVAILABLE),
        ))
        store.sessionProjectStore.save(binding)
        val fork = store.fork(source.id, DEFAULT_WORKSPACE_ID, "fork", 20)
        store.close()
        store = AndroidConversationSessionStore(context, TEST_DATABASE)

        assertEquals(binding, store.sessionProjectStore.selection(source.id))
        val inherited = requireNotNull(store.sessionProjectStore.selection(fork.id))
        assertNotEquals(binding.selectionId, inherited.selectionId)
        assertEquals(binding.copy(sessionId = fork.id, trustInstructions = false, approvedInstructions = emptyList(),
            selectionId = inherited.selectionId), inherited)
        store.sessionProjectStore.remove(fork.id)
        assertEquals(binding, store.sessionProjectStore.selection(source.id))
        assertNull(store.sessionProjectStore.selection(fork.id))
    }

    @Test
    fun workspaceArchiveBlocksNewSessionsAndRestoresActiveWorkspace() {
        val secondary = store.createWorkspace("workspace-archived", "Archive me", workspaceRoot("workspace-archived"), 2L)
        store.selectWorkspace(secondary.id, 3L)
        store.archiveWorkspace(secondary.id, 4L)

        assertEquals(DEFAULT_WORKSPACE_ID, store.activeWorkspace()?.id)
        assertNull(store.findSessionWorkspace(secondary.id))
        try {
            store.create("session-archived", secondary.id, "Rejected", 5L)
            throw AssertionError("Expected archived workspace rejection")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("does not exist or is archived"))
        }
        assertNull(store.get("session-archived"))

        store.restoreWorkspace(secondary.id, 6L)
        assertEquals(secondary.id, store.findSessionWorkspace(secondary.id)?.id)
    }

    @Test
    fun foreignKeyRejectsUnknownWorkspace() {
        try {
            store.create("orphan", "unknown", "Orphan", 1L)
            throw AssertionError("Expected unknown workspace rejection")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("Workspace"))
        }
        assertNull(store.get("orphan"))
    }

    @Test
    fun appendingToMissingSessionFailsWithoutCreatingOrphanMessage() {
        try {
            store.append("missing-session", MessageRole.USER, "Hi", 1)
            throw AssertionError("Expected missing session failure")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("does not exist"))
        }
        assertNull(store.get("missing-session"))
    }

    @Test
    fun versionOneUpgradePreservesSessionsMessagesAndWorkspaceIdentity() {
        val legacyDb = "cordiact-v1-migration-test.db"
        context.deleteDatabase(legacyDb)
        val old = object : SQLiteOpenHelper(context, legacyDb, null, 1) {
            override fun onCreate(db: SQLiteDatabase) {
                db.execSQL("CREATE TABLE conversation_sessions (session_id TEXT PRIMARY KEY NOT NULL, workspace_id TEXT NOT NULL, title TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE conversation_messages (message_id TEXT PRIMARY KEY NOT NULL, session_id TEXT NOT NULL, role TEXT NOT NULL, content TEXT NOT NULL, created_at INTEGER NOT NULL, FOREIGN KEY(session_id) REFERENCES conversation_sessions(session_id) ON DELETE CASCADE)")
            }
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        old.writableDatabase.execSQL("INSERT INTO conversation_sessions VALUES('legacy-session','legacy-workspace','Old title',10,20)")
        old.writableDatabase.execSQL("INSERT INTO conversation_messages VALUES('legacy-message','legacy-session','USER','Keep me',15)")
        old.close()

        val migrated = AndroidConversationSessionStore(context, legacyDb)
        try {
            val session = migrated.get("legacy-session")
            assertEquals("legacy-workspace", session?.workspaceId)
            assertEquals("Old title", session?.title)
            assertEquals(listOf("Keep me"), migrated.messages("legacy-session").map { it.content })
            assertEquals("legacy-workspace", migrated.findSessionWorkspace("legacy-workspace")?.id)
            assertEquals(0, migrated.readableDatabase.rawQuery("PRAGMA foreign_key_check", null).use { cursor ->
                var count = 0
                while (cursor.moveToNext()) count++
                count
            })
        } finally {
            migrated.close()
            context.deleteDatabase(legacyDb)
        }
    }

    private fun workspaceRoot(id: String) = "workspaces/${java.util.UUID.nameUUIDFromBytes(id.toByteArray())}"

    private companion object { const val TEST_DATABASE = "cordiact-conversation-test.db" }
}
