package com.cordiact.core.development

import com.cordiact.core.conversation.ConversationSession
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.file.WorkspaceFileService
import java.util.UUID

data class SessionProjectSelection(
    val workspaceId: String,
    val sessionId: String,
    val projectId: String,
    val cwd: String,
    val trustInstructions: Boolean,
    val approvedInstructions: List<ProjectInstructionRevision> = emptyList(),
    val selectionId: String = UUID.randomUUID().toString(),
)

data class ProjectInstructionRevision(val path: String, val revision: String?, val status: RepositoryInstruction.Status)

data class SessionProjectStatus(
    val selection: SessionProjectSelection?,
    val project: WorkspaceProjectBinding?,
    val isCurrent: Boolean,
    val instructionsCurrent: Boolean,
)

data class SessionProjectTurn(
    val selection: SessionProjectSelection,
    val instructions: List<RepositoryInstruction>,
) {
    fun modelContext(): String = buildString {
        append("Development tool paths are project-relative. Default directory: `").append(selection.cwd).append('`')
        for (source in instructions) {
            val text = source.text?.trim()?.takeIf(String::isNotBlank) ?: continue
            append("\n\n# ").append(source.path).append('\n').append(text)
        }
    }
}

interface SessionProjectStore {
    fun selection(sessionId: String): SessionProjectSelection?
    fun save(binding: SessionProjectSelection)
    fun remove(sessionId: String)
}

/** Explicit user selection. An operation holding an old selection may never fall back to workspace scope. */
class SessionProjectBindings(
    private val projects: WorkspaceProjectBindings,
    private val store: SessionProjectStore,
    private val files: WorkspaceFileService,
    private val development: DevelopmentService,
    private val sessionFor: (String) -> ConversationSession?,
    private val workspaceActive: (String) -> Boolean,
) {
    @Synchronized
    fun status(workspaceId: String, sessionId: String): SessionProjectStatus {
        requireUserSession(workspaceId, sessionId)
        val selection = store.selection(sessionId)
        val project = projects.current(workspaceId)
        val current = selection != null && selection.workspaceId == workspaceId && selection.projectId == project?.id
        val instructionsCurrent = current && selection?.let {
            !it.trustInstructions || runCatching {
                instructions(requireNotNull(project), it.cwd).revisions() == it.approvedInstructions
            }.getOrDefault(false)
        } == true
        return SessionProjectStatus(selection, project, current, instructionsCurrent)
    }

    @Synchronized
    fun bind(
        workspaceId: String,
        sessionId: String,
        expected: SessionProjectSelection?,
        projectId: String,
        cwd: String,
        trustInstructions: Boolean,
        approvedInstructions: List<ProjectInstructionRevision>? = null,
    ): SessionProjectSelection {
        requireUserSession(workspaceId, sessionId)
        if (store.selection(sessionId) != expected) stale()
        val project = projects.current(workspaceId)?.takeIf { it.id == projectId } ?: stale()
        return projects.withCurrent(project) {
            requireDirectory(project, cwd)
            val revisions = if (trustInstructions) instructions(project, cwd).revisions() else emptyList()
            if (trustInstructions && revisions != approvedInstructions) {
                stale("Project instructions changed. Review their current contents before trusting them.")
            }
            SessionProjectSelection(workspaceId, sessionId, projectId, cwd, trustInstructions, revisions).also(store::save)
        }
    }

    @Synchronized
    fun previewInstructions(workspaceId: String, sessionId: String, projectId: String, cwd: String): List<RepositoryInstruction> {
        requireUserSession(workspaceId, sessionId)
        val project = projects.current(workspaceId)?.takeIf { it.id == projectId } ?: stale()
        return projects.withCurrent(project) {
            requireDirectory(project, cwd)
            instructions(project, cwd)
        }
    }

    @Synchronized
    fun detach(workspaceId: String, sessionId: String, expected: SessionProjectSelection) {
        requireUserSession(workspaceId, sessionId)
        if (store.selection(sessionId) != expected) stale()
        store.remove(sessionId)
    }

    @Synchronized
    fun captureTurn(workspaceId: String, sessionId: String): SessionProjectTurn? {
        val selection = store.selection(projectOwner(workspaceId, sessionId).id) ?: return null
        return captureTurn(workspaceId, sessionId, selection)
    }

    fun captureTurn(workspaceId: String, sessionId: String, selection: SessionProjectSelection): SessionProjectTurn =
        withExpected(workspaceId, sessionId, selection) { current ->
            val project = requireNotNull(current)
            val sources = if (selection.trustInstructions) instructions(project, selection.cwd) else emptyList()
            if (sources.revisions() != selection.approvedInstructions) {
                stale("Project instructions changed. Confirm their revisions in the session project settings.")
            }
            SessionProjectTurn(selection, sources)
        }

    @Synchronized
    fun <T> withExpected(
        workspaceId: String,
        sessionId: String?,
        expected: SessionProjectSelection?,
        block: (WorkspaceProjectBinding?) -> T,
    ): T {
        if (sessionId == null) {
            if (expected != null) stale()
            return block(null)
        }
        val owner = projectOwner(workspaceId, sessionId)
        if (store.selection(owner.id) != expected) stale()
        if (expected == null) return block(null)
        if (expected.workspaceId != workspaceId || expected.sessionId != owner.id) stale()
        val project = projects.current(workspaceId)?.takeIf { it.id == expected.projectId } ?: stale()
        try {
            return projects.withCurrent(project) { block(project) }
        } catch (_: ProjectRegistrationChanged) {
            stale()
        }
    }

    private fun projectOwner(workspaceId: String, sessionId: String): ConversationSession {
        if (!workspaceActive(workspaceId)) stale()
        var child = sessionFor(sessionId) ?: stale()
        while (true) {
            if (child.workspaceId != workspaceId || child.archivedAtMillis != null) stale()
            if (child.kind == SessionKind.USER) return child
            val parent = child.parentSessionId?.let(sessionFor) ?: stale()
            if (parent.depth >= child.depth) stale()
            child = parent
        }
    }

    private fun requireUserSession(workspaceId: String, sessionId: String) {
        val session = sessionFor(sessionId)
        if (session == null || session.workspaceId != workspaceId || session.kind != SessionKind.USER || session.archivedAtMillis != null ||
            !workspaceActive(workspaceId)) stale("The session project is unavailable.")
    }

    private fun requireDirectory(project: WorkspaceProjectBinding, cwd: String) {
        val directory = if (cwd == ".") project.relativeRoot else projects.resolvePatch(project, cwd)
        files.list(project.workspaceId, directory, limit = 1)
    }

    private fun instructions(project: WorkspaceProjectBinding, cwd: String): List<RepositoryInstruction> =
        development.instructions(project.workspaceId, if (cwd == ".") "" else cwd, project)

    private fun List<RepositoryInstruction>.revisions() = map { ProjectInstructionRevision(it.path, it.revision, it.status) }

    private fun stale(message: String = "Project selection changed. Reopen the session project settings."): Nothing =
        throw DevelopmentException(DevelopmentException.Code.STALE, message)
}
