package com.cordiact.core.development

import com.cordiact.core.conversation.ConversationSession
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.file.WorkspaceFileContent
import com.cordiact.core.file.WorkspaceFileEntry
import com.cordiact.core.file.WorkspaceFileException
import com.cordiact.core.file.WorkspaceFilePage
import com.cordiact.core.file.WorkspaceFileService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionProjectBindingsTest {
    @Test
    fun staleSelectionNeverRunsTheOperationWithWorkspaceScope() {
        val fixture = Fixture()
        val selection = fixture.bind()

        assertEquals(fixture.project, fixture.bindings.withExpected(WORKSPACE, OWNER, selection) { it })
        assertStale { fixture.bindings.withExpected(WORKSPACE, OWNER, null) { error("Workspace fallback") } }
        fixture.bindings.detach(WORKSPACE, OWNER, selection)
        assertStale { fixture.bindings.withExpected(WORKSPACE, OWNER, selection) { error("Detached selection fell back") } }
        assertNull(fixture.bindings.withExpected(WORKSPACE, OWNER, null) { it })

        val rebound = fixture.bind()
        fixture.projects.replace(WORKSPACE, fixture.project, null)
        val replacement = assertNotNull(fixture.projects.replace(WORKSPACE, null, fixture.project.relativeRoot))
        assertNotEquals(fixture.project.id, replacement.id)
        assertFalse(fixture.bindings.status(WORKSPACE, OWNER).isCurrent)
        assertStale { fixture.bindings.withExpected(WORKSPACE, OWNER, rebound) { error("Revoked project fell back") } }
        assertStale { fixture.bindings.captureTurn(WORKSPACE, OWNER) }
        assertStale { fixture.bindings.withExpected(WORKSPACE, OWNER, null) { error("Stale bound session fell back") } }
    }

    @Test
    fun sameRootAndCwdRebindIssuesANewSelectionGeneration() {
        val fixture = Fixture()
        val original = fixture.bind(cwd = "src")
        val rebound = fixture.bind(expected = original, cwd = "src")

        assertEquals(original.copy(selectionId = rebound.selectionId), rebound)
        assertNotEquals(original.selectionId, rebound.selectionId)
        assertStale { fixture.bindings.withExpected(WORKSPACE, OWNER, original) { error("ABA matched old selection") } }
        assertStale { fixture.bindings.detach(WORKSPACE, OWNER, original) }
        assertEquals(rebound, assertNotNull(fixture.bindings.captureTurn(WORKSPACE, OWNER)).selection)
    }

    @Test
    fun deletingWorkingDirectoryMakesEvenAnUntrustedSelectionStale() {
        val fixture = Fixture()
        val selection = fixture.bind(cwd = "src")
        fixture.files.removeDirectory("projects/demo/src")

        val status = fixture.bindings.status(WORKSPACE, OWNER)
        assertEquals(selection, status.selection)
        assertEquals(fixture.project, status.project)
        assertFalse(status.isCurrent)
        assertFalse(status.instructionsCurrent)
        assertStale { fixture.bindings.captureTurn(WORKSPACE, OWNER) }
        assertStale { fixture.bindings.withCurrentScope(WORKSPACE, OWNER) { error("Missing cwd reached scope") } }

        val rebound = fixture.bind(expected = selection, cwd = ".")
        assertEquals(rebound, assertNotNull(fixture.bindings.captureTurn(WORKSPACE, OWNER)).selection)
    }

    @Test
    fun trustedInstructionsMatchTheApprovedDirectoryChainAndEachRevision() {
        val fixture = Fixture()
        val root = fixture.preview(".")
        val nested = fixture.preview("src/main")
        assertEquals(listOf("AGENTS.md"), root.map { it.path })
        assertEquals(listOf("AGENTS.md", "src/AGENTS.md", "src/main/AGENTS.md"), nested.map { it.path })
        assertEquals(RepositoryInstruction.Status.INVALID_UTF8, nested.last().status)
        assertStale { fixture.bind(cwd = "src/main", trusted = true, approved = root.revisions()) }
        assertStale { fixture.bind(cwd = "src/main", trusted = true, approved = nested.revisions().reversed()) }
        assertFailsWith<IllegalArgumentException> { fixture.preview("../other") }
        assertNull(fixture.bindings.captureTurn(WORKSPACE, OWNER))

        val selection = fixture.bind(cwd = "src/main", trusted = true, approved = nested.revisions())
        val captured = assertNotNull(fixture.bindings.captureTurn(WORKSPACE, OWNER))
        assertEquals(nested, captured.instructions)
        assertTrue(fixture.bindings.status(WORKSPACE, OWNER).instructionsCurrent)
        assertTrue(captured.modelContext().contains("`src/main`"))
        assertTrue(captured.modelContext().contains("root instruction"))
        assertTrue(captured.modelContext().contains("nested instruction"))
        assertFalse(captured.modelContext().contains("workspace instruction"))
        assertFalse(captured.modelContext().contains("sibling instruction"))
        assertFalse(captured.modelContext().contains("src/main/AGENTS.md"))

        // Even the same visible bytes must be approved again when the underlying revision changes.
        fixture.files.put("projects/demo/src/AGENTS.md", "nested instruction", "nested-v2")
        assertFalse(fixture.bindings.status(WORKSPACE, OWNER).instructionsCurrent)
        assertStale { fixture.bindings.captureTurn(WORKSPACE, OWNER, selection) }
        assertStale { fixture.bind(expected = selection, cwd = "src/main", trusted = true, approved = nested.revisions()) }
        val refreshed = fixture.preview("src/main")
        assertEquals("nested-v2", refreshed[1].revision)
        val newSelection = fixture.bind(expected = selection, cwd = "src/main", trusted = true, approved = refreshed.revisions())
        assertEquals(refreshed, fixture.bindings.captureTurn(WORKSPACE, OWNER, newSelection).instructions)
        val untrusted = fixture.bind(expected = newSelection, cwd = "src/main")
        assertTrue(fixture.bindings.captureTurn(WORKSPACE, OWNER, untrusted).instructions.isEmpty())
    }

    @Test
    fun inheritedSelectionRequiresAContinuousActiveAncestryToTheOwningSession() {
        val fixture = Fixture()
        fixture.session("child", parent = OWNER, kind = SessionKind.SUBAGENT, depth = 1)
        fixture.session("grandchild", parent = "child", kind = SessionKind.ORCHESTRATION, depth = 2)
        assertNull(fixture.bindings.captureTurn(WORKSPACE, "grandchild"))
        assertNull(fixture.bindings.withExpected(WORKSPACE, "grandchild", null) { it })

        val selected = fixture.bind(cwd = "src", trusted = true, approved = fixture.preview("src").revisions())
        fixture.session("unrelated")
        fixture.session("unrelated-child", parent = "unrelated", kind = SessionKind.SUBAGENT, depth = 1)
        fixture.session("foreign", workspaceId = "foreign-ws", parent = OWNER, kind = SessionKind.SUBAGENT, depth = 1)
        fixture.session("ambiguous", parent = "child", kind = SessionKind.SUBAGENT, depth = 1)
        fixture.session("missing-parent", parent = "missing", kind = SessionKind.SUBAGENT, depth = 2)
        fixture.session("malformed-user", parent = OWNER, depth = 1)

        assertEquals(fixture.project, fixture.bindings.withExpected(WORKSPACE, "child", selected) { it })
        val inherited = fixture.bindings.captureTurn(WORKSPACE, "grandchild", selected)
        assertEquals(selected, inherited.selection)
        assertEquals(listOf("AGENTS.md", "src/AGENTS.md"), inherited.instructions.map { it.path })
        assertEquals(inherited, fixture.bindings.captureTurn(WORKSPACE, "grandchild"))
        assertStale { fixture.bindings.withExpected(WORKSPACE, "grandchild", null) { error("Bound ancestry fell back to workspace") } }
        assertStale { fixture.bindings.bind(WORKSPACE, "child", null, fixture.project.id, ".", false) }
        listOf("unrelated", "unrelated-child", "foreign", "ambiguous", "missing-parent", "malformed-user", "unknown")
            .forEach { id -> assertStale { fixture.bindings.withExpected(WORKSPACE, id, selected) { error("Wrong ancestry: $id") } } }
        assertStale { fixture.bindings.withExpected(WORKSPACE, null, selected) { error("Missing caller inherited a selection") } }
        assertStale { fixture.bindings.withExpected("foreign-ws", "foreign", selected) { error("Cross-workspace inheritance") } }

        fixture.session("child", parent = OWNER, kind = SessionKind.SUBAGENT, depth = 1, archived = true)
        assertStale { fixture.bindings.captureTurn(WORKSPACE, "grandchild", selected) }
        fixture.session(OWNER, archived = true)
        assertStale { fixture.bindings.captureTurn(WORKSPACE, OWNER, selected) }
    }

    private fun assertStale(action: () -> Unit) {
        assertEquals(DevelopmentException.Code.STALE, assertFailsWith<DevelopmentException>(block = action).code)
    }

    private fun List<RepositoryInstruction>.revisions() = map { ProjectInstructionRevision(it.path, it.revision, it.status) }

    private class Fixture {
        val files = Files()
        private val sessions = mutableMapOf<String, ConversationSession>()
        private val registeredProjects = mutableMapOf<String, WorkspaceProjectBinding>()
        private val selections = mutableMapOf<String, SessionProjectSelection>()
        val projects = WorkspaceProjectBindings(files, object : WorkspaceProjectStore {
            override fun get(workspaceId: String) = registeredProjects[workspaceId]
            override fun put(workspaceId: String, binding: WorkspaceProjectBinding?) {
                if (binding == null) registeredProjects.remove(workspaceId) else registeredProjects[workspaceId] = binding
            }
        })
        val bindings = SessionProjectBindings(projects, object : SessionProjectStore {
            override fun selection(sessionId: String) = selections[sessionId]
            override fun save(binding: SessionProjectSelection) { selections[binding.sessionId] = binding }
            override fun remove(sessionId: String) { selections.remove(sessionId) }
        }, files, DevelopmentService(files), sessions::get, workspaceActive = { it == WORKSPACE })
        val project = assertNotNull(projects.replace(WORKSPACE, null, "projects/demo"))

        init { session(OWNER) }

        fun session(id: String, workspaceId: String = WORKSPACE, parent: String? = null,
            kind: SessionKind = SessionKind.USER, depth: Int = 0, archived: Boolean = false) {
            sessions[id] = ConversationSession(id, workspaceId, id, 1L, 1L, parentSessionId = parent, kind = kind,
                depth = depth, archivedAtMillis = 2L.takeIf { archived })
        }

        fun bind(expected: SessionProjectSelection? = null, cwd: String = ".", trusted: Boolean = false,
            approved: List<ProjectInstructionRevision>? = null) =
            bindings.bind(WORKSPACE, OWNER, expected, project.id, cwd, trusted, approvedInstructions = approved)

        fun preview(cwd: String) = bindings.previewInstructions(WORKSPACE, OWNER, project.id, cwd)
    }

    private class Files : WorkspaceFileService {
        private val sources = mutableMapOf<String, WorkspaceFileContent>()

        init {
            put("AGENTS.md", "workspace instruction", "workspace-v1")
            put("projects/demo/AGENTS.md", "root instruction", "root-v1")
            put("projects/demo/src/AGENTS.md", "nested instruction", "nested-v1")
            put("projects/demo/other/AGENTS.md", "sibling instruction", "sibling-v1")
            sources["projects/demo/src/main/AGENTS.md"] = WorkspaceFileContent(byteArrayOf(0xff.toByte()), "invalid-v1")
        }

        fun put(path: String, text: String, revision: String) {
            sources[path] = WorkspaceFileContent(text.encodeToByteArray(), revision)
        }

        fun removeDirectory(path: String) {
            sources.keys.removeAll { it.startsWith("$path/") }
        }

        override fun list(workspaceId: String, relativeDirectory: String, cursor: String?, limit: Int): WorkspaceFilePage {
            val prefix = "$relativeDirectory/"
            val files = sources.keys.filter { workspaceId == WORKSPACE && it.startsWith(prefix) }
            if (files.isEmpty()) throw WorkspaceFileException(WorkspaceFileException.Code.FILE_NOT_FOUND, "Unknown directory")
            return WorkspaceFilePage(files.map { it.removePrefix(prefix).substringBefore('/') }.distinct().take(limit).map { name ->
                val source = sources[prefix + name]
                WorkspaceFileEntry(name, source == null, source?.bytes?.size?.toLong() ?: 0L, source?.revision)
            }, null)
        }

        override fun read(workspaceId: String, relativePath: String, offset: Long, maxBytes: Int): WorkspaceFileContent =
            sources[relativePath]?.takeIf { workspaceId == WORKSPACE }
                ?: throw WorkspaceFileException(WorkspaceFileException.Code.FILE_NOT_FOUND, "Unknown source")

        override fun write(workspaceId: String, relativePath: String, bytes: ByteArray, expectedRevision: String?) = error("Unexpected write")
        override fun delete(workspaceId: String, relativePath: String, expectedRevision: String) = error("Unexpected delete")
        override fun move(workspaceId: String, sourceRelativePath: String, destinationRelativePath: String, expectedRevision: String) =
            error("Unexpected move")
    }

    private companion object {
        const val WORKSPACE = "workspace"
        const val OWNER = "owner"
    }
}
