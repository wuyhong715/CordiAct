package com.cordiact.app.file

import com.cordiact.core.file.WorkspaceFileException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeBytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidWorkspaceFileBackendTest {
    private val backend = AndroidWorkspaceFileBackend()

    @Test
    fun exposesOnlyExactWorkspaceConfigPathsAndRejectsLinks() {
        val root = createTempDirectory("cordiact-config").toFile()
        val other = createTempDirectory("cordiact-config-outside").toFile()
        try {
            val bytes = "presetId = \"default\"".encodeToByteArray()
            val allowed = ".cordiact/agent.toml"
            backend.write(root, allowed, bytes, null)
            assertArrayEquals(bytes, backend.read(root, allowed, 0, 1024).bytes)
            for (bad in listOf(".git/config", ".cordiact/internal.toml", "nested/.cordiact/models.toml", ".cordiact/sub/tools.toml")) {
                assertThrows(WorkspaceFileException::class.java) { backend.write(root, bad, bytes, null) }
            }
            Files.createSymbolicLink(root.toPath().resolve(".cordiact/tools.toml"), other.toPath().resolve("tools.toml"))
            assertThrows(WorkspaceFileException::class.java) { backend.write(root, ".cordiact/tools.toml", bytes, null) }
            assertFalse(other.resolve("tools.toml").exists())
        } finally { root.deleteRecursively(); other.deleteRecursively() }
    }

    @Test
    fun writesReadsAndUsesRevisionPreconditions() {
        val root = createTempDirectory("cordiact-workspace").toFile()
        try {
            val created = backend.write(root, "notes/today.txt", "hello".toByteArray(), expectedRevision = null)
            val read = backend.read(root, "notes/today.txt", offset = 0, maxBytes = 100)
            assertArrayEquals("hello".toByteArray(), read.bytes)
            assertEquals(created.revision, read.revision)
            assertThrows(WorkspaceFileException::class.java) {
                backend.write(root, "notes/today.txt", "changed".toByteArray(), expectedRevision = "stale")
            }
            val updated = backend.write(root, "notes/today.txt", "changed".toByteArray(), read.revision)
            assertEquals(updated.revision, backend.read(root, "notes/today.txt", 0, 100).revision)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsTraversalAndSymlinkEscape() {
        val root = createTempDirectory("cordiact-workspace").toFile()
        val outside = createTempDirectory("cordiact-outside")
        try {
            assertThrows(WorkspaceFileException::class.java) {
                backend.write(root, "../outside.txt", byteArrayOf(1), null)
            }
            val link = root.toPath().resolve("link")
            try {
                Files.createSymbolicLink(link, outside)
            } catch (_: UnsupportedOperationException) {
                return
            } catch (_: java.nio.file.FileSystemException) {
                return
            }
            assertThrows(WorkspaceFileException::class.java) {
                backend.write(root, "link/escape.txt", byteArrayOf(1), null)
            }
        } finally {
            root.deleteRecursively()
            outside.toFile().deleteRecursively()
        }
    }

    @Test
    fun listsWithOpaqueCursorWithoutExposingAbsolutePaths() {
        val root = createTempDirectory("cordiact-workspace").toFile()
        try {
            root.toPath().resolve("a.txt").writeBytes(byteArrayOf(1))
            root.toPath().resolve("b.txt").writeBytes(byteArrayOf(2))
            val first = backend.list(root, "", cursor = null, limit = 1)
            assertEquals(1, first.entries.size)
            val second = backend.list(root, "", cursor = first.nextCursor, limit = 1)
            assertEquals("b.txt", second.entries.single().name)
            assertThrows(WorkspaceFileException::class.java) { backend.list(root, "other", first.nextCursor, 1) }
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun hidesDotEntriesFromListings() {
        val root = createTempDirectory("cordiact-workspace").toFile()
        try {
            backend.write(root, "notes.txt", "hi".toByteArray(), expectedRevision = null)
            // Simulate the git metadata directory plus a stray editor/secret file.
            root.resolve(".git").mkdirs()
            root.resolve(".git").resolve("config").writeText("[core]")
            root.resolve(".env").writeText("TOKEN=secret")

            val page = backend.list(root, "", cursor = null, limit = 100)
            val names = page.entries.map { it.name }

            assertTrue("notes.txt should be visible", "notes.txt" in names)
            assertFalse(".git must not be listed", names.any { it.startsWith(".") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsHiddenPathsForReadWriteAndList() {
        val root = createTempDirectory("cordiact-workspace").toFile()
        try {
            root.resolve(".git").mkdirs()

            for (path in listOf(".git/config", ".env", "notes/.hidden", ".git")) {
                val read = assertThrows("read $path", WorkspaceFileException::class.java) {
                    backend.read(root, path, offset = 0, maxBytes = 100)
                }
                assertEquals(WorkspaceFileException.Code.HIDDEN_PATH_NOT_ALLOWED, read.code)
            }

            val write = assertThrows("write .env", WorkspaceFileException::class.java) {
                backend.write(root, ".env", "TOKEN=secret".toByteArray(), expectedRevision = null)
            }
            assertEquals(WorkspaceFileException.Code.HIDDEN_PATH_NOT_ALLOWED, write.code)

            val list = assertThrows("list .git", WorkspaceFileException::class.java) {
                backend.list(root, ".git", cursor = null, limit = 10)
            }
            assertEquals(WorkspaceFileException.Code.HIDDEN_PATH_NOT_ALLOWED, list.code)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun stillAllowsOrdinaryPathsAlongsideHiddenRules() {
        // The hidden-path rule must not become a blanket ban on dots in file names.
        val root = createTempDirectory("cordiact-workspace").toFile()
        try {
            backend.write(root, "notes.v2.txt", "ok".toByteArray(), expectedRevision = null)
            assertArrayEquals("ok".toByteArray(), backend.read(root, "notes.v2.txt", 0, 100).bytes)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun atomicReplacementOnlyUpdatesAnExistingFileAtTheExactRevision() {
        val root = createTempDirectory("cordiact-atomic").toFile()
        try {
            val created = backend.write(root, "src/file.txt", "before".toByteArray(), null)
            val original = checkNotNull(created.revision)
            val replaced = backend.replaceExistingAtomically(root, "src/file.txt", "after".toByteArray(), original)
            assertEquals("after", root.resolve("src/file.txt").readText())
            assertEquals(replaced.revision, backend.read(root, "src/file.txt", 0, 100).revision)
            val stale = assertThrows(WorkspaceFileException::class.java) {
                backend.replaceExistingAtomically(root, "src/file.txt", "stale".toByteArray(), original)
            }
            assertEquals(WorkspaceFileException.Code.REVISION_CONFLICT, stale.code)
            val missing = assertThrows(WorkspaceFileException::class.java) {
                backend.replaceExistingAtomically(root, "src/missing.txt", byteArrayOf(1), "missing")
            }
            assertEquals(WorkspaceFileException.Code.FILE_NOT_FOUND, missing.code)
            assertFalse(root.resolve("src/missing.txt").exists())
            assertThrows(WorkspaceFileException::class.java) {
                backend.replaceExistingAtomically(root, "missing/sub/file.txt", byteArrayOf(1), original)
            }
            assertFalse(root.resolve("missing").exists())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun atomicReplacementRejectsTargetAndAncestorSymlinks() {
        val root = createTempDirectory("cordiact-atomic-link").toFile()
        val outside = createTempDirectory("cordiact-atomic-outside").toFile()
        try {
            val source = root.resolve("source.txt")
            source.writeText("source")
            val revision = backend.read(root, "source.txt", 0, 100).revision
            val link = root.toPath().resolve("link.txt")
            try {
                Files.createSymbolicLink(link, outside.toPath().resolve("outside.txt"))
                Files.createSymbolicLink(root.toPath().resolve("linked-dir"), outside.toPath())
            } catch (_: UnsupportedOperationException) {
                return
            } catch (_: java.nio.file.FileSystemException) {
                return
            }
            val failure = assertThrows(WorkspaceFileException::class.java) {
                backend.replaceExistingAtomically(root, "link.txt", "changed".toByteArray(), revision)
            }
            assertEquals(WorkspaceFileException.Code.SYMLINK_NOT_ALLOWED, failure.code)
            val throughParent = assertThrows(WorkspaceFileException::class.java) {
                backend.replaceExistingAtomically(root, "linked-dir/outside.txt", "changed".toByteArray(), revision)
            }
            assertEquals(WorkspaceFileException.Code.SYMLINK_NOT_ALLOWED, throughParent.code)
            assertFalse(outside.resolve("outside.txt").exists())
            assertEquals("source", source.readText())
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun atomicReplacementKeepsTheOriginalWhenTheMoveIsUnsupported() {
        val root = createTempDirectory("cordiact-atomic-unavailable").toFile()
        try {
            val path = "file.txt"
            val target = root.resolve(path)
            val bytes = "original".toByteArray()
            target.writeBytes(bytes)
            val original = backend.read(root, path, 0, 100).revision
            val rejectingBackend = AndroidWorkspaceFileBackend { staged, destination ->
                assertEquals(target.parentFile.canonicalFile, staged.parentFile)
                assertEquals(target.canonicalFile, destination)
                throw AtomicMoveNotSupportedException(staged.path, destination.path, "fixture")
            }
            val unsupported = assertThrows(WorkspaceFileException::class.java) {
                rejectingBackend.replaceExistingAtomically(root, path, "replacement".toByteArray(), original)
            }
            assertEquals(WorkspaceFileException.Code.ATOMIC_REPLACEMENT_UNAVAILABLE, unsupported.code)
            assertArrayEquals(bytes, target.readBytes())
            assertEquals(listOf(path), root.list()?.toList())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun atomicReplacementChecksAuthorizationAfterStagingAndRetainsTheOriginalOnRejection() {
        val root = createTempDirectory("cordiact-atomic-revoke").toFile()
        try {
            val path = "file.txt"
            val target = root.resolve(path)
            val original = "original".toByteArray()
            val replacement = "replacement".toByteArray()
            target.writeBytes(original)
            val revision = backend.read(root, path, 0, 100).revision
            var attempts = 0
            val guardingBackend = AndroidWorkspaceFileBackend { _, _ -> attempts++ }
            for (code in listOf(WorkspaceFileException.Code.WRITE_AUTHORIZATION_CHANGED, WorkspaceFileException.Code.OPERATION_CANCELLED)) {
                val rejected = assertThrows(WorkspaceFileException::class.java) {
                    guardingBackend.replaceExistingAtomically(root, path, replacement, revision) {
                        val staged = root.listFiles()!!.single { it.name != path }
                        assertTrue(staged.name.startsWith(".cordiact-"))
                        assertArrayEquals(replacement, staged.readBytes())
                        assertArrayEquals(original, target.readBytes())
                        throw WorkspaceFileException(code, "fixture rejected")
                    }
                }
                assertEquals(code, rejected.code)
                assertEquals(listOf(path), root.list()?.toList())
                assertArrayEquals(original, target.readBytes())
            }
            assertEquals(0, attempts)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun atomicReplacementPreservesPosixPermissionsWhenSupported() {
        val root = createTempDirectory("cordiact-atomic-mode").toFile()
        try {
            val path = "run.sh"
            val target = root.toPath().resolve(path)
            Files.write(target, "before".toByteArray())
            if (Files.getFileAttributeView(target, PosixFileAttributeView::class.java) == null) return
            val permissions = PosixFilePermissions.fromString("r-xr-----")
            Files.setPosixFilePermissions(target, permissions)
            val original = backend.read(root, path, 0, 100).revision

            backend.replaceExistingAtomically(root, path, "after".toByteArray(), original)

            assertEquals(permissions, Files.getPosixFilePermissions(target))
        } finally { root.deleteRecursively() }
    }
}
