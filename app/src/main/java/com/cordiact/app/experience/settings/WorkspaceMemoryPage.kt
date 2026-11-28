package com.cordiact.app.experience.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cordiact.app.CordiActApplication
import com.cordiact.app.memory.MemoryEntry
import com.cordiact.app.memory.MemorySession
import com.cordiact.app.memory.MemoryWorkspace
import com.cordiact.app.memory.WorkspaceMemory
import com.cordiact.app.experience.settings.components.SettingsGroup
import com.cordiact.app.experience.settings.components.SettingsRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun WorkspaceMemoryPage(app: CordiActApplication, workspace: String, onModelSettings: () -> Unit) {
    val memory = app.workspaceMemory
    val revision by memory.updates.collectAsStateWithLifecycle()
    var state by remember(workspace) { mutableStateOf<MemoryWorkspace?>(null) }
    var error by remember(workspace) { mutableStateOf<String?>(null) }
    var busy by remember(workspace) { mutableStateOf(false) }
    var modelReady by remember(workspace) { mutableStateOf(false) }
    var confirmation by remember(workspace) { mutableStateOf<String?>(null) }
    var selected by remember(workspace) { mutableStateOf<MemoryEntry?>(null) }
    var draft by remember(workspace) { mutableStateOf("") }
    var legacy by remember(workspace) { mutableStateOf<List<Pair<String, String>>?>(null) }
    var legacyText by remember(workspace) { mutableStateOf<Pair<String, String>?>(null) }
    var evidenceText by remember(workspace) { mutableStateOf<com.cordiact.app.memory.MemoryEvidence?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(workspace, revision) {
        val snapshot = withContext(Dispatchers.IO) { memory.state(workspace) to memory.hasModel() }
        state = snapshot.first
        modelReady = snapshot.second
    }
    fun change(block: () -> Unit) {
        busy = true
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                confirmation = null
                selected = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "无法更新工作区记忆，请刷新后重试。"
            } finally {
                busy = false
            }
        }
    }
    val current = state ?: return
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    SettingsGroup {
        MemorySwitch("启用工作区记忆", current.enabled, !busy) {
            if (it) confirmation = "enable" else change { memory.enable(workspace, false) }
        }
        MemorySwitch("允许网页和 MCP 会话贡献记忆", current.allowExternal, current.enabled && !busy) {
            change { memory.allowExternal(workspace, it) }
        }
        SettingsRow("记忆模型", if (modelReady) "抽取与归纳使用所选模型" else "后台生成暂停 · 请选择可用模型",
            onClick = onModelSettings)
        SettingsRow("旧记忆归档", "查看旧版文件", enabled = !busy) {
            scope.launch { legacy = withContext(Dispatchers.IO) { runCatching { memory.legacyFiles(workspace) }.getOrDefault(emptyList()) } }
        }
    }
    if (current.enabled) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(enabled = !busy, onClick = { selected = null; draft = ""; confirmation = "remember" }) { Text("新增记忆") }
            TextButton(enabled = !busy, onClick = { confirmation = "clear" }) { Text("清空工作区记忆") }
        }
        for (entry in current.visibleEntries()) {
            SettingsGroup {
                Text(entry.text)
                for (source in entry.sources.sorted()) {
                    val evidence = current.publishedEvidence[source] ?: continue
                    TextButton(onClick = { evidenceText = evidence }, enabled = !busy) {
                        Text("来源 · ${evidence.title}")
                    }
                }
                Row {
                    TextButton(onClick = { selected = entry; draft = entry.text; confirmation = "correct" }, enabled = !busy) { Text("纠正") }
                    TextButton(onClick = { selected = entry; confirmation = "forget" }, enabled = !busy) { Text("忘记") }
                }
            }
        }
        if (current.skills.isNotEmpty()) Text("技能建议", style = MaterialTheme.typography.titleMedium)
        for (skill in current.skills) {
            SettingsRow(skill.name, if (skill.approved) "已启用，查看或撤回" else "待审核 · ${skill.sources.size} 个独立会话",
                enabled = !busy) { selected = skill; draft = skill.text; confirmation = "skill" }
        }
    }
    val action = confirmation
    if (action != null) {
        val entry = selected
        AlertDialog(
            onDismissRequest = { if (!busy) confirmation = null },
            title = { Text(when (action) {
                "enable" -> "启用工作区记忆"
                "clear" -> "清空工作区记忆"
                "forget" -> "忘记这条记忆"
                "skill" -> "审核技能 ${entry?.name.orEmpty()}"
                "correct" -> "纠正记忆"
                else -> "新增记忆"
            }) },
            text = {
                Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    when (action) {
                        "enable" -> Text("后台会把筛选并脱敏后的会话证据发给选定模型，用于抽取和归纳。请在模型角色中选定记忆抽取模型。")
                        "clear" -> Text("删除当前工作区的受管记忆和关联技能。原聊天和手写技能会保留。")
                        "forget" -> Text(forgetImpact(current, entry))
                        else -> {
                            if (action == "skill" && entry != null) Text("来源会话 · ${entry.sources.sorted().joinToString()}")
                            OutlinedTextField(draft, { draft = it }, modifier = Modifier.fillMaxWidth(), label = { Text("内容") })
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && (action !in setOf("remember", "correct", "skill") || draft.isNotBlank()), onClick = {
                    val text = draft
                    change {
                        when (action) {
                            "enable" -> memory.enable(workspace, true)
                            "clear" -> memory.clear(workspace)
                            "skill" -> memory.reviewSkill(workspace, requireNotNull(entry), text, true)
                            else -> memory.edit(workspace, action, entry?.id.orEmpty(), text, expected = entry)
                        }
                    }
                }) { Text(if (action == "skill") "批准并启用" else "确认") }
            },
            dismissButton = {
                if (action == "skill" && entry != null) TextButton(enabled = !busy, onClick = {
                    change { memory.reviewSkill(workspace, entry, "", false) }
                }) { Text(if (entry.approved) "撤回" else "拒绝") }
                TextButton(enabled = !busy, onClick = { confirmation = null }) { Text("取消") }
            },
        )
    }
    legacy?.let { files ->
        AlertDialog(
            onDismissRequest = { legacy = null },
            title = { Text("旧记忆归档") },
            text = {
                Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                    if (files.isEmpty()) Text("没有旧记忆文件")
                    files.forEach { item -> TextButton(onClick = { legacy = null; legacyText = item }) { Text(item.first) } }
                }
            },
            confirmButton = { TextButton(onClick = { legacy = null }) { Text("关闭") } },
        )
    }
    evidenceText?.takeIf { current.publishedEvidence[it.sessionId] == it }?.let { evidence ->
        AlertDialog(onDismissRequest = { evidenceText = null }, title = { Text(evidence.title) },
            text = {
                Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                    Text("来源会话 · ${evidence.sessionId}", style = MaterialTheme.typography.bodySmall)
                    Text(evidence.text)
                }
            },
            confirmButton = { TextButton(onClick = { evidenceText = null }) { Text("关闭") } },
        )
    }
    legacyText?.let { (path, text) ->
        AlertDialog(onDismissRequest = { legacyText = null }, title = { Text(path) },
            text = { Text(text, Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { legacyText = null }) { Text("关闭") } },
            dismissButton = { if (current.enabled) TextButton(onClick = {
                legacyText = null
                selected = null
                draft = text
                confirmation = "remember"
            }) { Text("保存为新记忆") } },
        )
    }
}

@Composable
internal fun MemorySessionDialog(memory: WorkspaceMemory, workspace: String, session: String, close: () -> Unit) {
    var settings by remember(workspace, session) { mutableStateOf<MemorySession?>(null) }
    var enabled by remember(workspace, session) { mutableStateOf(false) }
    var error by remember(workspace, session) { mutableStateOf(false) }
    var busy by remember(workspace, session) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(workspace, session) {
        val result = withContext(Dispatchers.IO) { memory.state(workspace).enabled to memory.controls(workspace, session) }
        enabled = result.first
        settings = result.second
    }
    fun save(read: Boolean, contribute: Boolean) {
        busy = true
        scope.launch {
            try {
                settings = withContext(Dispatchers.IO) {
                    memory.setControls(workspace, session, read, contribute)
                    memory.controls(workspace, session)
                }
                error = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = true
            } finally {
                busy = false
            }
        }
    }
    val current = settings
    AlertDialog(
        onDismissRequest = close,
        title = { Text("会话记忆") },
        text = {
            Column {
                if (current != null) {
                    MemorySwitch("读取工作区记忆", current.read, enabled && !busy) { save(it, current.contribute) }
                    MemorySwitch("允许此会话贡献记忆", current.contribute && !current.crossWorkspace, enabled && !busy && !current.crossWorkspace) { save(current.read, it) }
                    if (!enabled) Text("先在工作区设置中启用记忆。")
                    else if (current.crossWorkspace) Text("此会话读取过其他工作区的内容。")
                    else Text("关闭贡献会撤回此会话生成的记忆。")
                }
                if (error) Text("无法更新会话设置", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("完成") } },
    )
}

@Composable
internal fun MemoryProposalDialog(app: CordiActApplication, workspace: String, workspaceName: String, session: String) {
    val memory = app.workspaceMemory
    val revision by memory.updates.collectAsStateWithLifecycle()
    val proposalState by androidx.compose.runtime.produceState<Pair<com.cordiact.app.memory.MemoryProposal, MemoryWorkspace>?>(null, workspace, session, revision) {
        value = withContext(Dispatchers.IO) {
            memory.proposals(workspace, session).firstOrNull()?.let { it to memory.state(workspace) }
        }
    }
    val (proposal, state) = proposalState ?: return
    if (!state.enabled) return
    val scope = rememberCoroutineScope()
    var busy by remember(proposal.id) { mutableStateOf(false) }
    var error by remember(proposal.id) { mutableStateOf(false) }
    fun resolve(accept: Boolean) {
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { memory.resolveProposal(workspace, session, proposal.id, accept) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = true
            } finally {
                busy = false
            }
        }
    }
    val target = state.visibleEntries().firstOrNull { it.id == proposal.target }
    AlertDialog(
        onDismissRequest = { if (!busy) resolve(false) },
        title = { Text(when (proposal.action) { "forget" -> "确认忘记"; "correct" -> "确认纠正"; else -> "确认记住" }) },
        text = {
            Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                Text(workspaceName, style = MaterialTheme.typography.titleSmall)
                target?.let { Text(it.text) }
                if (proposal.action == "forget") Text(forgetImpact(state, target)) else Text(proposal.text)
                if (error) Text("无法保存此变更", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(enabled = !busy && (proposal.action == "remember" || target != null),
            onClick = { resolve(true) }) { Text("确认") } },
        dismissButton = { TextButton(enabled = !busy, onClick = { resolve(false) }) { Text("取消") } },
    )
}

private fun forgetImpact(state: MemoryWorkspace, entry: MemoryEntry?): String {
    if (entry == null) return "条目已变更，请重新选择。"
    val sources = entry.sources + entry.correctionSources + state.entries.firstOrNull { it.id == entry.correctionFor }?.sources.orEmpty()
    if (sources.isEmpty()) return "删除这条记忆。"
    val others = state.visibleEntries().count { it.id != entry.id && it.sources.any(sources::contains) }
    val skills = state.skills.count { it.sources.any(sources::contains) }
    return "以下会话会停止贡献记忆：${sources.sorted().joinToString()}。同时撤回 $others 条相关记忆和 $skills 个技能。"
}

@Composable
private fun MemorySwitch(title: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Switch(checked = checked, enabled = enabled, onCheckedChange = change)
    }
}
