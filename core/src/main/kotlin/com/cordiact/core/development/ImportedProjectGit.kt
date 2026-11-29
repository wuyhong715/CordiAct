package com.cordiact.core.development

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.ZoneOffset
import org.eclipse.jgit.diff.DiffFormatter
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.dircache.DirCacheIterator
import org.eclipse.jgit.lib.AnyObjectId
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.ObjectLoader
import org.eclipse.jgit.lib.ObjectReader
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.treewalk.CanonicalTreeParser

/** Git objects and an immutable commit for an app-owned imported project. */
class ImportedProjectGit(private val limits: ProjectImportLimits = ProjectImportLimits.DEFAULT) {
    /** Call only on an unpublished staging directory. An import owns cleanup if capture fails. */
    fun capture(directory: File): String {
        checkNotInterrupted()
        val root = physicalDirectory(directory)
        val git = Files.createDirectory(root.resolve(Constants.DOT_GIT))
        Files.createDirectory(git.resolve(Constants.OBJECTS))
        return repository(git).use { repository ->
            repository.newObjectInserter().use { inserter ->
                val snapshot = snapshot(root, inserter::insert)
                verifySnapshot(root, snapshot)
                val identity = PersonIdent("CordiAct", "project-import@cordiact.local", Instant.EPOCH, ZoneOffset.UTC)
                val commit = CommitBuilder().apply {
                    setTreeId(snapshot.entries.writeTree(inserter))
                    setAuthor(identity)
                    setCommitter(identity)
                    setMessage("Import project baseline\n")
                }
                inserter.insert(commit).also { inserter.flush() }.name
            }
        }
    }

    /** Computes a bounded diff without writing Git objects, a working-tree index, or refs. */
    fun diff(directory: File, baselineCommit: String, maxBytes: Int): ByteArray {
        checkNotInterrupted()
        require(COMMIT_ID.matches(baselineCommit)) { "Invalid imported project baseline commit" }
        require(maxBytes in 1..CodeReviewSource.MAX_PATCH_BYTES) { "Invalid project diff limit" }
        val root = physicalDirectory(directory)
        val git = root.resolve(Constants.DOT_GIT)
        val objects = git.resolve(Constants.OBJECTS)
        check(attributes(git).isDirectory && attributes(objects).isDirectory) { "Imported project baseline is unavailable" }
        Files.newDirectoryStream(git).use { entries ->
            check(entries.all { it == objects }) { "Invalid imported project Git metadata" }
        }
        Files.newDirectoryStream(objects).use { entries ->
            check(entries.all { OBJECT_PREFIX.matches(it.fileName.toString()) && attributes(it).isDirectory }) {
                "Invalid imported project Git objects"
            }
        }

        ObjectInserter.Formatter().use { hasher ->
            val snapshot = snapshot(root, hasher::idFor)
            val output = PatchOutput(maxBytes)
            repository(git).use { repository ->
                val reader = SnapshotReader(repository.newObjectReader(), objects, snapshot, hasher)
                reader.use {
                    val baseline = RevWalk(reader).use { walk ->
                        val commit = walk.parseCommit(ObjectId.fromString(baselineCommit))
                        CanonicalTreeParser().apply { reset(reader, commit.tree) }
                    }
                    DiffFormatter(output).use { formatter ->
                        // No worktree iterator means no attributes, ignores, hooks or worktree filters.
                        formatter.setReader(reader, Config())
                        formatter.setAbbreviationLength(Constants.OBJECT_ID_STRING_LENGTH)
                        formatter.setBinaryFileThreshold(limits.maxFileBytes)
                        val changes = formatter.scan(baseline, DirCacheIterator(snapshot.entries))
                        for (entry in changes) {
                            checkNotInterrupted()
                            formatter.format(entry)
                        }
                    }
                }
            }
            verifySnapshot(root, snapshot)
            return output.bytes()
        }
    }

    private fun repository(git: Path): Repository {
        val builder = object : FileRepositoryBuilder() {
            override fun getAlternateObjectDirectories(): Array<File> = emptyArray()
        }
        return builder.setGitDir(git.toFile())
            .setGitCommonDir(git.toFile())
            .setObjectDirectory(git.resolve(Constants.OBJECTS).toFile())
            .setBare()
            .setMustExist(true)
            .build()
    }

    private data class Stamp(val key: Any?, val size: Long, val modified: FileTime, val created: FileTime) {
        constructor(attrs: BasicFileAttributes) : this(attrs.fileKey(), attrs.size(), attrs.lastModifiedTime(), attrs.creationTime())
    }

    private data class Snapshot(val entries: DirCache, val paths: Map<Path, Stamp>, val blobs: Map<AnyObjectId, Path>)

    private fun snapshot(root: Path, objectId: (Int, Long, InputStream) -> ObjectId): Snapshot {
        val entries = DirCache.newInCore()
        val builder = entries.builder()
        val blobs = mutableMapOf<AnyObjectId, Path>()
        val paths = visiblePaths(root) { path, attrs ->
            val relativePath = root.relativize(path).joinToString("/")
            val id = openFile(path).use { input -> objectId(Constants.OBJ_BLOB, attrs.size(), input) }
            blobs.putIfAbsent(id, path)
            val entry = DirCacheEntry(relativePath)
            entry.setFileMode(FileMode.REGULAR_FILE)
            entry.setObjectId(id)
            builder.add(entry)
        }
        builder.finish()
        return Snapshot(entries, paths, blobs)
    }

    private fun verifySnapshot(root: Path, snapshot: Snapshot) {
        check(visiblePaths(root) == snapshot.paths) { "Imported project changed during review capture" }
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
                    if (path.parent == root && name in IMPORT_METADATA) continue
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

    private class SnapshotReader(
        private val source: ObjectReader,
        private val objects: Path,
        private val snapshot: Snapshot,
        private val hasher: ObjectInserter.Formatter,
    ) : ObjectReader.Filter() {
        override fun delegate(): ObjectReader = source

        override fun open(objectId: AnyObjectId): ObjectLoader = open(objectId, ObjectReader.OBJ_ANY)

        override fun open(objectId: AnyObjectId, typeHint: Int): ObjectLoader {
            val path = snapshot.blobs[objectId]
            if (path != null && (typeHint == ObjectReader.OBJ_ANY || typeHint == Constants.OBJ_BLOB)) {
                val stamp = snapshot.paths.getValue(path)
                val bytes = ByteArray(stamp.size.toInt())
                DataInputStream(openFile(path)).use { input ->
                    input.readFully(bytes)
                    check(input.read() == -1) { "Imported project changed during review capture" }
                }
                check(hasher.idFor(Constants.OBJ_BLOB, bytes) == objectId && Stamp(attributes(path)) == stamp) {
                    "Imported project changed during review capture"
                }
                return ObjectLoader.SmallObject(Constants.OBJ_BLOB, bytes)
            }
            val name = objectId.name()
            val objectPath = objects.resolve(name.substring(0, 2)).resolve(name.substring(2))
            check(attributes(objectPath).isRegularFile && objectPath.toFile().canonicalFile.toPath() == objectPath) {
                "Invalid imported project Git object"
            }
            return source.open(objectId, typeHint)
        }
    }

    private class PatchOutput(private val limit: Int) : OutputStream() {
        private val buffer = ByteArrayOutputStream()

        override fun write(value: Int) {
            checkBudget(1)
            buffer.write(value)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            checkBudget(length)
            buffer.write(bytes, offset, length)
        }

        fun bytes(): ByteArray = buffer.toByteArray()

        private fun checkBudget(length: Int) {
            require(length <= limit - buffer.size()) { "Imported project diff exceeds the review limit of $limit bytes" }
        }
    }

    private companion object {
        val COMMIT_ID = Regex("[0-9a-f]{40}")
        val OBJECT_PREFIX = Regex("[0-9a-f]{2}")
        val IMPORT_METADATA = setOf(Constants.DOT_GIT, ".cordiact-import-baseline")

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
