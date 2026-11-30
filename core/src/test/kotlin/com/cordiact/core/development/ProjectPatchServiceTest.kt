package com.cordiact.core.development

import com.cordiact.core.action.ApprovalDecision
import com.cordiact.core.action.ApprovalGateway
import com.cordiact.core.action.ApprovalOwner
import com.cordiact.core.action.ApprovalRequest
import com.cordiact.core.conversation.ConversationSession
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.file.WorkspaceFileContent
import com.cordiact.core.file.WorkspaceFileException
import com.cordiact.core.file.WorkspaceFileMutation
import com.cordiact.core.file.WorkspaceFilePage
import com.cordiact.core.file.WorkspaceFileService
import com.google.gson.JsonParser
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProjectPatchServiceTest {
    @Test
    fun `preview and approval identify the same bytes and retries do not write again`() {
        val fixture = Fixture()
        val operation = fixture.prepare()
        assertEquals(ProjectPatchState.PREPARED, fixture.store.get(operation.id)?.state)
        assertEquals(2, operation.line)
        assertNull(fixture.service.recent(WORKSPACE, SESSION).single().oldText)
        assertTrue(fixture.service.recent(WORKSPACE, "other").isEmpty())
        assertEquals(0, fixture.files.writes)
        fixture.approvals.answer = { request ->
            assertEquals(ProjectPatchState.WAITING_APPROVAL, fixture.status(operation.id).state)
            assertEquals(ApprovalOwner(WORKSPACE, SESSION), request.owner)
            assertEquals("project-patch:${operation.id}", request.id)
            assertEquals(listOf("替换前", "替换后"), request.details.keys.take(2))
            assertEquals("\"original\"", request.details["替换前"])
            assertEquals("\"changed\"", request.details["替换后"])
            assertEquals(operation.resultDigest, request.details["新文件 SHA-256"])
            ApprovalDecision(true, rememberChoice = true)
        }

        val done = fixture.apply(operation.id)
        assertEquals(ProjectPatchState.APPLIED, done.state)
        assertEquals("r2", done.resultRevision)
        assertNull(done.oldText)
        assertNull(fixture.status(operation.id).newText)
        assertEquals("line one\r\nchanged\r\n", fixture.files.content.bytes.decodeToString())
        assertEquals(done, fixture.apply(operation.id))
        assertEquals(1, fixture.files.writes)
        assertEquals(1, fixture.approvals.requests)
    }

    @Test
    fun `scope and revision changes suppress writes before and after approval`() {
        val fixture = Fixture()
        val first = fixture.prepare()
        assertFailsWith<DevelopmentException> { fixture.service.status("foreign", SESSION, first.id) }
        assertFailsWith<DevelopmentException> { fixture.service.status(WORKSPACE, "other", first.id) }
        assertFailsWith<DevelopmentException> {
            fixture.service.apply(WORKSPACE, "child", fixture.selection, first.id, { true })
        }
        fixture.approvals.answer = {
            fixture.files.changeRevision()
            ApprovalDecision(true)
        }
        assertEquals(ProjectPatchState.STALE, fixture.apply(first.id).state)
        val next = fixture.prepare()
        fixture.projects.replace(WORKSPACE, fixture.project, null)
        assertEquals(ProjectPatchState.STALE, fixture.apply(next.id).state)
        assertEquals(1, fixture.approvals.requests)
        assertEquals(0, fixture.files.writes)
    }

    @Test
    fun `hands off the confirmed file diff once without keeping the patch in metadata`() {
        val fixture = Fixture()
        val operation = fixture.prepare()
        val inputs = mutableListOf<CodeReviewInput>()
        val applied = fixture.apply(operation.id, onAppliedReviewInput = { input ->
            assertEquals(ProjectPatchState.APPLIED, fixture.status(operation.id).state)
            inputs += input
        })

        assertEquals(ProjectPatchState.APPLIED, applied.state)
        val input = inputs.single()
        assertEquals(WORKSPACE, input.workspaceId)
        assertEquals(operation.projectId, input.projectId)
        val snapshot = assertIs<AppliedPatchReviewEvidence>(input.snapshot)
        assertEquals(operation.id, snapshot.operationId)
        assertEquals("src.txt", snapshot.path)
        assertEquals(operation.projectId, snapshot.projectId)
        assertEquals("r1", snapshot.oldRevision)
        assertEquals("r2", snapshot.newRevision)
        assertEquals(1, snapshot.fileCount)
        assertEquals(input.revision, snapshot.patchSha256)
        val userInput = JsonParser.parseString(input.messages().last().content).asJsonObject
        assertEquals(operation.id, userInput.get("operation_id").asString)
        assertEquals(operation.projectId, userInput.get("project_id").asString)
        assertEquals("r1", userInput.get("old_revision").asString)
        val diff = userInput.get("patch").asString
        assertTrue(diff.startsWith("diff --git a/src.txt b/src.txt\n"))
        assertTrue(diff.contains(" line one\r\n-original\r\n+changed\r\n"))
        assertEquals(snapshot, CodeReviewSnapshot.restore(input.metadata()))
        val metadata = JsonParser.parseString(input.metadata()).asJsonObject.getAsJsonObject("code_review")
        assertFalse(metadata.has("patch"))
        assertFalse(metadata.has("base_commit"))
        assertNull(fixture.status(operation.id).oldText)
        assertNull(fixture.status(operation.id).newText)
        assertEquals(applied, fixture.apply(operation.id, onAppliedReviewInput = inputs::add))
        assertEquals(1, inputs.size)
    }

    @Test
    fun `an over-budget diff or failing consumer cannot change the confirmed write receipt`() {
        val bounded = Fixture()
        val first = bounded.prepare()
        val attempts = mutableListOf<CodeReviewInput>()
        val applied = bounded.apply(first.id, reviewMaxBytes = 16, onAppliedReviewInput = attempts::add)
        assertEquals(ProjectPatchState.APPLIED, applied.state)
        assertTrue(attempts.isEmpty())

        val failing = Fixture()
        val second = failing.prepare()
        assertEquals(ProjectPatchState.APPLIED, failing.apply(second.id, onAppliedReviewInput = { input ->
            attempts += input
            error("Review consumer failed")
        }).state)
        assertEquals(1, attempts.size)
        assertEquals(ProjectPatchState.APPLIED, failing.status(second.id).state)
    }

    @Test
    fun `does not hand off review when the applied transition result is uncertain`() {
        val fixture = Fixture()
        val operation = fixture.prepare()
        fixture.store.acknowledgeAppliedReceipt = false
        val inputs = mutableListOf<CodeReviewInput>()
        assertEquals(ProjectPatchState.APPLIED, fixture.apply(operation.id, onAppliedReviewInput = inputs::add).state)
        assertTrue(inputs.isEmpty())
        assertEquals(1, fixture.files.writes)
    }

    @Test
    fun `human denial, permission changes and view cancellation never write`() {
        val fixture = Fixture()
        val denied = fixture.prepare()
        fixture.approvals.answer = { ApprovalDecision(false, reason = "No") }
        assertEquals(ProjectPatchState.REJECTED, fixture.apply(denied.id).state)

        var allowed = true
        val revoked = fixture.prepare()
        fixture.approvals.answer = {
            allowed = false
            ApprovalDecision(true)
        }
        assertEquals(ProjectPatchState.REJECTED, fixture.apply(revoked.id, mayWrite = { allowed }).state)

        var current = true
        val cancelled = fixture.prepare()
        fixture.approvals.answer = { request ->
            current = false
            assertFalse(assertNotNull(request.isCurrent).invoke())
            ApprovalDecision(true)
        }
        assertEquals(ProjectPatchState.CANCELLED, fixture.apply(cancelled.id, approvalCurrent = { current }).state)
        assertEquals(0, fixture.files.writes)
    }

    @Test
    fun `waiting duplicate returns current state and unbinding does not await human decision`() {
        val fixture = Fixture()
        val operation = fixture.prepare()
        val waiting = CountDownLatch(1)
        val finish = CountDownLatch(1)
        fixture.approvals.answer = {
            waiting.countDown()
            assertTrue(finish.await(3, TimeUnit.SECONDS))
            ApprovalDecision(true)
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<ProjectPatchOperation> { fixture.apply(operation.id) }
            assertTrue(waiting.await(3, TimeUnit.SECONDS))
            val second = executor.submit<ProjectPatchOperation> { fixture.apply(operation.id) }.get(3, TimeUnit.SECONDS)
            assertEquals(ProjectPatchState.WAITING_APPROVAL, second.state)
            executor.submit { fixture.sessions.detach(WORKSPACE, SESSION, fixture.selection) }.get(3, TimeUnit.SECONDS)
            finish.countDown()
            assertEquals(ProjectPatchState.STALE, first.get(3, TimeUnit.SECONDS).state)
            assertEquals(0, fixture.files.writes)
            assertEquals(1, fixture.approvals.requests)
        } finally {
            finish.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `reading expired previews clears edit fragments and reports stale receipts`() {
        val fixture = Fixture()
        val first = fixture.prepare()
        val second = fixture.prepare()
        fixture.now += 1_000

        assertEquals(ProjectPatchState.STALE, fixture.status(first.id).state)
        assertTrue(fixture.service.recent(WORKSPACE, SESSION).all { it.state == ProjectPatchState.STALE })
        assertNull(fixture.store.get(second.id)?.oldText)
        assertNull(fixture.store.get(second.id)?.newText)
        assertEquals(0, fixture.approvals.requests)
    }

    @Test
    fun `restart distinguishes a waiting approval from ambiguous writing and expires unused previews`() {
        val fixture = Fixture()
        val expired = fixture.prepare()
        fixture.now += 1_000
        val waiting = fixture.prepare()
        assertEquals(ProjectPatchState.STALE, fixture.status(expired.id).state)
        val writing = fixture.prepare()
        val abandoned = fixture.prepare()
        fixture.store.transition(waiting.id, ProjectPatchState.PREPARED, ProjectPatchState.WAITING_APPROVAL, fixture.now)
        fixture.store.transition(writing.id, ProjectPatchState.PREPARED, ProjectPatchState.WAITING_APPROVAL, fixture.now)
        fixture.store.transition(writing.id, ProjectPatchState.WAITING_APPROVAL, ProjectPatchState.APPLYING, fixture.now)
        fixture.now += 1_000
        fixture.service.recoverInterrupted()
        assertEquals(ProjectPatchState.STALE, fixture.status(abandoned.id).state)
        assertEquals(ProjectPatchState.CANCELLED, fixture.apply(waiting.id).state)
        assertEquals(ProjectPatchState.UNKNOWN, fixture.apply(writing.id).state)
        for (operation in listOf(expired, abandoned, waiting, writing)) {
            assertNull(fixture.status(operation.id).oldText)
            assertNull(fixture.status(operation.id).newText)
        }
        assertEquals(0, fixture.files.writes)
        assertEquals(0, fixture.approvals.requests)
    }

    @Test
    fun `invalid source substitutions and paths do not create an approval or receipt`() {
        val fixture = Fixture()
        val invalid = assertFailsWith<DevelopmentException> {
            fixture.prepare(newText = "\uD800")
        }
        assertEquals(DevelopmentException.Code.INVALID_UTF8, invalid.code)
        assertFailsWith<IllegalArgumentException> { fixture.prepare(path = "../outside.txt") }
        assertEquals(DevelopmentException.Code.NO_MATCH, assertFailsWith<DevelopmentException> {
            fixture.prepare(oldText = "missing")
        }.code)
        fixture.files.content = WorkspaceFileContent("original\noriginal\n".encodeToByteArray(), "r2")
        assertEquals(DevelopmentException.Code.AMBIGUOUS_MATCH, assertFailsWith<DevelopmentException> { fixture.prepare() }.code)
        assertEquals(0, fixture.approvals.requests)
        assertTrue(fixture.store.operations.isEmpty())
    }

    @Test
    fun `write conflicts are stale while an uncertain backend response is never repeated`() {
        val fixture = Fixture()
        val stale = fixture.prepare()
        fixture.files.writeFailure = WorkspaceFileException(WorkspaceFileException.Code.REVISION_CONFLICT, "Changed")
        assertEquals(ProjectPatchState.STALE, fixture.apply(stale.id).state)
        val unknown = fixture.prepare()
        fixture.files.writeFailure = WorkspaceFileException(WorkspaceFileException.Code.STORAGE_FAILURE, "No result")
        assertEquals(ProjectPatchState.UNKNOWN, fixture.apply(unknown.id).state)
        assertEquals(ProjectPatchState.UNKNOWN, fixture.apply(unknown.id).state)
        assertEquals(2, fixture.files.writes)
    }

    @Test
    fun `a failed completion receipt cannot cause the written patch to be applied again`() {
        val fixture = Fixture()
        val operation = fixture.prepare()
        fixture.store.failAppliedReceipt = true
        val inputs = mutableListOf<CodeReviewInput>()
        assertEquals(ProjectPatchState.UNKNOWN, fixture.apply(operation.id, onAppliedReviewInput = inputs::add).state)
        assertEquals("line one\r\nchanged\r\n", fixture.files.content.bytes.decodeToString())
        assertEquals(ProjectPatchState.UNKNOWN, fixture.apply(operation.id).state)
        assertTrue(inputs.isEmpty())
        assertEquals(1, fixture.files.writes)
    }

    @Test
    fun `line locations count a crlf delimiter once even within the delimiter`() {
        assertEquals(1, replacementLine("one\r\ntwo", 0))
        assertEquals(1, replacementLine("one\r\ntwo", 3))
        assertEquals(1, replacementLine("one\r\ntwo", 4))
        assertEquals(2, replacementLine("one\r\ntwo", 5))
    }

    private class Fixture {
        var now = 2_000L
        val store = Store()
        val files = Files()
        val approvals = Approvals()
        val projects = WorkspaceProjectBindings(files, object : WorkspaceProjectStore {
            private var binding: WorkspaceProjectBinding? = null
            override fun get(workspaceId: String) = binding
            override fun put(workspaceId: String, binding: WorkspaceProjectBinding?) { this.binding = binding }
        })
        val project = assertNotNull(projects.replace(WORKSPACE, null, "project"))
        val sessions = SessionProjectBindings(projects, object : SessionProjectStore {
            private var binding: SessionProjectSelection? = null
            override fun selection(sessionId: String) = binding?.takeIf { it.sessionId == sessionId }
            override fun save(binding: SessionProjectSelection) { this.binding = binding }
            override fun remove(sessionId: String) { binding = null }
        }, files, DevelopmentService(files), { id ->
            when (id) {
                SESSION -> ConversationSession(SESSION, WORKSPACE, "test", 1, 1)
                "child" -> ConversationSession("child", WORKSPACE, "child", 1, 1,
                    parentSessionId = SESSION, kind = SessionKind.SUBAGENT, depth = 1)
                else -> null
            }
        }, { it == WORKSPACE })
        val selection = sessions.bind(WORKSPACE, SESSION, null, project.id, ".", false)
        val service = ProjectPatchService(files, projects, sessions, store, approvals, { now }, proposalTtlMillis = 1_000)

        fun prepare(path: String = "src.txt", oldText: String = "original", newText: String = "changed") =
            service.prepare(WORKSPACE, SESSION, selection, path, files.content.revision, oldText, newText)

        fun apply(
            id: String, mayWrite: () -> Boolean = { true }, approvalCurrent: () -> Boolean = { true },
            reviewMaxBytes: Int = CodeReviewSource.DEFAULT_PATCH_BYTES, onAppliedReviewInput: ((CodeReviewInput) -> Unit)? = null,
        ) = service.apply(WORKSPACE, SESSION, selection, id, mayWrite, approvalCurrent, reviewMaxBytes, onAppliedReviewInput)

        fun status(id: String) = service.status(WORKSPACE, SESSION, id)
    }

    private class Store : ProjectPatchOperationStore {
        val operations = linkedMapOf<String, ProjectPatchOperation>()
        var failAppliedReceipt = false
        var acknowledgeAppliedReceipt = true
        @Synchronized override fun insert(operation: ProjectPatchOperation) {
            check(operations.putIfAbsent(operation.id, operation) == null)
        }
        @Synchronized override fun get(id: String) = operations[id]
        @Synchronized override fun recent(workspaceId: String, sessionId: String, limit: Int): List<ProjectPatchOperation> =
            operations.values.filter { it.workspaceId == workspaceId && it.sessionId == sessionId }
                .sortedWith(compareByDescending<ProjectPatchOperation> { it.createdAtMillis }.thenByDescending { it.id })
                .take(limit)
        @Synchronized override fun transition(
            id: String, expected: ProjectPatchState, next: ProjectPatchState, updatedAtMillis: Long,
            resultRevision: String?, reason: String?,
        ): Boolean {
            val operation = operations[id]?.takeIf { it.state == expected } ?: return false
            if (next == ProjectPatchState.APPLIED && failAppliedReceipt) error("Receipt storage failure")
            operations[id] = operation.copy(state = next, updatedAtMillis = updatedAtMillis,
                resultRevision = resultRevision, reason = reason, oldText = operation.oldText.takeUnless { next.isTerminal },
                newText = operation.newText.takeUnless { next.isTerminal })
            return next != ProjectPatchState.APPLIED || acknowledgeAppliedReceipt
        }
        @Synchronized override fun interrupted() = operations.values.filter {
            it.state == ProjectPatchState.WAITING_APPROVAL || it.state == ProjectPatchState.APPLYING
        }
        @Synchronized override fun expirePrepared(cutoffMillis: Long, updatedAtMillis: Long) {
            operations.values.filter { it.state == ProjectPatchState.PREPARED && it.createdAtMillis <= cutoffMillis }.forEach {
                transition(it.id, ProjectPatchState.PREPARED, ProjectPatchState.STALE, updatedAtMillis, reason = "Patch proposal expired")
            }
        }
    }

    private class Approvals : ApprovalGateway {
        var answer: (ApprovalRequest) -> ApprovalDecision = { ApprovalDecision(true) }
        var requests = 0
        override fun requestApproval(request: ApprovalRequest, timeoutMillis: Long): ApprovalDecision {
            requests++
            return answer(request)
        }
        override fun respond(requestId: String, decision: ApprovalDecision) = error("Not used")
        override fun pendingRequests(): List<ApprovalRequest> = error("Not used")
        override fun clear() = error("Not used")
    }

    private class Files : WorkspaceFileService {
        var content = WorkspaceFileContent("line one\r\noriginal\r\n".encodeToByteArray(), "r1")
        var writeFailure: WorkspaceFileException? = null
        var writes = 0
        fun changeRevision() { content = WorkspaceFileContent(content.bytes, "r2") }
        override fun list(workspaceId: String, relativeDirectory: String, cursor: String?, limit: Int) =
            WorkspaceFilePage(emptyList(), null)
        override fun read(workspaceId: String, relativePath: String, offset: Long, maxBytes: Int): WorkspaceFileContent {
            assertEquals(WORKSPACE, workspaceId)
            assertEquals("project/src.txt", relativePath)
            return content
        }
        override fun replaceExistingAtomically(
            workspaceId: String, relativePath: String, bytes: ByteArray, expectedRevision: String, beforeCommit: () -> Unit,
        ): WorkspaceFileMutation {
            beforeCommit()
            writes++
            writeFailure?.let { throw it }
            check(relativePath == "project/src.txt" && expectedRevision == content.revision)
            content = WorkspaceFileContent(bytes, "r2")
            return WorkspaceFileMutation(content.revision)
        }
        override fun write(workspaceId: String, relativePath: String, bytes: ByteArray, expectedRevision: String?) =
            error("Must use strict replacement")
        override fun delete(workspaceId: String, relativePath: String, expectedRevision: String) = error("Not used")
        override fun move(workspaceId: String, sourceRelativePath: String, destinationRelativePath: String, expectedRevision: String) =
            error("Not used")
    }

    private companion object {
        const val WORKSPACE = "w"
        const val SESSION = "s"
    }
}
