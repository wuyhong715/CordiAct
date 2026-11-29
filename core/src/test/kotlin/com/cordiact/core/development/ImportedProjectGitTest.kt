package com.cordiact.core.development

import com.cordiact.core.file.MAX_READ_BYTES
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.eclipse.jgit.diff.DiffEntry.DEV_NULL
import org.eclipse.jgit.patch.Patch

class ImportedProjectGitTest {
    @Test
    fun `review compares creations edits and deletions against the immutable import`() = withProject { root ->
        root.resolve("src").mkdir()
        root.resolve("src/edited.txt").writeText("old content\n")
        root.resolve("delete.txt").writeText("deleted content\n")
        val git = ImportedProjectGit()
        val baseline = git.capture(root)
        val metadata = root.resolve(".cordiact-import-base")
        assertTrue(Regex("[a-f0-9]{40}").matches(baseline))
        assertFalse(root.resolve(".git").exists())
        val before = snapshotFiles(metadata)
        assertEquals(setOf("delete.txt", "src/edited.txt"), before.keys)
        assertContentEquals(ByteArray(0), git.diff(root, baseline, 2048))

        root.resolve("src/edited.txt").writeText("updated content\n")
        assertTrue(root.resolve("delete.txt").delete())
        root.resolve("created.txt").writeText("created content\n")
        root.resolve(".cordiact-import-baseline").writeText(baseline)
        root.resolve(".secret").writeText("private root file\n")
        root.resolve("src/.hidden").mkdir()
        root.resolve("src/.hidden/token.txt").writeText("private nested file\n")

        val patch = git.diff(root, baseline, 2048)
        val parsed = Patch().apply { parse(patch, 0, patch.size) }
        assertTrue(parsed.errors.isEmpty(), parsed.errors.joinToString())
        assertEquals(setOf(DEV_NULL to "created.txt", "delete.txt" to DEV_NULL, "src/edited.txt" to "src/edited.txt"),
            parsed.files.map { it.oldPath to it.newPath }.toSet())
        val text = patch.decodeToString()
        for (line in listOf("+created content", "-deleted content", "-old content", "+updated content")) {
            assertTrue(text.lineSequence().contains(line), line)
        }
        assertEquals(before, snapshotFiles(metadata))
        assertContentEquals(patch, git.diff(root, baseline, patch.size))
        assertFailsWith<IllegalArgumentException> { git.diff(root, baseline, patch.size - 1) }
        assertFailsWith<FileAlreadyExistsException> { git.capture(root) }
    }

    @Test
    fun `worktree scan enforces entry total byte and per file limits`() = withProject { root ->
        val git = ImportedProjectGit(ProjectImportLimits(maxEntries = 2, maxTotalBytes = 40, maxFileBytes = 24))
        root.resolve("one.txt").writeText("a".repeat(20))
        val baseline = git.capture(root)
        val second = root.resolve("two.txt")
        second.writeText("b".repeat(21))
        assertFailsWith<IllegalArgumentException> { git.diff(root, baseline, 2048) }
        second.writeText("b".repeat(25))
        assertFailsWith<IllegalArgumentException> { git.diff(root, baseline, 2048) }
        second.writeText("b".repeat(4))
        root.resolve(".hidden").writeText("not scanned")
        assertFailsWith<IllegalArgumentException> { git.diff(root, baseline, 2048) }
        assertTrue(root.resolve(".hidden").delete())
        assertTrue(git.diff(root, baseline, 2048).decodeToString().contains("+bbbb"))
    }

    @Test
    fun `ignores imported git metadata and rejects worktree links and a changed baseline`() = withProject { root ->
        val git = ImportedProjectGit()
        val source = root.resolve("source.txt").apply { writeText("original\n") }
        val ignored = root.resolve(".git/objects/info/alternates").apply { parentFile.mkdirs() }
        ignored.writeText("/unexpected\n")
        val baseline = git.capture(root)
        val stored = root.resolve(".cordiact-import-base/source.txt")
        Files.createSymbolicLink(root.resolve("link.txt").toPath(), source.toPath())
        assertFailsWith<IllegalArgumentException> { git.diff(root, baseline, 2048) }
        assertTrue(root.resolve("link.txt").delete())
        assertContentEquals(ByteArray(0), git.diff(root, baseline, 2048))

        stored.writeText("tampered\n")
        assertFailsWith<IllegalStateException> { git.diff(root, baseline, 2048) }
        assertTrue(stored.delete())
        Files.createSymbolicLink(stored.toPath(), source.toPath())
        assertFailsWith<IllegalArgumentException> { git.diff(root, baseline, 2048) }
        assertTrue(stored.delete())
        stored.writeText("original\n")
        assertContentEquals(ByteArray(0), git.diff(root, baseline, 2048))
    }

    @Test
    fun `formats quoted paths and large text and rejects changed binary content`() = withProject { root ->
        val git = ImportedProjectGit()
        val file = root.resolve("含空格 file.txt")
        val prefix = (1..1200).joinToString(separator = "\n", postfix = "\n") { "fixture line $it" }
        file.writeText(prefix + "before\n")
        val baseline = git.capture(root)
        file.writeText(prefix + "after\n")
        val patch = git.diff(root, baseline, 2048)
        val parsed = Patch().apply { parse(patch, 0, patch.size) }
        assertTrue(parsed.errors.isEmpty(), parsed.errors.joinToString())
        assertEquals(file.name, parsed.files.single().newPath)
        assertTrue(patch.decodeToString().contains("-before\n+after\n"))

        root.resolve("invalid.txt").writeBytes(prefix.encodeToByteArray() + byteArrayOf(0))
        assertFailsWith<IllegalArgumentException> { git.diff(root, baseline, 2048) }
    }

    @Test
    fun `accepts larger unchanged imports and rejects review when such a file changes`() = withProject { root ->
        val git = ImportedProjectGit()
        val file = root.resolve("large.txt")
        val contents = "line\n".repeat(MAX_READ_BYTES / 5 + 1)
        file.writeText(contents)
        val baseline = git.capture(root)
        assertContentEquals(ByteArray(0), git.diff(root, baseline, 2048))

        file.appendText("changed\n")
        val failure = assertFailsWith<IllegalArgumentException> { git.diff(root, baseline, 2048) }
        assertTrue(failure.message.orEmpty().contains("$MAX_READ_BYTES-byte review limit"))
    }

    @Test
    fun `honors interruption before creating or reading the baseline`() = withProject { root ->
        root.resolve("source.txt").writeText("original\n")
        val git = ImportedProjectGit()
        Thread.currentThread().interrupt()
        try {
            assertFailsWith<InterruptedException> { git.capture(root) }
            assertFalse(root.resolve(".cordiact-import-base").exists())
            assertFailsWith<InterruptedException> { git.diff(root, "a".repeat(40), 2048) }
        } finally {
            Thread.interrupted()
        }
    }

    private fun withProject(body: (File) -> Unit) {
        val root = createTempDirectory("cordiact-imported-project-").toFile()
        try {
            body(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun snapshotFiles(root: File): Map<String, String> = root.walk().filter(File::isFile).associate { file ->
        file.relativeTo(root).invariantSeparatorsPath to MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
    }
}
