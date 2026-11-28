package com.cordiact.app.memory

import com.cordiact.core.file.WorkspaceFileContent
import com.cordiact.core.file.WorkspaceFileEntry
import com.cordiact.core.file.WorkspaceFileException
import com.cordiact.core.file.WorkspaceFilePage
import com.cordiact.core.file.WorkspaceFileProjection
import com.cordiact.core.memory.MemoryCitation
import com.cordiact.core.memory.renderCitations

internal class MemoryFileProjection(private val memory: WorkspaceMemory) : WorkspaceFileProjection {
    override val directory = "memory"

    override fun present(workspaceId: String): Boolean = memory.state(workspaceId).enabled

    override fun list(workspaceId: String, path: String, cursor: String?, limit: Int): WorkspaceFilePage {
        val paths = documents(workspaceId, path)
        val names = paths.keys.filter { it.startsWith("$path/") }.map { it.removePrefix("$path/").substringBefore('/') }
            .distinct().sorted()
        if (names.isEmpty() && path != directory) throw missing()
        val offset = if (cursor == null) 0 else cursor.toIntOrNull()?.takeIf { it in 0..names.size }
            ?: throw WorkspaceFileException(WorkspaceFileException.Code.CURSOR_INVALID, "Invalid memory cursor")
        val page = names.drop(offset).take(limit)
        val entries = page.map { name ->
            val body = paths["$path/$name"]
            WorkspaceFileEntry(name, body == null, body?.encodeToByteArray()?.size?.toLong() ?: 0L, body?.let(::fingerprint))
        }
        return WorkspaceFilePage(entries, (offset + page.size).takeIf { it < names.size }?.toString())
    }

    override fun read(workspaceId: String, path: String, offset: Long, maxBytes: Int): WorkspaceFileContent {
        val text = documents(workspaceId, path)[path] ?: throw missing()
        val bytes = text.encodeToByteArray()
        if (offset > bytes.size) throw WorkspaceFileException(WorkspaceFileException.Code.SIZE_LIMIT_EXCEEDED, "Read offset exceeds file size")
        return WorkspaceFileContent(bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + maxBytes)), fingerprint(text))
    }

    private fun documents(workspaceId: String, path: String): Map<String, String> {
        val state = memory.state(workspaceId)
        if (!state.enabled) throw missing()
        return buildMap {
            if (path == directory || path == "memory/memory_summary.md") put("memory/memory_summary.md", "v1\n\n" + renderSummary(state))
            if (path == directory || path == "memory/MEMORY.md") put("memory/MEMORY.md", buildString {
                appendLine("# Memory")
                for (entry in state.visibleEntries()) {
                    appendLine("## ${entry.id}")
                    appendLine(entry.text)
                    appendLine(renderCitations(entry.sources.sorted().map {
                        MemoryCitation("${WorkspaceMemory.EVIDENCE_DIRECTORY}$it.md", 1, it)
                    }))
                }
            })
            for (evidence in state.publishedEvidence.values) {
                val file = "${WorkspaceMemory.EVIDENCE_DIRECTORY}${evidence.sessionId}.md"
                if (file.startsWith(path)) put(file, "# ${evidence.title}\n\n${evidence.text}\n")
            }
            for (skill in state.skills.filter { it.approved }) {
                val file = "memory/skills/${skill.name}/SKILL.md"
                if (file.startsWith(path)) put(file, "---\nname: ${skill.name}\ndescription: Workflow learned in this workspace\n---\n\n${skill.text}\n")
            }
        }
    }

    private fun missing() = WorkspaceFileException(WorkspaceFileException.Code.FILE_NOT_FOUND, "Memory file is unavailable")
}
