package com.cordiact.app.experience

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cordiact.app.CordiActApplication
import com.cordiact.core.plugin.PackageAgentContributions
import com.cordiact.core.plugin.PackageAgentContributions.SessionPresetRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

@Composable
internal fun SessionPackagePresetPicker(app: CordiActApplication, workspaceId: String, sessionId: String, enabled: Boolean) {
    val catalog = app.conversationCatalog.packageAgentContributions
    val publications by catalog.sessionPresetChanges.collectAsStateWithLifecycle()
    val choices = remember(workspaceId, publications) { catalog.sessionPresets(workspaceId) }
    val store = app.conversationCatalog.sessionPackagePresets
    var selection by remember(workspaceId, sessionId) { mutableStateOf<Result<SessionPresetRef?>?>(null) }
    var pending by remember(workspaceId, sessionId) { mutableStateOf(false) }
    var expanded by remember(workspaceId, sessionId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(workspaceId, sessionId) {
        selection = runInterruptible(Dispatchers.IO) { runCatching { store.selection(workspaceId, sessionId) } }
    }
    if (selection == null || (choices.isEmpty() && selection?.getOrNull() == null && selection?.isFailure != true)) return
    val selected = selection?.getOrNull()
    val chosen = choices.firstOrNull { it.ref == selected }
    val label = when {
        selection?.isFailure == true -> "预设设置不可读"
        chosen != null -> chosen.profile.displayName
        selected != null -> "预设不可用"
        else -> "会话预设"
    }
    fun select(preset: PackageAgentContributions.SessionPreset?) {
        if (!enabled || pending) return
        expanded = false
        pending = true
        scope.launch {
            try {
                selection = runInterruptible(Dispatchers.IO) {
                    runCatching {
                        check(app.activeSessionId == sessionId && !app.turnService.isTurnActive(sessionId))
                        check(preset?.isCurrent() != false)
                        store.select(workspaceId, sessionId, preset?.ref)
                        preset?.ref
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                pending = false
            }
        }
    }
    Box {
        TextButton(onClick = { expanded = true }, enabled = enabled && !pending) {
            Text(label, maxLines = 1)
        }
        DropdownMenu(expanded = expanded && enabled && !pending, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("恢复会话默认") }, onClick = { select(null) })
            choices.forEach { preset ->
                DropdownMenuItem(
                    text = { Text("${preset.profile.displayName} · ${preset.ref.id} @ ${preset.ref.version}") },
                    enabled = preset !== chosen,
                    onClick = { select(preset) },
                )
            }
        }
    }
}
