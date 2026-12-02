package com.cordiact.core.development

import com.cordiact.core.action.ApprovalDecision
import com.cordiact.core.action.ApprovalGateway
import com.cordiact.core.action.ApprovalRequest
import com.cordiact.core.conversation.ConversationSession
import com.cordiact.core.file.WorkspaceFileContent
import com.cordiact.core.file.WorkspaceFileMutation
import com.cordiact.core.file.WorkspaceFilePage
import com.cordiact.core.file.WorkspaceFileService
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProjectChangeSetsTest {
    @Test
    fun taskApprovalReusesExactScopeAndUndoRestoresBothFiles() = fixture { setup ->
        val service = setup.service()
        val authorization = assertNotNull(service.authorizeTask(setup.selection, setOf("a.js", "b.js"), 2, { true }, { true }))
        val batch = service.prepare(setup.selection, setup.edits())
        assertTrue(batch.unifiedDiff().contains("diff --git a/b.js b/b.js"))
        assertEquals("before b\n", setup.files.text("b"))
        assertEquals(ChangeSetState.APPLIED, service.change(setup.selection, batch.id, false, { true }, { true }, authorization).state)
        assertEquals(1, setup.approvals)
        assertEquals("after a\n", setup.files.text("a"))
        assertEquals("after b\n", setup.files.text("b"))
        assertEquals(ChangeSetState.APPLIED, setup.service().status(setup.selection, batch.id).state)
        assertEquals(ChangeSetState.UNDONE, service.change(setup.selection, batch.id, true, { true }, { true }).state)
        assertEquals("before a\n", setup.files.text("a"))
        assertEquals("before b\n", setup.files.text("b"))
        assertEquals(2, setup.approvals)
    }

    @Test
    fun taskBudgetAndVerificationSurviveRestartButNeedRenewedApproval() = fixture { setup ->
        val service = setup.service()
        val paths = setOf("a.js", "b.js")
        val taskId = assertNotNull(service.authorizeTask(
            setup.selection, paths, 1, { true }, { true }, "Fix calculations", "test.js",
        ))
        service.beginVerification(setup.selection, taskId, "test.js")
        service.finishVerification(setup.selection, taskId, ProjectTaskVerification("test.js", "fixture-revision", "FAILED"))
        val batch = service.prepare(setup.selection, setup.edits())
        assertEquals(ChangeSetState.APPLIED, service.change(setup.selection, batch.id, false, { true }, { true }, taskId).state)
        assertEquals(ProjectTaskState.BUDGET_EXHAUSTED, service.developmentStatus(setup.selection).task?.state)

        val restarted = setup.service()
        val paused = assertNotNull(restarted.developmentStatus(setup.selection).task)
        assertEquals(ProjectTaskState.PAUSED, paused.state)
        assertEquals(0, paused.applicationsRemaining)
        assertEquals("fixture-revision", paused.latestVerification?.revision)
        assertEquals(taskId, restarted.authorizeTask(
            setup.selection, paths, 1, { true }, { true }, "Fix calculations", "test.js",
        ))
        assertEquals(ProjectTaskState.BUDGET_EXHAUSTED, restarted.developmentStatus(setup.selection).task?.state)
        assertEquals(ProjectTaskState.CANCELLED, restarted.closeTask(setup.selection, taskId, cancel = true).state)
    }

    @Test
    fun preflightRejectsConflictsWithoutApplyingOtherFiles() = fixture { setup ->
        val service = setup.service()
        val batch = service.prepare(setup.selection, setup.edits())
        setup.files.contents["project/b.js"] = WorkspaceFileContent("manual\n".encodeToByteArray(), "r2")
        assertEquals(ChangeSetState.CONFLICT, service.change(setup.selection, batch.id, false, { true }, { true }).state)
        assertEquals("before a\n", setup.files.text("a"))
        assertEquals("manual\n", setup.files.text("b"))
    }

    @Test
    fun interruptedApplicationReconstructsPartialStateAndSupportsUndo() = fixture { setup ->
        val service = setup.service()
        val batch = service.prepare(setup.selection, setup.edits())
        // Simulate the durable state after the first file replacement and before the second.
        setup.journal.save(batch.copy(state = ChangeSetState.APPLYING))
        setup.files.contents["project/a.js"] = WorkspaceFileContent("after a\n".encodeToByteArray(), "r2")
        val restarted = setup.service()
        assertEquals(ChangeSetState.PARTIAL, restarted.status(setup.selection, batch.id).state)
        assertEquals(ChangeSetState.UNDONE, restarted.change(setup.selection, batch.id, true, { true }, { true }).state)
        assertEquals("before a\n", setup.files.text("a"))
        assertEquals("before b\n", setup.files.text("b"))
    }

    private fun fixture(scenario: (Fixture) -> Unit) {
        val directory = createTempDirectory("change-sets-test").toFile()
        try {
            scenario(Fixture(directory))
        } finally {
            directory.deleteRecursively()
        }
    }

    private class Fixture(directory: File) {
        val files = TestFiles()
        val journal = ProjectChangeJournal(directory)
        var approvals = 0
        val projects = WorkspaceProjectBindings(files, object : WorkspaceProjectStore {
            private var binding: WorkspaceProjectBinding? = null
            override fun get(workspaceId: String) = binding
            override fun put(workspaceId: String, binding: WorkspaceProjectBinding?) { this.binding = binding }
        })
        val project = assertNotNull(projects.replace("workspace", null, "project"))
        val sessions = SessionProjectBindings(projects, object : SessionProjectStore {
            private var binding: SessionProjectSelection? = null
            override fun selection(sessionId: String) = binding
            override fun save(binding: SessionProjectSelection) { this.binding = binding }
            override fun remove(sessionId: String) { binding = null }
        }, files, DevelopmentService(files), { ConversationSession(it, "workspace", "test", 1, 1) }, { true })
        val selection = sessions.bind("workspace", "session", null, project.id, ".", false)
        private val approval = object : ApprovalGateway {
            override fun requestApproval(request: ApprovalRequest, timeoutMillis: Long): ApprovalDecision {
                approvals++
                return ApprovalDecision(true)
            }

            override fun respond(requestId: String, decision: ApprovalDecision) = error("Not used")
            override fun pendingRequests(): List<ApprovalRequest> = emptyList()
            override fun clear() = Unit
        }

        fun service() = ProjectChangeSets(files, projects, sessions, journal, approval)
        fun edits() = listOf("a", "b").map { ProjectTextEdit("$it.js", "r1", "before", "after") }
    }

    private class TestFiles : WorkspaceFileService {
        val contents = listOf("a", "b").associateTo(mutableMapOf()) {
            "project/$it.js" to WorkspaceFileContent("before $it\n".encodeToByteArray(), "r1")
        }

        fun text(name: String) = contents.getValue("project/$name.js").bytes.decodeToString()
        override fun list(workspaceId: String, relativeDirectory: String, cursor: String?, limit: Int) =
            WorkspaceFilePage(emptyList(), null)

        override fun read(workspaceId: String, relativePath: String, offset: Long, maxBytes: Int) = contents.getValue(relativePath)

        override fun replaceExistingAtomically(
            workspaceId: String, relativePath: String, bytes: ByteArray, expectedRevision: String, beforeCommit: () -> Unit,
        ): WorkspaceFileMutation {
            check(contents.getValue(relativePath).revision == expectedRevision)
            beforeCommit()
            val revision = expectedRevision + "1"
            contents[relativePath] = WorkspaceFileContent(bytes, revision)
            return WorkspaceFileMutation(revision)
        }

        override fun write(workspaceId: String, relativePath: String, bytes: ByteArray, expectedRevision: String?) = error("Not used")
        override fun delete(workspaceId: String, relativePath: String, expectedRevision: String) = error("Not used")
        override fun move(workspaceId: String, sourceRelativePath: String, destinationRelativePath: String, expectedRevision: String) = error("Not used")
    }
}
