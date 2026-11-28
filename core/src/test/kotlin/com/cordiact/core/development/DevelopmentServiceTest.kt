package com.cordiact.core.development

import com.cordiact.core.file.WorkspaceFileContent
import com.cordiact.core.file.WorkspaceFileEntry
import com.cordiact.core.file.WorkspaceFileException
import com.cordiact.core.file.WorkspaceFilePage
import com.cordiact.core.file.WorkspaceFileService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DevelopmentServiceTest {
    @Test
    fun searchPaginatesInPathAndLineOrderAndBindsCursorToQueryAndWorkspace() {
        val files = Fixture(mapOf(
            "src/z.kt" to "needle\n".encodeToByteArray(),
            "src/a.kt" to "one\r\nneedle here\r\nneedle again\r\n".encodeToByteArray(),
            "src/binary" to byteArrayOf(0xff.toByte(), 0),
            "memory/note.md" to "needle\n".encodeToByteArray(),
        ))
        val service = DevelopmentService(files, "memory")
        val first = service.search("w", "needle", "", null, 2)
        assertEquals(listOf("src/a.kt" to 2, "src/a.kt" to 3), first.matches.map { it.path to it.line })
        val cursor = assertNotNull(first.nextCursor)
        val second = service.search("w", "needle", "", cursor, 2)
        assertEquals("src/z.kt", second.matches.single().path)
        assertNull(second.nextCursor)
        assertTrue(files.reads.none { it.startsWith("memory/") })
        assertFailure(DevelopmentException.Code.INVALID_ARGUMENT) { service.search("w", "one", "", cursor, 2) }
        assertFailure(DevelopmentException.Code.INVALID_ARGUMENT) { service.search("other", "needle", "", cursor, 2) }
    }

    @Test
    fun linesUseTheObservedRevisionAndDoNotInventAnEndOfFileLine() {
        val files = Fixture(mapOf("src/Main.kt" to "first\r\n第二行\r\nlast\r\n".encodeToByteArray()))
        val service = DevelopmentService(files)
        val first = service.readLines("w", "src/Main.kt", 2, 1, null)
        assertEquals(listOf("第二行"), first.lines)
        assertEquals(3, first.nextLine)
        assertEquals(SourceLines(first.revision, listOf("last"), null),
            service.readLines("w", "src/Main.kt", 3, 100, first.revision))
        assertFailure(DevelopmentException.Code.STALE) { service.readLines("w", "src/Main.kt", 3, 1, "old") }
        assertFailure(DevelopmentException.Code.INVALID_ARGUMENT) { service.readLines("w", "../other", 1, 1, null) }
    }

    @Test
    fun instructionsIncludeTargetDirectoryAndReportOmissions() {
        val root = "r".repeat(8_192)
        val files = Fixture(mapOf(
            "AGENTS.md" to root.encodeToByteArray(),
            "src/AGENTS.md" to "s".repeat(8_192).encodeToByteArray(),
            "src/main/AGENTS.md" to "omitted".encodeToByteArray(),
            "src/main/kotlin/AGENTS.md" to "例".repeat(3_000).encodeToByteArray(),
        ))
        val service = DevelopmentService(files, "memory")
        val sources = service.instructions("w", "src/main/kotlin")
        assertEquals(listOf("AGENTS.md", "src/AGENTS.md", "src/main/AGENTS.md", "src/main/kotlin/AGENTS.md"),
            sources.map { it.path })
        assertEquals(listOf("AVAILABLE", "AVAILABLE", "TOTAL_LIMIT", "FILE_LIMIT"), sources.map { it.status.name })
        assertEquals(root, sources.first().text)
        assertNull(sources.last().text)
        assertFailure(DevelopmentException.Code.INVALID_ARGUMENT) { service.instructions("w", "memory") }
        assertFailure(DevelopmentException.Code.INVALID_ARGUMENT) { service.readLines("w", "memory/note.md", 1, 1, null) }
    }

    @Test
    fun previewIsReadOnlyAndRejectsStaleMissingAndOverlappingMatches() {
        val file = "src/Main.kt"
        val files = Fixture(mapOf(file to "before\nkeep\naaa\n".encodeToByteArray()))
        val service = DevelopmentService(files)
        assertEquals(TextPatchPreview(file, "revision", 2, "keep", "changed"),
            service.preview("w", file, "revision", "keep", "changed"))
        assertFailure(DevelopmentException.Code.STALE) { service.preview("w", file, "old", "keep", "changed") }
        assertFailure(DevelopmentException.Code.NO_MATCH) { service.preview("w", file, "revision", "missing", "changed") }
        assertFailure(DevelopmentException.Code.AMBIGUOUS_MATCH) { service.preview("w", file, "revision", "aa", "changed") }
    }

    private fun assertFailure(code: DevelopmentException.Code, action: () -> Unit) {
        assertEquals(code, assertFailsWith<DevelopmentException> { action() }.code)
    }

    private class Fixture(private val values: Map<String, ByteArray>) : WorkspaceFileService {
        val reads = mutableListOf<String>()

        override fun list(workspaceId: String, relativeDirectory: String, cursor: String?, limit: Int): WorkspaceFilePage {
            val prefix = if (relativeDirectory.isEmpty()) "" else "$relativeDirectory/"
            val entries = values.keys.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix).substringBefore('/') }
                .distinct().sorted().map { name ->
                    val item = values[prefix + name]
                    WorkspaceFileEntry(name, item == null, item?.size?.toLong() ?: 0L, null)
                }
            val offset = cursor?.toInt() ?: 0
            val page = entries.drop(offset).take(limit)
            return WorkspaceFilePage(page, (offset + page.size).takeIf { it < entries.size }?.toString())
        }

        override fun read(workspaceId: String, relativePath: String, offset: Long, maxBytes: Int): WorkspaceFileContent {
            reads += relativePath
            val bytes = values[relativePath]
                ?: throw WorkspaceFileException(WorkspaceFileException.Code.FILE_NOT_FOUND, "missing")
            val end = minOf(offset.toInt() + maxBytes, bytes.size)
            return WorkspaceFileContent(bytes.copyOfRange(offset.toInt(), end), "revision")
        }

        override fun write(workspaceId: String, relativePath: String, bytes: ByteArray, expectedRevision: String?) =
            error("Development tools must not write")
        override fun delete(workspaceId: String, relativePath: String, expectedRevision: String) = error("Unexpected delete")
        override fun move(workspaceId: String, sourceRelativePath: String, destinationRelativePath: String, expectedRevision: String) =
            error("Unexpected move")
    }
}
