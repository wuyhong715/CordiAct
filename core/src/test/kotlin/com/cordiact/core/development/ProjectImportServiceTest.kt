package com.cordiact.core.development

import com.cordiact.core.file.WorkspaceFileMutation
import com.cordiact.core.file.WorkspaceFilePage
import com.cordiact.core.file.WorkspaceFileService
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProjectImportServiceTest {
    @Test
    fun `abandons a staged import if the project changed while copying`() = withWorkspace { root ->
        val store = Store()
        val projects = projects(root, store)
        val imports = ProjectImportService({ root }, projects)
        File(root, "existing").mkdir()
        val source = Directory("example", listOf(ProjectDirectoryEntry("file", "main.kt", false))) {
            projects.replace("workspace", null, "existing")
            "initial"
        }

        assertFailsWith<IllegalStateException> { imports.importDirectory("workspace", null, source) }

        assertEquals("existing", projects.current("workspace")?.relativeRoot)
        assertTrue(File(root, "projects").list().orEmpty().isEmpty())
        assertTrue(stages(root).isEmpty())
    }

    @Test
    fun `skips hidden source entries and recovers interrupted staging before publishing`() = withWorkspace { root ->
        val store = Store()
        val projects = projects(root, store)
        val imports = ProjectImportService({ root }, projects)
        val abandoned = File(root, ".cordiact-project-imports/import-before-restart").apply { mkdirs() }
        File(abandoned, "partial.txt").writeText("incomplete")
        val source = Directory("example", listOf(
            ProjectDirectoryEntry("hidden", ".git", true),
            ProjectDirectoryEntry("secret", ".env", false),
            ProjectDirectoryEntry("visible", "AGENTS.md", false),
        )) { id ->
            assertEquals("visible", id)
            "Keep test fixtures small."
        }

        val project = imports.importDirectory("workspace", null, source)

        assertEquals(project, projects.current("workspace"))
        assertEquals("Keep test fixtures small.", File(root, "${project.relativeRoot}/AGENTS.md").readText())
        assertTrue(stages(root).isEmpty())
        assertTrue(!File(root, "${project.relativeRoot}/.env").exists())
    }

    @Test
    fun `refuses unsafe names duplicate IDs and excess bytes with no publication`() = withWorkspace { root ->
        val store = Store()
        val projects = projects(root, store)
        val imports = ProjectImportService({ root }, projects, ProjectImportLimits(maxEntries = 3, maxTotalBytes = 8, maxFileBytes = 6))
        val first = ProjectDirectoryEntry("file", "a.txt", false)
        val invalid = listOf(
            listOf(ProjectDirectoryEntry("bad", "../outside", false)),
            listOf(first, first.copy(name = "same-id.txt")),
            listOf(first, first.copy(id = "different-id")),
            listOf(first, first.copy(id = "next", name = "b.txt")),
            listOf(first.copy(id = "large")),
            List(4) { index -> ProjectDirectoryEntry("ignored-$index", ".hidden-$index", false) },
        )
        for (entries in invalid) {
            val source = Directory("example", entries) { id -> if (id == "large") "1234567" else "12345" }
            assertFailsWith<Exception> { imports.importDirectory("workspace", null, source) }
            assertNull(projects.current("workspace"))
            assertTrue(File(root, "projects").list().orEmpty().isEmpty())
            assertTrue(stages(root).isEmpty())
        }
    }

    @Test
    fun `cancellation during copy leaves the old registration and no staged folder`() = withWorkspace { root ->
        val store = Store()
        val projects = projects(root, store)
        val imports = ProjectImportService({ root }, projects)
        File(root, "existing").mkdir()
        val existing = projects.replace("workspace", null, "existing")
        val source = Directory("sample", listOf(ProjectDirectoryEntry("file", "main.kt", false))) {
            Thread.currentThread().interrupt()
            "content"
        }

        try {
            assertFailsWith<InterruptedException> { imports.importDirectory("workspace", existing, source) }
        } finally {
            Thread.interrupted()
        }

        assertEquals(existing, projects.current("workspace"))
        assertTrue(File(root, "projects").list().orEmpty().isEmpty())
        assertTrue(stages(root).isEmpty())
    }

    @Test
    fun `preserves a complete copy when the registration result is uncertain`() = withWorkspace { root ->
        val store = Store()
        val projects = projects(root, store)
        val imports = ProjectImportService({ root }, projects)
        val source = Directory("sample", listOf(ProjectDirectoryEntry("file", "main.kt", false))) { "old content\n" }
        store.failAfterWrite = true

        val failure = assertFailsWith<ProjectImportException> { imports.importDirectory("workspace", null, source) }

        val project = requireNotNull(projects.current("workspace"))
        assertTrue(project.relativeRoot in failure.message.orEmpty())
        assertEquals("old content\n", File(root, "${project.relativeRoot}/main.kt").readText())
        assertTrue(stages(root).isEmpty())
    }

    private fun projects(root: File, store: Store): WorkspaceProjectBindings {
        val directories = object : WorkspaceFileService {
            override fun list(workspaceId: String, relativeDirectory: String, cursor: String?, limit: Int): WorkspaceFilePage {
                check(File(root, relativeDirectory).isDirectory)
                return WorkspaceFilePage(emptyList(), null)
            }
            override fun read(workspaceId: String, relativePath: String, offset: Long, maxBytes: Int) = error("Unused")
            override fun write(workspaceId: String, relativePath: String, bytes: ByteArray, expectedRevision: String?) = error("Unused")
            override fun delete(workspaceId: String, relativePath: String, expectedRevision: String): WorkspaceFileMutation = error("Unused")
            override fun move(workspaceId: String, sourceRelativePath: String, destinationRelativePath: String, expectedRevision: String) = error("Unused")
        }
        return WorkspaceProjectBindings(directories, store)
    }

    private class Store : WorkspaceProjectStore {
        private var active: WorkspaceProjectBinding? = null
        var failAfterWrite = false
        override fun get(workspaceId: String) = active
        override fun put(workspaceId: String, binding: WorkspaceProjectBinding?) {
            active = binding
            check(!failAfterWrite) { "Registration acknowledgment was lost" }
        }
    }

    private class Directory(
        override val rootName: String,
        private val entries: List<ProjectDirectoryEntry>,
        private val content: (String) -> String,
    ) : ProjectDirectorySource {
        override val rootId = "root"
        override fun forEachChild(directoryId: String, visit: (ProjectDirectoryEntry) -> Unit) {
            check(directoryId == rootId)
            entries.forEach(visit)
        }
        override fun openFile(id: String) = ByteArrayInputStream(content(id).encodeToByteArray())
    }

    private fun stages(workspace: File): List<File> = File(workspace, ".cordiact-project-imports").listFiles().orEmpty().toList()

    private fun withWorkspace(block: (File) -> Unit) {
        val root = Files.createTempDirectory("cordiact-project-import").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }
}
