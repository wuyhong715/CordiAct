package com.cordiact.core.development

import com.cordiact.core.file.MAX_RELATIVE_PATH_BYTES
import com.cordiact.core.file.MAX_RELATIVE_PATH_DEPTH
import com.cordiact.core.file.WorkspaceFileException
import com.cordiact.core.file.WorkspaceFileService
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

/** Read-only development tools for a CordiAct workspace. */
class DevelopmentService(
    private val files: WorkspaceFileService,
    private val projectedDirectory: String? = null,
) {
    fun search(workspaceId: String, query: String, directory: String, cursor: String?, limit: Int): SourceSearchPage {
        validatePath(directory, allowRoot = true)
        if (query.isBlank() || query.length > MAX_QUERY_CHARS || '\n' in query || '\r' in query ||
            limit !in 1..MAX_SEARCH_RESULTS) invalid("Invalid query or page size")
        val scope = listOf(workspaceId, directory, query).joinToString("\u0000")
        val key = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(scope.encodeToByteArray()),
        )
        val start = if (cursor == null) 0 else cursor.removePrefix("$key:").toIntOrNull()
            ?.takeIf { cursor.startsWith("$key:") && it > 0 } ?: invalid("Invalid cursor for this search")
        var skipped = 0
        val matches = mutableListOf<SourceMatch>()
        for (path in sourcePaths(workspaceId, directory)) {
            val source = try {
                readSource(workspaceId, path)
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

    fun readLines(workspaceId: String, path: String, startLine: Int, count: Int, revision: String?): SourceLines {
        if (startLine < 1 || count !in 1..MAX_READ_LINES) invalid("Invalid line range")
        val source = readSource(workspaceId, path)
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

    fun instructions(workspaceId: String, directory: String): List<RepositoryInstruction> {
        validatePath(directory, allowRoot = true)
        val ancestors = listOf("") + directory.indices.filter { directory[it] == '/' }.map { directory.substring(0, it) } +
            listOf(directory).filter(String::isNotEmpty)
        var remaining = TOTAL_INSTRUCTION_BYTES
        return ancestors.mapNotNull { ancestor ->
            val path = if (ancestor.isEmpty()) "AGENTS.md" else "$ancestor/AGENTS.md"
            val file = try {
                files.read(workspaceId, path, maxBytes = INSTRUCTION_BYTES + 1)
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

    fun preview(workspaceId: String, path: String, revision: String, oldText: String, newText: String): TextPatchPreview {
        if (oldText.isEmpty() || oldText == newText || oldText.length > MAX_PATCH_CHARS || newText.length > MAX_PATCH_CHARS) {
            invalid("Provide different bounded replacement text and a nonempty original span")
        }
        val source = readSource(workspaceId, path)
        if (revision != source.revision) throw DevelopmentException(DevelopmentException.Code.STALE, "File revision changed")
        val start = source.text.indexOf(oldText)
        if (start < 0) throw DevelopmentException(DevelopmentException.Code.NO_MATCH, "Original span was not found")
        if (source.text.indexOf(oldText, start + 1) >= 0) {
            throw DevelopmentException(DevelopmentException.Code.AMBIGUOUS_MATCH, "Original span occurs more than once")
        }
        val line = source.text.substring(0, start).lineSequence().count()
        return TextPatchPreview(path, source.revision, line, oldText, newText)
    }

    private data class Source(val text: String, val revision: String)

    private fun readSource(workspaceId: String, path: String): Source {
        validatePath(path, allowRoot = false)
        val file = files.read(workspaceId, path, maxBytes = MAX_SOURCE_BYTES + 1)
        if (file.bytes.size > MAX_SOURCE_BYTES) {
            throw DevelopmentException(DevelopmentException.Code.FILE_LIMIT, "File exceeds the source size limit")
        }
        val text = decode(file.bytes) ?: throw DevelopmentException(DevelopmentException.Code.INVALID_UTF8, "File is not UTF-8 source text")
        return Source(text, file.revision)
    }

    private fun sourcePaths(workspaceId: String, root: String): List<String> {
        val pending = ArrayDeque<String>().apply { add(root) }
        val paths = mutableListOf<String>()
        var entries = 0
        while (pending.isNotEmpty()) {
            val directory = pending.removeFirst()
            var cursor: String? = null
            do {
                val page = files.list(workspaceId, directory, cursor, limit = 100)
                entries += page.entries.size.coerceAtLeast(1)
                if (entries > MAX_SEARCH_ENTRIES) {
                    throw DevelopmentException(DevelopmentException.Code.SEARCH_LIMIT, "Search limit reached. Choose a narrower directory")
                }
                for (entry in page.entries) {
                    if (directory.isEmpty() && entry.name == projectedDirectory) continue
                    if (entry.name.startsWith('.') || entry.name.any { it.code < 32 || it == '\\' }) continue
                    val path = if (directory.isEmpty()) entry.name else "$directory/${entry.name}"
                    if (entry.directory) pending.add(path)
                    else if (entry.sizeBytes <= MAX_SOURCE_BYTES) paths += path
                }
                cursor = page.nextCursor
            } while (cursor != null)
        }
        return paths.sorted()
    }

    private fun validatePath(path: String, allowRoot: Boolean) {
        if (path.isEmpty() && allowRoot) return
        val segments = path.split('/')
        if (segments.first() == projectedDirectory || segments.size > MAX_RELATIVE_PATH_DEPTH || path.encodeToByteArray().size > MAX_RELATIVE_PATH_BYTES ||
            path.any { it.code < 32 || it == '\\' } || segments.any { it.isEmpty() || it.startsWith('.') }) {
            invalid("Invalid visible workspace-relative path")
        }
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
        private const val MAX_SOURCE_BYTES = 128 * 1024
        private const val MAX_READ_CHARS = 16 * 1024
        private const val MATCH_CONTEXT_CHARS = 120
        private const val INSTRUCTION_BYTES = 8 * 1024
        private const val TOTAL_INSTRUCTION_BYTES = 16 * 1024
    }
}
