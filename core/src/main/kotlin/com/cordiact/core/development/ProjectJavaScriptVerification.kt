package com.cordiact.core.development

import com.cordiact.core.file.WorkspaceFileService
import com.cordiact.core.sandbox.sha256Hex
import com.google.gson.Gson
import java.nio.ByteBuffer

data class JavaScriptVerificationSnapshot(
    val entry: String,
    val revision: String,
    val modules: Map<String, String>,
)

/** Captures source for an isolated runner. The runner receives no live workspace handles. */
class ProjectJavaScriptVerification(
    private val files: WorkspaceFileService,
    private val projects: WorkspaceProjectBindings,
    private val sessions: SessionProjectBindings,
) {
    fun capture(selection: SessionProjectSelection, entry: String): JavaScriptVerificationSnapshot =
        sessions.withExpected(selection.workspaceId, selection.sessionId, selection) { project ->
            requireNotNull(project)
            require(isVisibleWorkspacePath(entry) && isModule(entry)) { "Choose a project-relative .js or .cjs test file" }
            val modules = sortedMapOf<String, String>()
            val pending = ArrayDeque<String>().apply { add("") }
            var bytesRemaining = MAX_SOURCE_BYTES
            var entriesRemaining = MAX_ENTRIES
            while (pending.isNotEmpty()) {
                val directory = pending.removeFirst()
                val workspacePath = if (directory.isEmpty()) project.relativeRoot else projects.resolvePatch(project, directory)
                var cursor: String? = null
                do {
                    val page = files.list(project.workspaceId, workspacePath, cursor, limit = 100)
                    entriesRemaining -= page.entries.size + 1
                    require(entriesRemaining >= 0) { "JavaScript verification project has too many entries" }
                    for (item in page.entries) {
                        if ('/' in item.name) continue
                        val path = if (directory.isEmpty()) item.name else "$directory/${item.name}"
                        if (!isVisibleWorkspacePath(path)) continue
                        if (item.directory) {
                            if (item.name != "node_modules") pending.add(path)
                        } else if (isModule(path)) {
                            val content = files.read(project.workspaceId, projects.resolvePatch(project, path), maxBytes = bytesRemaining + 1)
                            require(content.bytes.size <= bytesRemaining) { "JavaScript verification source limit exceeded" }
                            require(item.revision == null || item.revision == content.revision) { "Project changed while capturing verification input" }
                            bytesRemaining -= content.bytes.size
                            val source = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content.bytes)).toString()
                            require('\u0000' !in source) { "JavaScript modules must be UTF-8 text" }
                            modules[path] = source
                        }
                    }
                    cursor = page.nextCursor
                } while (cursor != null)
            }
            require(entry in modules) { "Test entry was not found in the project snapshot" }
            JavaScriptVerificationSnapshot(entry, sha256Hex(Gson().toJson(modules).encodeToByteArray()), modules.toMap())
        }

    private fun isModule(path: String) = path.endsWith(".js") || path.endsWith(".cjs")

    private companion object {
        const val MAX_SOURCE_BYTES = 10 * 1024
        const val MAX_ENTRIES = 2000
    }
}
