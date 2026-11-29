package com.cordiact.core.development

import com.cordiact.core.file.MAX_READ_BYTES
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.ZoneOffset
import org.eclipse.jgit.diff.RawText
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.PersonIdent

/** Git-compatible identities and text diffs over an app-owned, imported baseline. */
class ImportedProjectGit(private val limits: ProjectImportLimits = ProjectImportLimits.DEFAULT) {
    /** Call only on an unpublished staging directory. An import owns cleanup if capture fails. */
    fun capture(directory: File): String {
        checkNotInterrupted()
        val root = physicalDirectory(directory)
        val stored = Files.createDirectory(root.resolve(BASELINE_DIRECTORY))
        val buffer = ByteArray(64 * 1024)
        val captured = visiblePaths(root) { path, attrs ->
            val target = stored.resolve(root.relativize(path))
            Files.createDirectories(target.parent)
            Files.createFile(target)
            openFile(path).use { input ->
                FileOutputStream(target.toFile()).use { output ->
                    var remaining = attrs.size()
                    while (remaining > 0) {
                        val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        check(count > 0) { "Imported project changed during baseline capture" }
                        output.write(buffer, 0, count)
                        remaining -= count
                    }
                    check(input.read() == -1) { "Imported project changed during baseline capture" }
                    output.fd.sync()
                }
            }
        }
        check(visiblePaths(root) == captured) { "Imported project changed during baseline capture" }
        return HashOnlyInserter().use { hasher -> commitId(snapshot(stored, hasher), hasher) }
    }

    /** Verify the baseline identity and compute a bounded diff without writing Git or working files. */
    fun diff(directory: File, baselineCommit: String, maxBytes: Int): ByteArray {
        checkNotInterrupted()
        require(COMMIT_ID.matches(baselineCommit)) { "Invalid imported project baseline commit" }
        require(maxBytes in 1..CodeReviewSource.MAX_PATCH_BYTES) { "Invalid project diff limit" }
        val root = physicalDirectory(directory)
        val baselineRoot = root.resolve(BASELINE_DIRECTORY)
        check(Files.isDirectory(baselineRoot, NOFOLLOW_LINKS)) { "Imported project baseline is unavailable" }
        return HashOnlyInserter().use { hasher ->
            val baseline = snapshot(baselineRoot, hasher)
            check(commitId(baseline, hasher) == baselineCommit) { "Imported project baseline contents changed" }
            val current = snapshot(root, hasher)
            UnifiedProjectDiff(maxBytes).use { patch ->
                for (path in (baseline.files.keys + current.files.keys).sorted()) {
                    checkNotInterrupted()
                    val old = baseline.files[path]
                    val new = current.files[path]
                    if (old?.id == new?.id) continue
                    val before = readText(old, hasher)
                    val after = readText(new, hasher)
                    patch.add(path, old?.id, new?.id, before, after)
                }
                check(visiblePaths(baselineRoot) == baseline.paths && visiblePaths(root) == current.paths) {
                    "Imported project changed during review capture"
                }
                patch.bytes()
            }
        }
    }

    private fun commitId(snapshot: Snapshot, hasher: HashOnlyInserter): String {
        val entries = DirCache.newInCore()
        val builder = entries.builder()
        for ((path, file) in snapshot.files) {
            checkNotInterrupted()
            val entry = DirCacheEntry(path)
            entry.setFileMode(FileMode.REGULAR_FILE)
            entry.setObjectId(file.id)
            builder.add(entry)
        }
        builder.finish()
        val identity = PersonIdent("CordiAct", "project-import@cordiact.local", Instant.EPOCH, ZoneOffset.UTC)
        val commit = CommitBuilder().apply {
            setTreeId(entries.writeTree(hasher))
            setAuthor(identity)
            setCommitter(identity)
            setMessage("Import project baseline\n")
        }
        return hasher.insert(commit).name
    }

    private fun snapshot(root: Path, hasher: HashOnlyInserter): Snapshot {
        val files = mutableMapOf<String, Blob>()
        val paths = visiblePaths(root) { path, attrs ->
            val stamp = Stamp(attrs)
            val id = openFile(path).use { input ->
                hasher.idFor(Constants.OBJ_BLOB, stamp.size, input).also {
                    check(input.read() == -1) { "Imported project changed during review capture" }
                }
            }
            check(Stamp(attributes(path)) == stamp) { "Imported project changed during review capture" }
            files[root.relativize(path).joinToString("/")] = Blob(path, stamp, id)
        }
        return Snapshot(paths, files)
    }

    private fun visiblePaths(root: Path, onFile: (Path, BasicFileAttributes) -> Unit = { _, _ -> }): Map<Path, Stamp> {
        val observed = mutableMapOf<Path, Stamp>()
        var entries = 0
        var bytes = 0L
        fun visit(directory: Path) {
            val attrs = attributes(directory)
            check(attrs.isDirectory && directory.toFile().canonicalFile.toPath() == directory) { "Invalid imported project directory" }
            observed[directory] = Stamp(attrs)
            Files.newDirectoryStream(directory).use { children ->
                for (path in children) {
                    checkNotInterrupted()
                    val name = path.fileName.toString()
                    if (directory == root && name in IMPORT_METADATA) continue
                    require(++entries <= limits.maxEntries) { "Imported project has too many entries" }
                    if (name.startsWith('.')) continue
                    require(isVisibleWorkspacePath(root.relativize(path).joinToString("/"))) { "Invalid imported project path" }
                    val entry = attributes(path)
                    if (entry.isDirectory) {
                        visit(path)
                    } else {
                        require(entry.isRegularFile) { "Imported project contains an unsupported file type" }
                        require(entry.size() <= limits.maxFileBytes && entry.size() <= limits.maxTotalBytes - bytes) {
                            "Imported project exceeds the review size limit"
                        }
                        bytes += entry.size()
                        observed[path] = Stamp(entry)
                        onFile(path, entry)
                    }
                }
            }
        }
        visit(root)
        return observed
    }

    private fun readText(blob: Blob?, hasher: HashOnlyInserter): RawText {
        if (blob == null) return RawText.EMPTY_TEXT
        require(blob.stamp.size <= MAX_READ_BYTES) { "A changed project file exceeds the $MAX_READ_BYTES-byte review limit" }
        val bytes = ByteArray(blob.stamp.size.toInt())
        DataInputStream(openFile(blob.path)).use { input ->
            input.readFully(bytes)
            check(input.read() == -1) { "Imported project changed during review capture" }
        }
        check(hasher.idFor(Constants.OBJ_BLOB, bytes) == blob.id && Stamp(attributes(blob.path)) == blob.stamp) {
            "Imported project changed during review capture"
        }
        require(!RawText.isBinary(bytes, bytes.size, true) && 0.toByte() !in bytes) {
            "Imported project changes contain a binary file"
        }
        try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("Imported project changes contain a file that is not UTF-8 text")
        }
        return RawText(bytes)
    }

    private data class Stamp(val key: Any?, val size: Long, val modified: FileTime, val created: FileTime) {
        constructor(attrs: BasicFileAttributes) : this(attrs.fileKey(), attrs.size(), attrs.lastModifiedTime(), attrs.creationTime())
    }

    private data class Blob(val path: Path, val stamp: Stamp, val id: ObjectId)
    private data class Snapshot(val paths: Map<Path, Stamp>, val files: Map<String, Blob>)

    private class HashOnlyInserter : ObjectInserter.Formatter() {
        override fun insert(objectType: Int, length: Long, input: InputStream): ObjectId = idFor(objectType, length, input)
    }

    private companion object {
        val COMMIT_ID = Regex("[0-9a-f]{40}")
        const val BASELINE_DIRECTORY = ".cordiact-import-base"
        val IMPORT_METADATA = setOf(BASELINE_DIRECTORY, ".cordiact-import-baseline")

        fun attributes(path: Path): BasicFileAttributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

        fun physicalDirectory(directory: File): Path {
            require(attributes(directory.toPath()).isDirectory) { "Imported project directory is unavailable" }
            return directory.canonicalFile.toPath()
        }

        fun openFile(path: Path): InputStream {
            checkNotInterrupted()
            check(path.toFile().canonicalFile.toPath() == path) { "Symbolic links are not allowed in imported projects" }
            return object : FilterInputStream(Files.newInputStream(path, READ, NOFOLLOW_LINKS)) {
                override fun read(): Int {
                    checkNotInterrupted()
                    return super.read()
                }

                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    checkNotInterrupted()
                    return super.read(bytes, offset, length)
                }
            }
        }

        fun checkNotInterrupted() {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Imported project capture was cancelled")
        }
    }
}
