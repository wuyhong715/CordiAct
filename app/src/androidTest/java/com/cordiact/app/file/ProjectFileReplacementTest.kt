package com.cordiact.app.file

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cordiact.core.file.WorkspaceFileException
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProjectFileReplacementTest {
    @Test
    fun strictReplacementChecksApprovalAndPreservesModeOnTheAndroidFilesystem() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "strict-project-patch").toFile()
        try {
            val file = File(root, "run.sh")
            val original = "#!/bin/sh\nprintf 'old\\n'\n".encodeToByteArray()
            val replacement = "#!/bin/sh\nprintf 'new\\n'\n".encodeToByteArray()
            file.writeBytes(original)
            val posix = Files.getFileAttributeView(file.toPath(), PosixFileAttributeView::class.java)
            val expectedMode = posix?.let {
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
                    .also(it::setPermissions)
            }
            val backend = AndroidWorkspaceFileBackend()
            val current = backend.read(root, file.name, 0, 1_024)
            val rejected = WorkspaceFileException(WorkspaceFileException.Code.OPERATION_CANCELLED, "approval withdrawn")
            assertSame(rejected, assertThrows(WorkspaceFileException::class.java) {
                backend.replaceExistingAtomically(root, file.name, replacement, current.revision) {
                    assertArrayEquals(original, file.readBytes())
                    throw rejected
                }
            })
            assertArrayEquals(original, file.readBytes())
            assertEquals(current.revision, backend.read(root, file.name, 0, 1_024).revision)
            assertEquals(expectedMode, posix?.readAttributes()?.permissions())
            assertEquals(listOf(file.name), root.list()?.toList())

            var commits = 0
            val mutation = backend.replaceExistingAtomically(root, file.name, replacement, current.revision) {
                assertArrayEquals(original, file.readBytes())
                commits++
            }
            val updated = backend.read(root, file.name, 0, 1_024)
            assertEquals(1, commits)
            assertArrayEquals(replacement, updated.bytes)
            assertNotEquals(current.revision, updated.revision)
            assertEquals(updated.revision, mutation.revision)
            assertEquals(expectedMode, posix?.readAttributes()?.permissions())
            assertEquals(listOf(file.name), root.list()?.toList())
        } finally {
            root.deleteRecursively()
        }
    }
}
