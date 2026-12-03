package com.cordiact.app.experience

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import com.cordiact.app.CordiActApplication
import com.cordiact.app.remote.*
import com.cordiact.interaction.InteractionContext

@Composable
internal fun WorkbenchSessionProjectDialogs(
    settingsApp: CordiActApplication,
    viewModel: ExperienceViewModel,
    state: ExperienceState,
    owner: InteractionContext,
    ownerPending: Boolean,
    onDismiss: () -> Unit,
) {
    key(owner) {
        val projects = settingsApp.conversationCatalog.sessionProjects
        val tasks = settingsApp.hostTasks
        var showHostTask by remember { mutableStateOf(false) }
        val editable = !ownerPending && !state.running && state.currentApprovals.isEmpty()
        LaunchedEffect(ownerPending) {
            if (ownerPending) showHostTask = false
        }
        fun requireTaskOwner() {
            val latest = viewModel.state.value
            check(settingsApp.activeSessionId == owner.sessionId && latest.sessionId == owner.sessionId &&
                latest.workspace?.id == owner.workspaceId && !latest.loading && !latest.archived)
        }
        fun requireEditable() {
            check(settingsApp.activeSessionId == owner.sessionId && !settingsApp.turnService.isTurnActive(owner.sessionId))
            val latest = viewModel.state.value
            check(latest.sessionId == owner.sessionId && latest.workspace?.id == owner.workspaceId &&
                !latest.loading && !latest.archived && !latest.running && latest.currentApprovals.isEmpty())
        }
        if (showHostTask && !ownerPending && tasks != null) {
            HostTaskDialog(
                read = {
                    requireTaskOwner()
                    tasks.get(owner.workspaceId, owner.sessionId)
                },
                bind = { grant ->
                    requireTaskOwner()
                    tasks.bind(owner.workspaceId, owner.sessionId, grant)
                },
                disconnect = {
                    requireTaskOwner()
                    tasks.disconnect(owner.workspaceId, owner.sessionId)
                },
                readStatus = { binding ->
                    requireTaskOwner()
                    tasks.status(binding)
                },
                readDiff = { binding ->
                    requireTaskOwner()
                    tasks.diff(binding)
                },
                onDismiss = { showHostTask = false },
            )
        } else SessionProjectDialog(
            editable = editable,
            read = { projects.status(owner.workspaceId, owner.sessionId) },
            previewInstructions = { projectId, cwd ->
                requireEditable()
                projects.previewInstructions(owner.workspaceId, owner.sessionId, projectId, cwd)
            },
            bind = { expected, projectId, cwd, trust, approved ->
                requireEditable()
                projects.bind(owner.workspaceId, owner.sessionId, expected, projectId, cwd, trust, approved)
            },
            detach = { expected ->
                requireEditable()
                projects.detach(owner.workspaceId, owner.sessionId, expected)
            },
            onDismiss = onDismiss,
            readPatchResults = settingsApp.conversationCatalog.projectPatches?.let { patches ->
                { patches.recent(owner.workspaceId, owner.sessionId) }
            },
            openHostTask = if (ownerPending || tasks == null) null else ({ showHostTask = true }),
            exportPatch = { expected ->
                requireEditable()
                projects.withExpected(owner.workspaceId, owner.sessionId, expected) { project ->
                    settingsApp.conversationCatalog.projectImports.exportChanges(requireNotNull(project))
                }
            },
            readDevelopment = settingsApp.conversationCatalog.projectChangeSets?.let { changes -> { selection ->
                requireTaskOwner()
                changes.developmentStatus(selection)
            } },
            cancelDevelopment = settingsApp.conversationCatalog.projectChangeSets?.let { changes -> { selection, id ->
                requireTaskOwner()
                // Task authorization is independent from the foreground conversation.
                // Revoking it must not stop an unrelated turn in this session.
                changes.closeTask(selection, id, cancel = true)
                changes.developmentStatus(selection)
            } },
            readDevelopmentActivity = {
                requireTaskOwner()
                sessionAgentActivity(settingsApp, owner.sessionId) to
                    settingsApp.conversationCatalog.jobRegistry.list(owner.sessionId).sortedByDescending { it.startedAtMillis }
            },
            latestProjectReview = { project ->
                state.turns.lastOrNull { it.belongsToProject(project) }?.let { review ->
                    review.reviewSnapshot?.let { review.phase to it }
                }
            },
        )
    }
}
