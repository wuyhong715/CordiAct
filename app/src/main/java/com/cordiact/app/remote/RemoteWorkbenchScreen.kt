package com.cordiact.app.remote

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cordiact.core.remote.*

private val RemoteBackendKind.label: String
    get() = when (this) {
        RemoteBackendKind.CODEX -> "Codex CLI"
        RemoteBackendKind.DEEPSEEK_HARNESS -> "DeepSeek Harness"
    }

@Composable
internal fun RemoteWorkbenchScreen(workspace: String, initialKind: RemoteBackendKind, onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { RemoteConnectionStore(context) }
    val scope = rememberCoroutineScope()
    val connectors = (context as com.cordiact.app.CordiActApplication).remoteConnectors
    val connectorRevision by connectors.revision.collectAsStateWithLifecycle()
    val available = remember(workspace, connectorRevision) { connectors.available(workspace) }
    val model = remember(workspace, store, connectors) {
        RemoteWorkbenchModel(scope, store) { endpoint -> connectors.open(workspace, endpoint) }
    }
    DisposableEffect(model) { onDispose { model.close() } }
    val state by model.state.collectAsStateWithLifecycle()
    var kind by rememberSaveable(workspace, initialKind) { mutableStateOf(initialKind) }
    LaunchedEffect(available, kind) {
        if (available.none { it.kind == kind }) {
            model.disconnect()
            onBack()
        }
    }
    var url by remember(workspace, kind) { mutableStateOf(store.lastUrl(workspace, kind)) }
    var token by remember(workspace, kind, url) { mutableStateOf("") }
    var answers by rememberSaveable(workspace, kind) { mutableStateOf(true) }
    var tunnel by rememberSaveable(workspace, kind) { mutableStateOf(false) }
    var directory by rememberSaveable(workspace, kind, url) { mutableStateOf("") }
    var configuring by remember { mutableStateOf(true) }
    var addressError by remember(workspace, kind, url) { mutableStateOf<String?>(null) }
    val session = state.session
    fun back() {
        if (session != null && state.connected && !configuring && !state.busy) model.showList() else onBack()
    }
    BackHandler { back() }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = ::back) { Text("返回") }
                Column(Modifier.weight(1f)) {
                    Text(session?.title?.takeIf { state.connected && !configuring } ?: "远端会话", style = MaterialTheme.typography.titleMedium)
                    if (state.connected && !configuring) Text("${kind.label} · ${session?.directory ?: url}", style = MaterialTheme.typography.labelMedium, maxLines = 2)
                }
                if (!configuring && !state.busy) TextButton(onClick = { model.disconnect(); configuring = true }) { Text("连接设置") }
            }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.message?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 4.dp)) }
            if (configuring || !state.connected) {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        available.forEach { connector ->
                            val item = connector.kind
                            FilterChip(selected = item == kind, onClick = { kind = item }, enabled = !state.busy, label = { Text(item.label) })
                        }
                    }
                    OutlinedTextField(url, { url = it }, label = { Text("宿主地址") }, singleLine = true,
                        enabled = !state.busy, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(token, { token = it }, label = { Text("连接令牌") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), enabled = !state.busy,
                        supportingText = { Text("留空使用此地址已保存的凭据") }, modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(tunnel, { tunnel = it }, enabled = !state.busy)
                        Text("通过已建立的本机 SSH 隧道连接")
                    }
                    if (kind == RemoteBackendKind.DEEPSEEK_HARNESS) Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(answers, { answers = it }, enabled = !state.busy)
                        Text("用此设备回答宿主审批和问题")
                    }
                    Button(enabled = url.isNotBlank() && !state.busy, onClick = {
                        val entered = try {
                            parseRemoteAddress(workspace, kind, url.trim())
                        } catch (invalid: IllegalArgumentException) {
                            addressError = invalid.message ?: "宿主地址无效"
                            return@Button
                        }
                        configuring = false
                        addressError = null
                        model.connect(entered.first, token.trim().ifEmpty { entered.second }, answers, tunnel)
                        url = entered.first.url
                        token = ""
                    }) { Text("连接") }
                    addressError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            } else if (session == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(directory, { directory = it }, label = { Text("宿主项目目录") },
                        singleLine = true, modifier = Modifier.weight(1f))
                    TextButton(onClick = { model.create(directory.trim().ifEmpty { null }) }, enabled = !state.busy) { Text("新建会话") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("宿主会话", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    TextButton(onClick = model::refresh, enabled = !state.busy) { Text("刷新") }
                }
                if (state.sessions.isEmpty()) Text("此宿主暂无会话")
                LazyColumn(Modifier.weight(1f)) {
                    items(state.sessions, key = { it.id }) { item ->
                        TextButton(onClick = { model.open(item.id) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(item.title.ifBlank { item.id })
                                item.directory?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            }
                        }
                    }
                }
            } else {
                val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
                LaunchedEffect(session.id, session.transcript.lastOrNull()?.id) {
                    if (session.transcript.isNotEmpty() && (!scroll.canScrollForward || scroll.firstVisibleItemIndex == 0)) {
                        scroll.scrollToItem(session.transcript.lastIndex)
                    }
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(session.transcript, key = { it.id }) { item ->
                        Column {
                            Text(when (item.kind) {
                                RemoteItemKind.USER -> "我"
                                RemoteItemKind.ASSISTANT -> kind.label
                                RemoteItemKind.TOOL -> "工具"
                                RemoteItemKind.DIFF -> "差异"
                                RemoteItemKind.STATUS -> "状态"
                            }, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            SelectionContainer { Text(item.text) }
                        }
                    }
                }
                state.prompts.firstOrNull()?.let { prompt -> key(prompt.id) {
                    RemoteInteractionCard(prompt, state.busy) { model.answer(prompt, it) }
                } }
                if (state.uncertain) TextButton(enabled = !state.busy, onClick = { model.open(session.id) }) { Text("发送结果待核实 · 读取宿主记录") }
                OutlinedTextField(state.draft, model::edit, label = { Text("发送到 ${kind.label}") },
                    enabled = !state.busy, maxLines = 4, modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (session.active) TextButton(enabled = !state.busy, onClick = model::interrupt) { Text("中断回合") }
                    if (state.uncertain) TextButton(enabled = !state.busy && state.historyChecked, onClick = model::acknowledgeUncertain) { Text("已核对，保留草稿") }
                    Button(enabled = !state.busy && !state.uncertain && state.draft.isNotBlank(), onClick = model::send) { Text("发送") }
                }
            }
        }
    }
}

private fun parseRemoteAddress(workspace: String, kind: RemoteBackendKind, value: String): Pair<RemoteAddress, String?> {
    val normalized = when {
        value.startsWith("wss://") -> "https://" + value.removePrefix("wss://")
        value.startsWith("ws://") -> "http://" + value.removePrefix("ws://")
        else -> value
    }
    val parsed = Uri.parse(normalized)
    require(parsed.isHierarchical && parsed.host != null && parsed.userInfo == null && parsed.fragment == null) { "宿主地址无效" }
    require(parsed.queryParameterNames.all { it == "token" }) { "宿主地址只能包含 token 参数" }
    val tokens = parsed.getQueryParameters("token")
    require(tokens.size <= 1) { "宿主地址只能包含一个 token" }
    val embedded = tokens.firstOrNull()
    val clean = parsed.buildUpon().clearQuery().build().toString()
    return RemoteAddress(workspace, kind, clean) to embedded
}

@Composable
private fun RemoteInteractionCard(prompt: RemoteInteraction, busy: Boolean, reply: (RemoteReply) -> Unit) {
    val fields = remember(prompt.id) { mutableStateMapOf<String, String>() }
    Card(Modifier.fillMaxWidth().heightIn(max = 240.dp)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
            Text(prompt.title, style = MaterialTheme.typography.titleSmall)
            SelectionContainer { Text(prompt.details) }
            if (prompt.questions.isEmpty()) {
                Row {
                    TextButton(enabled = !busy, onClick = { reply(RemoteReply.Approval(false)) }) { Text("拒绝") }
                    if (prompt.canApprove) TextButton(enabled = !busy, onClick = { reply(RemoteReply.Approval(true)) }) { Text("批准一次") }
                }
            } else {
                for (question in prompt.questions) {
                    Text(question.text)
                    for (option in question.options) {
                        FilterChip(selected = fields[question.id] == option, onClick = { fields[question.id] = option }, label = { Text(option) })
                    }
                    OutlinedTextField(fields[question.id].orEmpty(), { fields[question.id] = it }, label = { Text("回答") })
                }
                TextButton(enabled = !busy && prompt.questions.all { !fields[it.id].isNullOrBlank() }, onClick = {
                    reply(RemoteReply.Answers(fields.mapValues { listOf(it.value) }))
                }) { Text("提交回答") }
            }
        }
    }
}
