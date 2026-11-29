package com.cordiact.core.development

import com.cordiact.core.file.WorkspaceFileException
import com.cordiact.core.file.WorkspaceFileService
import com.cordiact.core.workspace.MEMORY_DIRECTORY
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.Base64

data class SourceMatch(val path: String, val line: Int, val text: String, val revision: String)
data class SourceSearchPage(val matches: List<SourceMatch>, val nextCursor: String?)
data class SourceLines(val revision: String, val lines: List<String>, val nextLine: Int?)
data class RepositoryInstruction(val path: String, val revision: String?, val text: String?, val status: Status) {
    enum class Status { AVAILABLE, FILE_LIMIT, TOTAL_LIMIT, INVALID_UTF8 }
}

data class TextPatchPreview(val path: String, val revision: String, val line: Int, val oldText: String, val newText: String)

class DevelopmentException(val code: Code, message: String) : RuntimeException(message) {
    enum class Code { INVALID_ARGUMENT, SEARCH_LIMIT, FILE_LIMIT, INVALID_UTF8, STALE, NO_MATCH, AMBIGUOUS_MATCH }
}

/** Read-only source tools; paths are relative to the active project or workspace. */
class DevelopmentService(
    private val files: WorkspaceFileService,
    private val projectedDirectory: String? = null,
) {
    fun search(
        workspaceId: String, query: String, directory: String, cursor: String?, limit: Int,
        project: WorkspaceProjectBinding? = null,
    ): SourceSearchPage {
        val root = sourceRoot(workspaceId, project)
        root.workspacePath(directory, allowRoot = true)
        if (query.isBlank() || query.length > MAX_QUERY_CHARS || '\n' in query || '\r' in query ||
            limit !in 1..MAX_SEARCH_RESULTS) invalid("Invalid query or page size")
        val scope = if (project == null) listOf(workspaceId, directory, query).joinToString("\u0000")
        else listOf(workspaceId, project.id, project.relativeRoot, directory, query).joinToString("") { "${it.length}:$it" }
        val key = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(scope.encodeToByteArray()),
        )
        val start = if (cursor == null) 0 else cursor.removePrefix("$key:").toIntOrNull()
            ?.takeIf { cursor.startsWith("$key:") && it > 0 } ?: invalid("Invalid cursor for this search")
        var skipped = 0
        val matches = mutableListOf<SourceMatch>()
        for (path in sourcePaths(root, directory)) {
            val source = try {
                readSource(root, path)
            } catch (failure: DevelopmentException) {
                if (failure.code in setOf(DevelopmentException.Code.FILE_LIMIT, DevelopmentException.Code.INVALID_UTF8)) continue
                throw failure
            } catch (failure: WorkspaceFileException) {
                if (failure.code in setOf(WorkspaceFileException.Code.FILE_NOT_FOUND, WorkspaceFileException.Code.SIZE_LIMIT_EXCEEDED)) continue
                throw failure
            }
            for ((index, line) in source.text.sourceLines().withIndex()) {
                val column = line.indexOf(query)
                if (column < 0) continue
                if (skipped < start) {
                    skipped++
                    continue
                }
                if (matches.size == limit) return SourceSearchPage(matches, "$key:${start + limit}")
                val from = (column - MATCH_CONTEXT_CHARS).coerceAtLeast(0)
                val end = minOf(line.length, column + query.length + MATCH_CONTEXT_CHARS)
                val snippet = (if (from > 0) "…" else "") + line.substring(from, end) + (if (end < line.length) "…" else "")
                matches += SourceMatch(path, index + 1, snippet, source.revision)
            }
        }
        return SourceSearchPage(matches, null)
    }

    fun readLines(
        workspaceId: String, path: String, startLine: Int, count: Int, revision: String?,
        project: WorkspaceProjectBinding? = null,
    ): SourceLines {
        if (startLine < 1 || count !in 1..MAX_READ_LINES) invalid("Invalid line range")
        val source = readSource(sourceRoot(workspaceId, project), path)
        if (revision != null && source.revision != revision) {
            throw DevelopmentException(DevelopmentException.Code.STALE, "File revision changed")
        }
        val page = mutableListOf<String>()
        var chars = 0
        for ((index, line) in source.text.sourceLines().drop(startLine - 1).withIndex()) {
            if (page.size == count || chars + line.length > MAX_READ_CHARS && page.isNotEmpty()) {
                return SourceLines(source.revision, page, startLine + index)
            }
            if (line.length > MAX_READ_CHARS) {
                throw DevelopmentException(DevelopmentException.Code.FILE_LIMIT, "Line exceeds the output limit")
            }
            page += line
            chars += line.length
        }
        return SourceLines(source.revision, page, null)
    }

    fun instructions(workspaceId: String, directory: String, project: WorkspaceProjectBinding? = null): List<RepositoryInstruction> {
        val root = sourceRoot(workspaceId, project)
        root.workspacePath(directory, allowRoot = true)
        val ancestors = listOf("") + directory.indices.filter { directory[it] == '/' }.map { directory.substring(0, it) } +
            listOf(directory).filter(String::isNotEmpty)
        var remaining = TOTAL_INSTRUCTION_BYTES
        return ancestors.mapNotNull { ancestor ->
            val path = if (ancestor.isEmpty()) "AGENTS.md" else "$ancestor/AGENTS.md"
            val file = try {
                files.read(workspaceId, root.workspacePath(path), maxBytes = INSTRUCTION_BYTES + 1)
            } catch (failure: WorkspaceFileException) {
                if (failure.code == WorkspaceFileException.Code.FILE_NOT_FOUND) return@mapNotNull null
                if (failure.code == WorkspaceFileException.Code.SIZE_LIMIT_EXCEEDED) {
                    return@mapNotNull RepositoryInstruction(path, null, null, RepositoryInstruction.Status.FILE_LIMIT)
                }
                throw failure
            }
            val text = if (file.bytes.size <= INSTRUCTION_BYTES && file.bytes.size <= remaining) decode(file.bytes) else null
            val status = when {
                file.bytes.size > INSTRUCTION_BYTES -> RepositoryInstruction.Status.FILE_LIMIT
                file.bytes.size > remaining -> RepositoryInstruction.Status.TOTAL_LIMIT
                text == null -> RepositoryInstruction.Status.INVALID_UTF8
                else -> RepositoryInstruction.Status.AVAILABLE
            }
            if (text != null) remaining -= file.bytes.size
            RepositoryInstruction(path, file.revision, text, status)
        }
    }

    fun preview(
        workspaceId: String, path: String, revision: String, oldText: String, newText: String,
        project: WorkspaceProjectBinding? = null,
    ): TextPatchPreview {
        validateTextReplacement(oldText, newText)
        val source = readSource(sourceRoot(workspaceId, project), path)
        if (revision != source.revision) throw DevelopmentException(DevelopmentException.Code.STALE, "File revision changed")
        val start = uniqueOriginalSpan(source.text, oldText)
        return TextPatchPreview(path, source.revision, replacementLine(source.text, start), oldText, newText)
    }

    private data class Source(val text: String, val revision: String)

    private fun readSource(root: SourceRoot, path: String): Source {
        val file = files.read(root.workspaceId, root.workspacePath(path), maxBytes = MAX_SOURCE_BYTES + 1)
        if (file.bytes.size > MAX_SOURCE_BYTES) {
            throw DevelopmentException(DevelopmentException.Code.FILE_LIMIT, "File exceeds the source size limit")
        }
        val text = decode(file.bytes) ?: throw DevelopmentException(DevelopmentException.Code.INVALID_UTF8, "File is not UTF-8 source text")
        return Source(text, file.revision)
    }

    private fun sourcePaths(root: SourceRoot, startDirectory: String): List<String> {
        val pending = ArrayDeque<String>().apply { add(startDirectory) }
        val paths = mutableListOf<String>()
        var entries = 0
        while (pending.isNotEmpty()) {
            val directory = pending.removeFirst()
            var cursor: String? = null
            do {
                val page = files.list(root.workspaceId, root.workspacePath(directory, allowRoot = true), cursor, limit = 100)
                entries += page.entries.size.coerceAtLeast(1)
                if (entries > MAX_SEARCH_ENTRIES) {
                    throw DevelopmentException(DevelopmentException.Code.SEARCH_LIMIT, "Search limit reached. Choose a narrower directory")
                }
                for (entry in page.entries) {
                    if ('/' in entry.name) continue
                    val path = if (directory.isEmpty()) entry.name else "$directory/${entry.name}"
                    if (!root.includes(path)) continue
                    if (entry.directory) pending.add(path)
                    else if (entry.sizeBytes <= MAX_SOURCE_BYTES) paths += path
                }
                cursor = page.nextCursor
            } while (cursor != null)
        }
        return paths.sorted()
    }

    private fun sourceRoot(workspaceId: String, project: WorkspaceProjectBinding?): SourceRoot {
        if (project != null && (project.workspaceId != workspaceId || project.id.isBlank() ||
                !isVisibleWorkspacePath(project.relativeRoot, projectedDirectory) ||
                project.relativeRoot.substringBefore('/') == MEMORY_DIRECTORY.trimEnd('/'))) {
            invalid("Invalid project scope for this workspace")
        }
        return SourceRoot(workspaceId, project?.relativeRoot)
    }

    private inner class SourceRoot(val workspaceId: String, private val projectPath: String?) {
        fun includes(path: String): Boolean = isVisibleWorkspacePath(path) &&
            isVisibleWorkspacePath(resolve(path), projectedDirectory)

        fun workspacePath(path: String, allowRoot: Boolean = false): String {
            if (path.isEmpty() && allowRoot) return projectPath.orEmpty()
            if (!includes(path)) invalid("Invalid visible path relative to this source root")
            return resolve(path)
        }

        private fun resolve(path: String): String = projectPath?.let { "$it/$path" } ?: path
    }

    private fun String.sourceLines(): Sequence<String> {
        if (isEmpty()) return emptySequence()
        return removeSuffix("\r\n").let { withoutCrLf ->
            if (withoutCrLf.length != length) withoutCrLf else removeSuffix("\n").removeSuffix("\r")
        }.lineSequence()
    }

    private fun decode(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().takeUnless { '\u0000' in it }
    } catch (_: CharacterCodingException) {
        null
    }

    private fun invalid(message: String): Nothing = throw DevelopmentException(DevelopmentException.Code.INVALID_ARGUMENT, message)

    companion object {
        const val MAX_QUERY_CHARS = 256
        const val MAX_SEARCH_RESULTS = 50
        const val MAX_READ_LINES = 100
        const val MAX_PATCH_CHARS = 4_096
        private const val MAX_SEARCH_ENTRIES = 2_000
        internal const val MAX_SOURCE_BYTES = 128 * 1024
        private const val MAX_READ_CHARS = 16 * 1024
        private const val MATCH_CONTEXT_CHARS = 120
        private const val INSTRUCTION_BYTES = 8 * 1024
        private const val TOTAL_INSTRUCTION_BYTES = 16 * 1024
    }
}

internal fun validateTextReplacement(oldText: String, newText: String) {
    if (oldText.isEmpty() || oldText == newText ||
        oldText.length > DevelopmentService.MAX_PATCH_CHARS || newText.length > DevelopmentService.MAX_PATCH_CHARS) {
        throw DevelopmentException(DevelopmentException.Code.INVALID_ARGUMENT,
            "Provide different bounded replacement text and a nonempty original span")
    }
}

internal fun uniqueOriginalSpan(source: String, oldText: String): Int {
    val start = source.indexOf(oldText)
    if (start < 0) throw DevelopmentException(DevelopmentException.Code.NO_MATCH, "Original span was not found")
    if (source.indexOf(oldText, start + 1) >= 0) {
        throw DevelopmentException(DevelopmentException.Code.AMBIGUOUS_MATCH, "Original span occurs more than once")
    }
    return start
}

internal fun replacementLine(source: String, offset: Int): Int {
    // The second byte-sized character of CRLF belongs to the same delimiter as the first.
    val before = if (offset > 0 && offset < source.length && source[offset - 1] == '\r' && source[offset] == '\n')
        offset - 1 else offset
    return source.substring(0, before).lineSequence().count()
}
