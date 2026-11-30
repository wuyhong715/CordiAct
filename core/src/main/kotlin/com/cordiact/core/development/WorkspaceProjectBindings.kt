package com.cordiact.core.development

import com.cordiact.core.file.MAX_RELATIVE_PATH_BYTES
import com.cordiact.core.file.MAX_RELATIVE_PATH_DEPTH
import com.cordiact.core.file.WorkspaceFileService
import com.cordiact.core.workspace.MEMORY_DIRECTORY
import java.util.UUID

/** One host-approved project directory in a workspace. The ID changes when the root is replaced. */
data class WorkspaceProjectBinding(val workspaceId: String, val id: String, val relativeRoot: String)

interface WorkspaceProjectStore {
    fun get(workspaceId: String): WorkspaceProjectBinding?
    fun put(workspaceId: String, binding: WorkspaceProjectBinding?)
}

internal class ProjectRegistrationChanged : IllegalStateException("Project registration changed. Reopen the project settings.")

/** Settings is the only writer. Project files and model instructions cannot register themselves. */
class WorkspaceProjectBindings(
    private val files: WorkspaceFileService,
    private val store: WorkspaceProjectStore,
    private val projectedDirectory: String? = null,
) {
    @Synchronized
    fun current(workspaceId: String): WorkspaceProjectBinding? = store.get(workspaceId)?.also {
        check(it.workspaceId == workspaceId && it.id.isNotBlank() && isProjectRoot(it.relativeRoot)) {
            "Stored project binding is invalid"
        }
    }

    @Synchronized
    fun replace(workspaceId: String, expected: WorkspaceProjectBinding?, relativeRoot: String?): WorkspaceProjectBinding? {
        val previous = current(workspaceId)
        check(previous == expected) { "Project registration changed. Refresh and try again." }
        if (relativeRoot == null) {
            if (previous != null) store.put(workspaceId, null)
            return null
        }
        require(isProjectRoot(relativeRoot)) { "Choose a visible directory inside this workspace" }
        files.list(workspaceId, relativeRoot, limit = 1)
        if (previous?.relativeRoot == relativeRoot) return previous
        return WorkspaceProjectBinding(workspaceId, UUID.randomUUID().toString(), relativeRoot).also { store.put(workspaceId, it) }
    }

    /** Publishes an already prepared copy under the same registration lock used by replace. */
    @Synchronized
    internal fun publishImported(
        workspaceId: String, expected: WorkspaceProjectBinding?, relativeRoot: String, publish: () -> Unit,
    ): WorkspaceProjectBinding {
        if (current(workspaceId) != expected) throw ProjectRegistrationChanged()
        require(isProjectRoot(relativeRoot))
        publish()
        return checkNotNull(replace(workspaceId, expected, relativeRoot))
    }

    fun resolvePatch(binding: WorkspaceProjectBinding, relativePath: String): String {
        require(isProjectRoot(binding.relativeRoot) && isVisibleWorkspacePath(relativePath)) {
            "Choose a visible patch inside the registered project"
        }
        val path = "${binding.relativeRoot}/$relativePath"
        require(isVisibleWorkspacePath(path, projectedDirectory)) { "Project path exceeds the workspace path limit" }
        return path
    }

    /** Linearizes dispatch with registration changes. Operations already submitted may settle. */
    @Synchronized
    fun <T> withCurrent(binding: WorkspaceProjectBinding, dispatch: () -> T): T {
        if (current(binding.workspaceId) != binding) throw ProjectRegistrationChanged()
        return dispatch()
    }

    private fun isProjectRoot(path: String): Boolean =
        isVisibleWorkspacePath(path, projectedDirectory) && path.substringBefore('/') != MEMORY_DIRECTORY.trimEnd('/')
}

internal fun isVisibleWorkspacePath(path: String, excludedRoot: String? = null): Boolean {
    val segments = path.split('/')
    return path.encodeToByteArray().size <= MAX_RELATIVE_PATH_BYTES && segments.size <= MAX_RELATIVE_PATH_DEPTH &&
        segments.first() != excludedRoot && segments.none { it.isEmpty() || it.startsWith('.') } &&
        path.none { it == '\\' || it.isISOControl() }
}
