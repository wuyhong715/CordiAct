package com.cordiact.core.development

import com.cordiact.core.file.MAX_FILE_BYTES
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

data class ProjectDirectoryEntry(val id: String, val name: String, val directory: Boolean)

interface ProjectDirectorySource {
    val rootId: String
    val rootName: String? get() = null
    fun forEachChild(directoryId: String, visit: (ProjectDirectoryEntry) -> Unit)
    fun openFile(id: String): InputStream
}

class ProjectImportException internal constructor(message: String, cause: Throwable) : IllegalStateException(message, cause)

data class ProjectImportLimits(
    val maxEntries: Int = 10_000,
    val maxTotalBytes: Long = 128L * 1024 * 1024,
    val maxFileBytes: Int = MAX_FILE_BYTES,
) {
    init {
        require(maxEntries > 0 && maxTotalBytes > 0 && maxFileBytes in 1..MAX_FILE_BYTES)
    }

    companion object { val DEFAULT = ProjectImportLimits() }
}

/** Copies an explicitly selected source and registers its independent workspace project. */
class ProjectImportService(
    private val resolveWorkspaceRoot: (String) -> File,
    private val projects: WorkspaceProjectBindings,
    private val limits: ProjectImportLimits = ProjectImportLimits.DEFAULT,
) {
    private val git = ImportedProjectGit(limits)
    private val recoveredRoots = mutableSetOf<Path>()

    fun importDirectory(
        workspaceId: String, expected: WorkspaceProjectBinding?, source: ProjectDirectorySource,
    ): WorkspaceProjectBinding {
        check(projects.current(workspaceId) == expected) { "项目登记已变更，请刷新后重新导入。" }
        val root = resolveWorkspaceRoot(workspaceId).toPath()
        val parent = createDirectory(root.resolve(PROJECTS_DIRECTORY))
        val stagingParent = createDirectory(root.resolve(STAGING_DIRECTORY))
        recoverStaging(stagingParent)
        val name = projectDirectoryName(source.rootName)
        val relativePath = "$PROJECTS_DIRECTORY/$name"
        val destination = parent.resolve(name)
        val staged = Files.createTempDirectory(stagingParent, STAGE_PREFIX)
        try {
            Copy(source, limits, relativePath).into(staged)
            checkNotInterrupted()
            val baseline = git.capture(staged.toFile())
            FileOutputStream(staged.resolve(BASELINE_FILE).toFile()).use {
                it.write(baseline.encodeToByteArray())
                it.fd.sync()
            }
            return projects.publishImported(workspaceId, expected, relativePath) {
                checkNotInterrupted()
                // Re-resolve before publishing so a disabled or archived workspace cannot accept a copy.
                check(resolveWorkspaceRoot(workspaceId).toPath() == root)
                check(Files.isDirectory(parent, NOFOLLOW_LINKS) && !Files.exists(destination, NOFOLLOW_LINKS))
                Files.move(staged, destination, ATOMIC_MOVE)
            }
        } catch (failure: Exception) {
            if (!Files.exists(staged, NOFOLLOW_LINKS) && Files.isDirectory(destination, NOFOLLOW_LINKS)) {
                // The copy is complete. Registration may have persisted before failing to acknowledge.
                throw ProjectImportException("项目已复制到 $relativePath。请在工作区中确认登记状态。", failure)
            }
            throw failure
        } finally {
            runCatching { deleteStaging(staged) }
        }
    }

    /** Compares the current working copy to the fixed baseline captured at import. */
    fun reviewChanges(project: WorkspaceProjectBinding, maxBytes: Int): CodeReviewInput {
        val (baseline, diff) = captureChanges(project, maxBytes)
        return codeReviewImportedChangesInput(project, baseline, diff, maxBytes)
    }

    fun exportChanges(project: WorkspaceProjectBinding, maxBytes: Int = CodeReviewSource.MAX_PATCH_BYTES): ByteArray =
        captureChanges(project, maxBytes).second

    private fun captureChanges(project: WorkspaceProjectBinding, maxBytes: Int): Pair<String, ByteArray> {
        require(maxBytes in 1..CodeReviewSource.MAX_PATCH_BYTES)
        require(isVisibleWorkspacePath(project.relativeRoot))
        val root = resolveWorkspaceRoot(project.workspaceId).toPath()
        var directory = root
        for (segment in project.relativeRoot.split('/')) {
            directory = directory.resolve(segment)
            check(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "项目目录不可用，请重新选择项目。" }
        }
        val marker = directory.resolve(BASELINE_FILE)
        check(Files.isRegularFile(marker, NOFOLLOW_LINKS)) { "此项目没有导入基线，请先通过「导入项目目录」建立基线。" }
        val baseline = Files.newInputStream(marker, NOFOLLOW_LINKS).use { input ->
            val bytes = ByteArray(GIT_COMMIT_LENGTH + 1)
            var size = 0
            while (size < bytes.size) {
                val count = input.read(bytes, size, bytes.size - size)
                if (count < 0) break
                size += count
            }
            check(size == GIT_COMMIT_LENGTH) { "项目导入基线不可用。" }
            bytes.decodeToString(endIndex = size)
        }
        return baseline to git.diff(directory.toFile(), baseline, maxBytes)
    }

    private fun createDirectory(path: Path): Path {
        try { Files.createDirectory(path) } catch (_: FileAlreadyExistsException) {}
        check(Files.isDirectory(path, NOFOLLOW_LINKS)) { "项目存储目录不可用。" }
        return path
    }

    @Synchronized
    private fun recoverStaging(parent: Path) {
        if (parent in recoveredRoots) return
        Files.newDirectoryStream(parent, "$STAGE_PREFIX*").use { entries ->
            for (entry in entries) {
                checkNotInterrupted()
                deleteStaging(entry)
            }
        }
        recoveredRoots.add(parent)
    }

    private fun deleteStaging(path: Path) {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return
        Files.walk(path).use { entries -> entries.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }

    private class Copy(
        private val source: ProjectDirectorySource,
        private val limits: ProjectImportLimits,
        private val targetPrefix: String,
    ) {
        private val rootId = source.rootId.also { require(validDocumentId(it)) { "项目目录标识无效。" } }
        private val seenIds = mutableSetOf(rootId)
        private val buffer = ByteArray(64 * 1024)
        private var entries = 0
        private var files = 0
        private var totalBytes = 0L

        fun into(staging: Path) {
            copyDirectory(rootId, staging, targetPrefix)
            require(files > 0) { "所选目录没有可导入的文件。" }
        }

        private fun copyDirectory(id: String, destination: Path, prefix: String) {
            source.forEachChild(id) { child ->
                checkNotInterrupted()
                require(++entries <= limits.maxEntries) { "项目文件和目录数量超出导入上限。" }
                val name = child.name
                require(name !in setOf("", ".", "..") && '/' !in name && '\\' !in name && name.none(Char::isISOControl)) {
                    "项目包含无效的文件名。"
                }
                if (name.startsWith('.')) return@forEachChild
                val relativePath = "$prefix/$name"
                require(isVisibleWorkspacePath(relativePath)) { "项目包含过深或过长的文件路径。" }
                require(validDocumentId(child.id) && seenIds.add(child.id)) { "项目目录包含无效或重复的条目。" }
                val target = destination.resolve(name)
                if (child.directory) {
                    Files.createDirectory(target)
                    copyDirectory(child.id, target, relativePath)
                } else {
                    Files.createFile(target)
                    copyFile(child.id, target)
                    files++
                }
            }
        }

        private fun copyFile(id: String, destination: Path) {
            source.openFile(id).use { input ->
                FileOutputStream(destination.toFile()).use { output ->
                    var fileBytes = 0L
                    while (true) {
                        checkNotInterrupted()
                        val count = input.read(buffer)
                        if (count < 0) break
                        check(count > 0) { "无法读取所选文件。" }
                        fileBytes += count
                        totalBytes += count
                        require(fileBytes <= limits.maxFileBytes) { "项目单个文件超出导入上限。" }
                        require(totalBytes <= limits.maxTotalBytes) { "项目总大小超出导入上限。" }
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
        }
    }

    private companion object {
        const val PROJECTS_DIRECTORY = "projects"
        const val STAGING_DIRECTORY = ".cordiact-project-imports"
        const val STAGE_PREFIX = "import-"
        const val BASELINE_FILE = ".cordiact-import-baseline"
        const val GIT_COMMIT_LENGTH = 40
        const val MAX_DOCUMENT_ID_LENGTH = 8_192

        fun validDocumentId(id: String) = id.length <= MAX_DOCUMENT_ID_LENGTH && id.isNotBlank()

        fun projectDirectoryName(name: String?): String {
            val prefix = name.orEmpty().take(40).map { if (it.isLetterOrDigit() || it == '-') it else '-' }
                .joinToString("").trim('-').ifEmpty { "project" }
            return "$prefix-${UUID.randomUUID()}"
        }

        fun checkNotInterrupted() {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("项目操作已取消。")
        }
    }
}
