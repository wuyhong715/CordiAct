package com.cordiact.app.conversation

import android.content.Context
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.development.AppliedPatchReviewEvidence
import com.cordiact.core.development.CodeReviewSnapshot
import com.cordiact.core.development.ProjectPatchOperation
import com.cordiact.core.development.ProjectPatchReviewState
import com.cordiact.core.development.ProjectPatchState
import com.cordiact.core.development.SessionProjectSelection
import org.json.JSONObject
import com.cordiact.core.workspace.DEFAULT_WORKSPACE_ID
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class AndroidProjectPatchOperationStoreTest {
    private lateinit var context: Context
    private lateinit var storage: AndroidConversationSessionStore
    private val operations get() = storage.projectPatchOperationStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(DATABASE)
        storage = AndroidConversationSessionStore(context, DATABASE)
        storage.ensureDefault(1)
        storage.create("owner", DEFAULT_WORKSPACE_ID, "Project conversation", 1)
    }

    @After
    fun tearDown() {
        storage.close()
        context.deleteDatabase(DATABASE)
    }

    @Test
    fun versionFourteenPreservesHistoryAndReopensThePatchReceipt() {
        val message = storage.append("owner", MessageRole.USER, "Patch request", 2)
        storage.writableDatabase.execSQL("DROP TABLE conversation_project_patch_operations")
        storage.writableDatabase.version = 13
        reopen()

        assertEquals(DATABASE_VERSION, storage.writableDatabase.version)
        assertEquals(message, storage.messages("owner").single())
        assertTrue(operations.interrupted().isEmpty())
        val operation = operation("pending")
        operations.insert(operation)
        assertTrue(operations.transition(operation.id, ProjectPatchState.PREPARED, ProjectPatchState.WAITING_APPROVAL, 4))
        reopen()

        val pending = operation.copy(state = ProjectPatchState.WAITING_APPROVAL, updatedAtMillis = 4)
        assertEquals(pending, operations.get(operation.id))
        assertEquals(listOf(pending), operations.interrupted())
        assertTrue(operations.transition(operation.id, ProjectPatchState.WAITING_APPROVAL, ProjectPatchState.APPLYING, 5))
        reopen()
        assertEquals(ProjectPatchState.APPLYING, operations.interrupted().single().state)
    }

    @Test
    fun reviewQueueIsOwnerBoundAndRecoveryReconcilesSavedResultsWithoutResending() {
        val workspace = DEFAULT_WORKSPACE_ID
        val selection = SessionProjectSelection(workspace, "owner", "project", ".", false, selectionId = "selection")
        val reply = storage.append("owner", MessageRole.ASSISTANT, "Changes saved", 8)
        storage.create("neighbor", workspace, "Other conversation", 1)
        val otherReply = storage.append("neighbor", MessageRole.ASSISTANT, "Unrelated reply", 8)
        val queued = operation(UUID.randomUUID().toString())
        val interrupted = operation(UUID.randomUUID().toString())
        val completed = operation(UUID.randomUUID().toString())
        val noLongerBound = selection.copy(selectionId = "different-generation")
        for (operation in listOf(queued, interrupted, completed)) {
            operations.insert(operation)
            assertTrue(operations.transition(operation.id, ProjectPatchState.PREPARED, ProjectPatchState.WAITING_APPROVAL, 4))
            assertTrue(operations.transition(operation.id, ProjectPatchState.WAITING_APPROVAL, ProjectPatchState.APPLYING, 5))
            assertTrue(operations.transition(operation.id, ProjectPatchState.APPLYING, ProjectPatchState.APPLIED, 6, "after"))
            val evidence = proof(operation, reply.id)
            assertFalse(operations.queueReview(noLongerBound, evidence, reply.id))
            assertFalse(operations.queueReview(selection, evidence, otherReply.id))
            assertTrue(operations.queueReview(selection, evidence, reply.id))
            assertFalse(operations.queueReview(selection, evidence, reply.id))
        }
        for (operation in listOf(interrupted, completed)) {
            assertTrue(operations.transitionReview(workspace, "owner", operation.id,
                ProjectPatchReviewState.QUEUED, ProjectPatchReviewState.RUNNING))
        }
        val review = storage.append("owner", MessageRole.ASSISTANT, "A review with findings", 9,
            reviewMetadata(completed, reply.id))
        reopen()
        operations.recoverInterruptedReviews()
        assertEquals(ProjectPatchReviewState.CANCELLED, operations.get(queued.id)?.automaticReview?.state)
        assertEquals(ProjectPatchReviewState.UNKNOWN, operations.get(interrupted.id)?.automaticReview?.state)
        assertEquals(ProjectPatchReviewState.COMPLETED, operations.get(completed.id)?.automaticReview?.state)
        assertEquals(review.id, operations.get(completed.id)?.automaticReview?.resultMessageId)
        assertEquals(reply.id, operations.get(completed.id)?.automaticReview?.sourceReplyId)
        assertFalse(operations.queueReview(selection, proof(interrupted, reply.id), reply.id))
        val fork = storage.fork("owner", workspace, "review-fork", 10)
        assertEquals(listOf(reply.content), storage.messages(fork.id).map { it.content })
        assertThrows(IllegalArgumentException::class.java) { storage.fork("owner", workspace, "bad-fork", 10, review.id) }
    }

    private fun proof(operation: ProjectPatchOperation, reply: String): AppliedPatchReviewEvidence =
        checkNotNull(CodeReviewSnapshot.restore(reviewMetadata(operation, reply)) as? AppliedPatchReviewEvidence)

    private fun reviewMetadata(operation: ProjectPatchOperation, reply: String) = JSONObject()
        .put("host_origin", "applied_patch_review")
        .put("source_reply_id", reply)
        .put("code_review", JSONObject()
            .put("source", "applied_project_patch")
            .put("operation_id", operation.id)
            .put("project_id", operation.projectId)
            .put("path", operation.path)
            .put("revision", "a".repeat(64))
            .put("old_revision", operation.expectedRevision)
            .put("new_revision", "after")
            .put("file_count", 1))
        .toString()

    @Test
    fun compareAndSetRejectsStaleWritersAndTerminalReceiptDropsFragments() {
        val operation = operation("edit")
        operations.insert(operation)
        operations.insert(operation("untouched"))
        assertFalse(operations.transition("unknown", ProjectPatchState.PREPARED, ProjectPatchState.WAITING_APPROVAL, 4))
        assertTrue(operations.transition(operation.id, ProjectPatchState.PREPARED, ProjectPatchState.WAITING_APPROVAL, 4))
        assertFalse(operations.transition(operation.id, ProjectPatchState.PREPARED, ProjectPatchState.CANCELLED, 5))
        assertEquals(operation.oldText, operations.get(operation.id)?.oldText)
        assertTrue(operations.transition(operation.id, ProjectPatchState.WAITING_APPROVAL, ProjectPatchState.APPLYING, 6))
        assertTrue(operations.transition(operation.id, ProjectPatchState.APPLYING, ProjectPatchState.APPLIED, 7,
            resultRevision = "after", reason = "done"))
        reopen()

        assertEquals(operation.copy(state = ProjectPatchState.APPLIED, updatedAtMillis = 7,
            resultRevision = "after", reason = "done", oldText = null, newText = null), operations.get(operation.id))
        assertFalse(operations.transition(operation.id, ProjectPatchState.APPLYING, ProjectPatchState.UNKNOWN, 8))
        assertTrue(operations.interrupted().isEmpty())
    }

    @Test
    fun insertRejectsWrongWorkspaceDelegatedAndArchivedOwners() {
        storage.createWorkspace("other", "Other", "workspaces/${UUID.nameUUIDFromBytes("other".encodeToByteArray())}", 2)
        storage.create("child", DEFAULT_WORKSPACE_ID, "Child", 2, parentSessionId = "owner", kind = SessionKind.SUBAGENT, depth = 1)
        assertThrows(IllegalStateException::class.java) { operations.insert(operation("wrong-workspace").copy(workspaceId = "other")) }
        assertThrows(IllegalStateException::class.java) { operations.insert(operation("wrong-session").copy(sessionId = "child")) }
        storage.archiveSession("owner", 3)
        assertThrows(IllegalStateException::class.java) { operations.insert(operation("archived")) }
        for (id in listOf("wrong-workspace", "wrong-session", "archived")) assertNull(operations.get(id))
    }

    @Test
    fun expiryClearsOnlyPreparedRowsAtOrBeforeTheCutoff() {
        val before = operation("before").copy(createdAtMillis = 1, updatedAtMillis = 1)
        val at = operation("cutoff")
        val after = operation("after").copy(createdAtMillis = 4, updatedAtMillis = 4)
        val waiting = operation("waiting")
        listOf(before, at, after, waiting).forEach(operations::insert)
        assertTrue(operations.transition(waiting.id, ProjectPatchState.PREPARED, ProjectPatchState.WAITING_APPROVAL, 5))

        operations.expirePrepared(cutoffMillis = 3, updatedAtMillis = 6)
        reopen()

        for (expired in listOf(before, at)) {
            assertEquals(expired.copy(state = ProjectPatchState.STALE, updatedAtMillis = 6, oldText = null, newText = null,
                reason = "Patch proposal expired"), operations.get(expired.id))
        }
        assertEquals(after, operations.get(after.id))
        assertEquals(waiting.copy(state = ProjectPatchState.WAITING_APPROVAL, updatedAtMillis = 5), operations.get(waiting.id))
    }

    @Test
    fun recentUsesBothOwnersAndStableBoundedCreationOrderAfterReopen() {
        storage.create("neighbor", DEFAULT_WORKSPACE_ID, "Other conversation", 1)
        val old = operation("old").copy(createdAtMillis = 2, updatedAtMillis = 10)
        val first = operation("a")
        val second = operation("b")
        val unrelated = operation("unrelated").copy(sessionId = "neighbor", createdAtMillis = 4, updatedAtMillis = 4)
        listOf(old, first, second, unrelated).forEach(operations::insert)
        reopen()

        assertEquals(listOf(second, first), operations.recent(DEFAULT_WORKSPACE_ID, "owner", 2))
        assertEquals(listOf(second, first, old), operations.recent(DEFAULT_WORKSPACE_ID, "owner", 20))
        assertEquals(listOf(unrelated), operations.recent(DEFAULT_WORKSPACE_ID, "neighbor", 1))
        assertTrue(operations.recent("different-workspace", "owner", 20).isEmpty())
        for (invalidLimit in listOf(0, 21)) {
            assertThrows(IllegalArgumentException::class.java) { operations.recent(DEFAULT_WORKSPACE_ID, "owner", invalidLimit) }
        }
    }

    private fun reopen() {
        storage.close()
        storage = AndroidConversationSessionStore(context, DATABASE)
    }

    private fun operation(id: String) = ProjectPatchOperation(
        id = id, workspaceId = DEFAULT_WORKSPACE_ID, sessionId = "owner", projectId = "project", selectionId = "selection",
        path = "src/main.kt", line = 4, expectedRevision = "before", resultDigest = "digest", oldText = "old", newText = "new",
        state = ProjectPatchState.PREPARED, createdAtMillis = 3, updatedAtMillis = 3,
    )

    private companion object { const val DATABASE = "project-patch-operations-test.db" }
}
