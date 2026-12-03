package com.cordiact.app.experience

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cordiact.app.experience.tabs.WorkTab
import com.cordiact.app.experience.tabs.WorkbenchProfileStore
import com.cordiact.app.experience.tabs.WorkbenchProfiles
import com.cordiact.app.remote.*
import com.cordiact.core.remote.RemoteBackendKind
import com.cordiact.core.workbench.WorkbenchTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun ExperienceScreen(viewModel: ExperienceViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val workspaceId = state.workspace?.id
    val context = LocalContext.current.applicationContext
    val store = remember(context) { WorkbenchProfileStore(context) }
    var profiles by remember(workspaceId) { mutableStateOf<WorkbenchProfiles?>(null) }
    var layoutReadFailed by remember(workspaceId) { mutableStateOf(false) }
    LaunchedEffect(workspaceId) {
        if (workspaceId == null) return@LaunchedEffect
        try {
            profiles = withContext(Dispatchers.IO) { store.load(workspaceId) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            layoutReadFailed = true
        }
    }
    var remoteKind by rememberSaveable(workspaceId) { mutableStateOf<RemoteBackendKind?>(null) }
    var showDirectory by rememberSaveable(workspaceId) { mutableStateOf(false) }
    var remoteTarget by remember(workspaceId) { mutableStateOf<RemoteTarget?>(null) }
    var selectedProposal by remember(workspaceId) { mutableStateOf<CordiRemoteDraft?>(null) }
    val app = context as com.cordiact.app.CordiActApplication
    val connectionsRevision by app.remoteConnectors.revision.collectAsStateWithLifecycle()
    val proposals by app.remoteDirectory.proposals.collectAsStateWithLifecycle()
    val available = remember(workspaceId, connectionsRevision) { workspaceId?.let(app.remoteConnectors::available).orEmpty() }
    val profile = profiles?.selected ?: WorkbenchProfiles.presets.getValue(WorkbenchProfiles.CLASSIC)
    val dark = when (profile.theme) {
        WorkbenchTheme.LIGHT -> false
        WorkbenchTheme.DARK -> true
        WorkbenchTheme.SYSTEM -> isSystemInDarkTheme()
    }
    ExperienceTheme(darkTheme = dark, accent = profile.accent) {
        val selectedRemote = remoteKind
        if (selectedRemote != null && workspaceId != null) {
            RemoteWorkbenchScreen(workspaceId, selectedRemote, remoteTarget,
                selectedProposal?.takeIf { proposals[it.owner] == it && state.sessionId == it.owner },
                onConsumed = app.remoteDirectory::remove,
            ) { remoteKind = null; remoteTarget = null; selectedProposal = null }
        } else if (showDirectory && workspaceId != null) {
            fun revealLocalSession() {
                viewModel.state.value.sessionId?.let { id ->
                    com.cordiact.app.experience.tabs.TabsController(
                        com.cordiact.app.experience.tabs.PrefsTabStore(context),
                    ).open(WorkTab.Session(id))
                }
                showDirectory = false
            }
            SessionDirectoryScreen(workspaceId, state.sessions, available, app.remoteDirectory,
                localDirectory = { app.conversationCatalog.sessionProjects.status(workspaceId, it).project?.relativeRoot },
                onLocal = { viewModel.selectSession(it, ::revealLocalSession) },
                onRemote = { remoteTarget = it; remoteKind = it.address.kind },
                onConnect = { remoteTarget = null; remoteKind = it },
                onNew = { viewModel.newSession(workspaceId, ::revealLocalSession) },
                onBack = { showDirectory = false })
        } else ExperienceContent(
            viewModel, state, profiles, layoutReadFailed,
            onOpenRemote = { remoteTarget = null; remoteKind = it },
            onOpenDirectory = { showDirectory = true },
            proposal = proposals[state.sessionId],
            onReviewProposal = { draft ->
                if (viewModel.state.value.sessionId == draft.owner && draft.target.address.workspace == workspaceId) {
                    selectedProposal = draft
                    remoteTarget = draft.target
                    remoteKind = draft.target.address.kind
                }
            },
            onDismissProposal = app.remoteDirectory::remove,
            onSaveLayout = { next ->
                val owner = checkNotNull(workspaceId)
                val previous = checkNotNull(profiles)
                check(viewModel.state.value.workspace?.id == owner)
                withContext(Dispatchers.IO) { store.save(owner, previous, next) }
                profiles = next
            },
            onRestoreLayouts = {
                val owner = checkNotNull(workspaceId)
                check(viewModel.state.value.workspace?.id == owner)
                withContext(Dispatchers.IO) { store.restoreDefault(owner) }
                profiles = WorkbenchProfiles()
                layoutReadFailed = false
            },
        )
    }
}
