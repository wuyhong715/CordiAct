package com.cordiact.core.development

import com.cordiact.core.conversation.ConversationSession
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.file.WorkspaceFileException
import com.cordiact.core.file.WorkspaceFileService
import com.google.gson.JsonArray
import com.google.gson.JsonObject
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
        append("\nFor a multi-file development task, inspect revisions, present a plan, and use the project change-set tools if available.")
        append(" Request task authorization once for the exact files and expected number of applications.")
        append(" Prepare a change set before applying it, and report conflicts or partial results.")
        append(" Use project_task_status to resume or report a task before requesting new authorization.")
        append(" Pass the task ID to the JavaScript verifier if available, and report the snapshot revision.")
        append(" Use finish_project_task when the work and verification evidence are ready to hand back.")
        for (source in instructions) {
            val text = source.text?.trim()?.takeIf(String::isNotBlank) ?: continue
            append("\n\n# ").append(source.path).append('\n').append(text)
        }
    }

    fun receipt(): String = JsonObject().apply {
        addProperty("project_id", selection.projectId)
        addProperty("cwd", selection.cwd)
        add("instructions", JsonArray().apply {
            instructions.forEach { source -> add(JsonObject().apply {
                addProperty("path", source.path)
                addProperty("revision", source.revision)
                addProperty("status", source.status.name)
            }) }
        })
    }.toString()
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
        if (selection == null || project == null || selection.workspaceId != workspaceId || selection.projectId != project.id) {
            return SessionProjectStatus(selection, project, isCurrent = false, instructionsCurrent = false)
        }
        return try {
            projects.withCurrent(project) {
                requireCurrentDirectory(project, selection.cwd)
                val instructionsCurrent = !selection.trustInstructions || runCatching {
                    instructions(project, selection.cwd).revisions() == selection.approvedInstructions
                }.getOrDefault(false)
                SessionProjectStatus(selection, project, isCurrent = true, instructionsCurrent = instructionsCurrent)
            }
        } catch (_: DevelopmentException) {
            SessionProjectStatus(selection, project, isCurrent = false, instructionsCurrent = false)
        } catch (_: ProjectRegistrationChanged) {
            SessionProjectStatus(selection, projects.current(workspaceId), isCurrent = false, instructionsCurrent = false)
        }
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
        val selection = currentSelection(workspaceId, sessionId) ?: return null
        return captureTurn(workspaceId, sessionId, selection)
    }

    fun captureTurn(workspaceId: String, sessionId: String, selection: SessionProjectSelection): SessionProjectTurn =
        withExpected(workspaceId, sessionId, selection) { current ->
            val project = requireNotNull(current)
            requireCurrentDirectory(project, selection.cwd)
            val sources = if (selection.trustInstructions) instructions(project, selection.cwd) else emptyList()
            if (sources.revisions() != selection.approvedInstructions) {
                stale("Project instructions changed. Confirm their revisions in the session project settings.")
            }
            SessionProjectTurn(selection, sources)
        }

    /** Isolated operations use the selected project without importing its instructions. */
    @Synchronized
    fun <T> withCurrentScope(workspaceId: String, sessionId: String, block: (WorkspaceProjectBinding?) -> T): T =
        withSelectedScope(workspaceId, sessionId, currentSelection(workspaceId, sessionId), block)

    @Synchronized
    fun currentSelection(workspaceId: String, sessionId: String): SessionProjectSelection? =
        store.selection(projectOwner(workspaceId, sessionId).id)

    fun <T> withSelectedScope(
        workspaceId: String, sessionId: String, selection: SessionProjectSelection?, block: (WorkspaceProjectBinding?) -> T,
    ): T =
        withExpected(workspaceId, sessionId, selection) { project ->
            if (selection != null) requireCurrentDirectory(requireNotNull(project), selection.cwd)
            block(project)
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

    private fun requireCurrentDirectory(project: WorkspaceProjectBinding, cwd: String) {
        try {
            requireDirectory(project, cwd)
        } catch (_: WorkspaceFileException) {
            stale("Project working directory is unavailable. Reopen the session project settings.")
        } catch (_: IllegalArgumentException) {
            stale("Project working directory is unavailable. Reopen the session project settings.")
        }
    }

    private fun instructions(project: WorkspaceProjectBinding, cwd: String): List<RepositoryInstruction> =
        development.instructions(project.workspaceId, if (cwd == ".") "" else cwd, project)

    private fun List<RepositoryInstruction>.revisions() = map { ProjectInstructionRevision(it.path, it.revision, it.status) }

    private fun stale(message: String = "Project selection changed. Reopen the session project settings."): Nothing =
        throw DevelopmentException(DevelopmentException.Code.STALE, message)
}
