package com.cordiact.app.experience

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.cordiact.core.plugin.ExtensionPackageComponentNode
import com.cordiact.core.plugin.VerificationViewContent
import com.cordiact.interaction.InteractionContext
import com.cordiact.interaction.WorkspaceClientContributions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.Job

internal class PackageSlotComponent(private val publication: WorkspaceClientContributions.SlotComponent) : ClientComponent {
    @Composable
    override fun Content(host: ClientComponentHost) {
        var menu by remember { mutableStateOf<Any?>(null) }
        Box {
            IconButton(onClick = { menu = Any() }) { AppGlyph(GlyphName.Preview, publication.description.label) }
            val opened = menu
            DropdownMenu(expanded = opened != null, onDismissRequest = { menu = null }) {
                if (opened != null) key(opened) {
                    if (publication.description.script == null) {
                        Nodes(publication.description.nodes, host, { menu === opened }) { menu = null }
                    } else {
                        ScriptedContent(host.landscape) { menu === opened }
                    }
                }
            }
        }
    }

    @Composable
    private fun ScriptedContent(landscape: Boolean, visible: () -> Boolean) {
        var frame by remember { mutableStateOf<VerificationViewContent?>(null) }
        var failure by remember { mutableStateOf(false) }
        var waiting by remember { mutableStateOf(true) }
        val scope = rememberCoroutineScope()
        var renderJob by remember { mutableStateOf<Job?>(null) }
        var renderGeneration by remember { mutableStateOf(0) }
        suspend fun render(state: String, action: String?, generation: Int) {
            try {
                val next = runInterruptible(Dispatchers.IO) { publication.render(state, action, landscape) }
                if (generation == renderGeneration && visible() && publication.isCurrent()) {
                    frame = next
                    failure = false
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (generation == renderGeneration && visible() && publication.isCurrent()) failure = true
            } finally {
                if (generation == renderGeneration) waiting = false
            }
        }
        LaunchedEffect(landscape) {
            renderJob?.cancel()
            val generation = renderGeneration + 1
            renderGeneration = generation
            waiting = true
            renderJob = launch { render(frame?.state.orEmpty(), null, generation) }
        }
        if (waiting) Text("正在生成插件视图…", Modifier.padding(16.dp))
        if (failure) {
            Text("插件视图无法加载。", Modifier.padding(16.dp))
            return
        }
        frame?.let { displayed ->
            displayed.lines.forEach { line -> Text(line, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
            displayed.actions.forEach { action ->
                DropdownMenuItem(text = { Text(action.label) }, enabled = !waiting, onClick = {
                    if (!waiting && visible() && publication.isCurrent()) {
                        renderJob?.cancel()
                        val generation = renderGeneration + 1
                        renderGeneration = generation
                        waiting = true
                        renderJob = scope.launch { render(displayed.state, action.id, generation) }
                    }
                })
            }
        }
    }

    @Composable
    private fun Nodes(
        nodes: List<ExtensionPackageComponentNode>, host: ClientComponentHost, current: () -> Boolean, close: () -> Unit,
    ) {
        for (node in nodes) {
            when (node) {
                is ExtensionPackageComponentNode.Text -> Text(node.text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                is ExtensionPackageComponentNode.Group -> {
                    var open by remember { mutableStateOf(false) }
                    DropdownMenuItem(text = { Text(node.label) }, onClick = { open = !open },
                        modifier = Modifier.semantics { stateDescription = if (open) "已展开" else "已折叠" })
                    if (open) Nodes(node.children, host, { current() && open }, close)
                }
                is ExtensionPackageComponentNode.Action -> {
                    val workspace = host.workspaceId
                    val session = host.sessionId
                    val offer = if (workspace != null && session != null) publication.offer(node.action, InteractionContext(session, workspace)) else null
                    if (offer != null) DropdownMenuItem(
                        text = { Text(offer.action.description.label) }, enabled = host.canInsertAction,
                        onClick = { host.insertAction(offer, current, close) },
                    )
                }
            }
        }
    }
}
