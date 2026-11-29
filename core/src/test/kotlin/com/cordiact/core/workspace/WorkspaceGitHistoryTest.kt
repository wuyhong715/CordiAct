package com.cordiact.core.workspace

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.test.*
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent

class WorkspaceGitHistoryTest {
    @Test fun reportsStagedAndUnstagedMemoryChangesAgainstObservedHead() {
        val root = Files.createTempDirectory("cordiact-memory-status").toFile()
        try {
            assertNull(WorkspaceGitHistory.memoryStatus(root))
            Git.init().setDirectory(root).setInitialBranch("main").call().use { git ->
                val initial = assertNotNull(WorkspaceGitHistory.memoryStatus(root))
                assertNull(initial.head)
                assertEquals("main", initial.headBranch)

                val memory = File(root, "memory").apply { mkdir() }
                val note = File(memory, "note.md").apply { writeText("original") }
                git.add().addFilepattern("memory/note.md").call()
                val ident = PersonIdent("CordiAct test", "test@example.invalid")
                val commit = git.commit().setAuthor(ident).setCommitter(ident).setMessage("Baseline").call()
                note.writeText("staged")
                git.add().addFilepattern("memory/note.md").call()
                note.writeText("unstaged")
                File(memory, "new.md").writeText("untracked")
                File(root, "private.txt").writeText("outside memory")
                git.add().addFilepattern("private.txt").call()
                val index = git.repository.indexFile.readBytes()

                val status = assertNotNull(WorkspaceGitHistory.memoryStatus(root))
                assertEquals(commit.name, status.head)
                assertEquals(2, status.totalPaths)
                assertEquals(listOf(
                    WorkspaceGitChange("memory/new.md", setOf(WorkspaceGitChangeKind.UNTRACKED)),
                    WorkspaceGitChange("memory/note.md", setOf(WorkspaceGitChangeKind.STAGED, WorkspaceGitChangeKind.UNSTAGED)),
                ), status.changes)
                val bounded = assertNotNull(WorkspaceGitHistory.memoryStatus(root, limit = 1))
                assertEquals(2, bounded.totalPaths)
                assertEquals(status.changes.take(1), bounded.changes)
                assertContentEquals(index, git.repository.indexFile.readBytes())

                git.repository.config.apply {
                    setString("filter", "fixture", "clean", "cat")
                    save()
                }
                assertNotNull(WorkspaceGitHistory.memoryStatus(root))
                File(memory, ".gitattributes").writeText("note.md filter=fixture\n")
                // Equal byte counts and different timestamps force JGit to compare the contents.
                note.writeText("edited")
                Files.setLastModifiedTime(note.toPath(), FileTime.from(Instant.parse("2000-01-01T00:00:00Z")))
                assertNull(WorkspaceGitHistory.memoryStatus(root))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun readsRealCommitTopologyAndScopesHistoryToHead() {
        val root = Files.createTempDirectory("cordiact-history").toFile()
        try {
            assertNull(WorkspaceGitHistory.read(root))
            Git.init().setDirectory(root).setInitialBranch("main").call().use { git ->
                assertTrue(assertNotNull(WorkspaceGitHistory.read(root)).commits.isEmpty())
                val ident = PersonIdent("CordiAct test", "test@example.invalid")
                fun commit(path: String) = run {
                    File(root, path).writeText(path)
                    git.add().addFilepattern(path).call()
                    git.commit().setAuthor(ident).setCommitter(ident).setMessage(path).call()
                }
                val first = commit("root.txt")
                git.checkout().setCreateBranch(true).setName("design").call()
                val design = commit("design.txt")
                git.checkout().setName("main").call()
                val main = commit("main.txt")
                git.repository.config.apply {
                    setString("user", null, "name", ident.name)
                    setString("user", null, "email", ident.emailAddress)
                    save()
                }
                git.merge().include(design).call()
                val merge = git.repository.resolve("HEAD").name
                git.checkout().setCreateBranch(true).setStartPoint(first.name).setName("unmerged").call()
                val unmerged = commit("unmerged.txt")
                git.checkout().setName("main").call()
                val history = assertNotNull(WorkspaceGitHistory.read(root))
                assertEquals(merge, history.head)
                assertEquals(setOf("main", "design", "unmerged"), history.branches.keys)
                val byId = history.commits.associateBy { it.id }
                assertEquals(listOf(main.name, design.name), byId.getValue(merge).parents)
                assertTrue(byId.getValue(design.name).onHead)
                assertFalse(byId.getValue(unmerged.name).onHead)
                assertEquals(listOf("design.txt"), assertNotNull(WorkspaceGitHistory.detail(root, merge)).paths)
                assertTrue(assertNotNull(WorkspaceGitHistory.read(root, limit = 2)).truncated)
                assertEquals(merge, git.repository.resolve("HEAD").name)
                assertTrue(git.status().call().isClean)
            }
        } finally { root.deleteRecursively() }
    }
}
