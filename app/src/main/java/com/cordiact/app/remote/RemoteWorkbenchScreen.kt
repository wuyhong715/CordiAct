package com.cordiact.app.remote

import androidx.activity.compose.BackHandler
import android.net.Uri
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
import com.cordiact.core.composer.WorkbenchCommand
import com.cordiact.app.experience.composer.CompletionEditor

@Composable
internal fun RemoteWorkbenchScreen(
    workspace: String,
    initialKind: RemoteBackendKind,
    target: RemoteTarget? = null,
    proposal: CordiRemoteDraft? = null,
    onConsumed: (CordiRemoteDraft) -> Unit = {},
    onBack: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { RemoteConnectionStore(context) }
    val scope = rememberCoroutineScope()
    val app = context as com.cordiact.app.CordiActApplication
    val connectors = app.remoteConnectors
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
    var url by remember(workspace, kind) { mutableStateOf(target?.address?.url ?: store.lastUrl(workspace, kind)) }
    var token by remember(workspace, kind, url) { mutableStateOf("") }
    var answers by rememberSaveable(workspace, kind) { mutableStateOf(target?.address?.let(store::answers) ?: true) }
    var tunnel by rememberSaveable(workspace, kind) { mutableStateOf(target?.address?.let(store::tunnel) ?: false) }
    var directory by rememberSaveable(workspace, kind, url) { mutableStateOf("") }
    var configuring by remember { mutableStateOf(target == null) }
    var confirmation by remember(proposal?.id) { mutableStateOf(proposal != null) }
    var proposedText by rememberSaveable(proposal?.id) { mutableStateOf(proposal?.text.orEmpty()) }
    LaunchedEffect(target) {
        if (target != null && available.any { it.kind == initialKind }) {
            model.connect(target.address, null, answers, tunnel, target.id)
        }
    }
    val session = state.session
    fun back() {
        if (session != null && state.connected && !configuring && !state.busy) model.showList() else onBack()
    }
    BackHandler { back() }
    proposal?.takeIf { confirmation && state.connected && session?.id == it.target.id && kind == it.target.address.kind &&
        url == it.target.address.url && session.directory == it.target.directory }?.let { draft ->
        AlertDialog(onDismissRequest = { confirmation = false }, title = { Text("核对 Cordi 的代发消息") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    Text(draft.target.address.kind.title)
                    Text(draft.target.address.url)
                    draft.target.directory?.let { Text(it) }
                    Text(draft.target.title)
                    Text(draft.target.id, style = MaterialTheme.typography.bodySmall)
                    if (state.uncertain) Text("请先核对该会话的发送结果")
                    else if (state.draft.isNotBlank()) Text("请先处理该会话的已有草稿")
                    OutlinedTextField(proposedText, { proposedText = it }, label = { Text("发送正文") })
                }
            },
            confirmButton = {
                TextButton(enabled = !state.busy && !state.uncertain && session?.writable == true &&
                    state.draft.isBlank() && proposedText.isNotBlank() && WorkbenchCommand.parse(proposedText) == null,
                    onClick = {
                        model.sendConfirmed(draft.target, proposedText, settled = {
                            draft.goalTurn?.let { goal ->
                                val target = draft.target
                                runCatching {
                                    app.goalStore.recordActivity(goal, target.key,
                                        "已确认发送 · ${target.address.kind.title} · ${target.key.takeLast(8)}")
                                }.onFailure { android.util.Log.e("CordiGoal", "Could not record remote send", it) }
                            }
                        }) { confirmation = false; onConsumed(draft) }
                    }) {
                    Text("确认发送")
                }
            },
            dismissButton = { TextButton(onClick = { confirmation = false }) { Text("取消") } })
    }
    state.detail?.let { detail ->
        AlertDialog(onDismissRequest = model::dismissDetail, title = { Text("会话信息") },
            text = { SelectionContainer { Text(detail, Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) } },
            confirmButton = { TextButton(onClick = model::dismissDetail) { Text("关闭") } })
    }
    state.models?.let { models ->
        AlertDialog(onDismissRequest = model::dismissDetail, title = { Text("选择宿主模型") },
            text = { Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                for (choice in models) TextButton(onClick = { model.chooseModel(choice) }, enabled = !state.busy) { Text(choice.title) }
            } }, confirmButton = { TextButton(onClick = model::dismissDetail) { Text("取消") } })
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = ::back) { Text("返回") }
                Column(Modifier.weight(1f)) {
                    Text(session?.title?.takeIf { state.connected && !configuring } ?: "远端会话", style = MaterialTheme.typography.titleMedium)
                    if (state.connected && !configuring) Text("${kind.title} · $url", style = MaterialTheme.typography.labelMedium, maxLines = 2)
                    session?.directory?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                    if (session != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            val label = when {
                                session.active -> "回合运行中"
                                !session.writable -> "只读历史"
                                else -> "空闲"
                            }
                            AssistChip(
                                onClick = {},
                                enabled = false,
                                label = { Text(label) },
                                leadingIcon = { Text("●", style = MaterialTheme.typography.labelSmall) },
                                modifier = Modifier.height(26.dp),
                            )
                            session.pendingInteractions?.takeIf { it > 0 }?.let { pending ->
                                Text("待处理 $pending", style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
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
                            FilterChip(selected = item == kind, onClick = { kind = item }, enabled = !state.busy, label = { Text(item.title) })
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(answers, { answers = it }, enabled = !state.busy)
                        Text("用此设备回答宿主审批和问题")
                    }
                    Button(enabled = url.isNotBlank() && !state.busy, onClick = {
                        configuring = false
                        val entered = parseRemoteAddress(workspace, kind, url.trim())
                        model.connect(entered.first, token.trim().ifEmpty { entered.second }, answers, tunnel, target?.takeIf { it.address == entered.first }?.id)
                        token = ""
                    }) { Text("连接") }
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
                if (state.sessions.isEmpty()) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("此宿主暂无会话", style = MaterialTheme.typography.titleSmall)
                        Text("输入项目目录后新建一个远端会话，或返回工作区会话选择器。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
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
                                RemoteItemKind.ASSISTANT -> kind.title
                                RemoteItemKind.TOOL -> "工具"
                                RemoteItemKind.DIFF -> "差异"
                                RemoteItemKind.STATUS -> "状态"
                            }, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            SelectionContainer { Text(item.text) }
                        }
                    }
                }
                state.prompts.firstOrNull()?.let { prompt -> key(prompt.id) {
                    RemoteInteractionCard(prompt, state.busy || state.awaitingAnswerCheck) { model.answer(prompt, it) }
                } }
                if (state.uncertain) TextButton(enabled = !state.busy, onClick = { model.open(session.id) }) { Text("发送结果待核实 · 读取宿主记录") }
                if (state.awaitingAnswerCheck) TextButton(enabled = !state.busy, onClick = {
                    model.connect(RemoteAddress(workspace, kind, url), null, answers, tunnel, session.id)
                }) { Text("审批结果待核实 · 重新连接") }
                CompletionEditor(null, session.id, workspace, state.draft, !state.busy && !state.uncertain, model::edit, model::send,
                    maxLines = 4, workbenchCommands = model.availableCommands(state))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (WorkbenchCommand.FORK in model.availableCommands(state)) {
                        TextButton(enabled = !state.busy, onClick = model::fork) { Text("创建分支") }
                    }
                    if (session.active && session.writable) TextButton(enabled = !state.busy, onClick = model::interrupt) { Text("中断回合") }
                    if (state.uncertain) TextButton(enabled = !state.busy && state.historyChecked, onClick = model::acknowledgeUncertain) { Text("已核对，保留草稿") }
                    Button(enabled = !state.busy && !state.uncertain && state.draft.isNotBlank() &&
                        (WorkbenchCommand.parse(state.draft) != null || session.writable), onClick = model::send) { Text("发送") }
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
    require(parsed.host != null && parsed.userInfo == null && parsed.fragment == null) { "宿主地址无效" }
    require(parsed.queryParameterNames.all { it == "token" }) { "宿主地址只能包含 token 参数" }
    require(parsed.getQueryParameters("token").size <= 1) { "宿主地址只能包含一个 token" }
    val embedded = parsed.getQueryParameter("token")
    val clean = parsed.buildUpon().clearQuery().build().toString()
    return RemoteAddress(workspace, kind, clean) to embedded
}

@Composable
private fun RemoteInteractionCard(prompt: RemoteInteraction, busy: Boolean, reply: (RemoteReply) -> Unit) {
    val fields = remember(prompt.id) { mutableStateMapOf<String, String>() }
    val selections = remember(prompt.id) { mutableStateMapOf<String, List<String>>() }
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
                        val selected = selections[question.id].orEmpty()
                        FilterChip(selected = if (question.multiple) option in selected else fields[question.id] == option,
                            enabled = !busy,
                            onClick = {
                                if (!question.multiple) fields[question.id] = option
                                else selections[question.id] = if (option in selected) selected - option else selected + option
                            }, label = { Text(option) })
                    }
                    OutlinedTextField(fields[question.id].orEmpty(), { fields[question.id] = it }, label = { Text("回答") })
                }
                val answers = prompt.questions.associate { question ->
                    question.id to (selections[question.id].orEmpty() + listOfNotNull(fields[question.id]?.trim()?.takeIf(String::isNotBlank))).distinct()
                }
                TextButton(enabled = !busy && answers.values.all { it.isNotEmpty() }, onClick = {
                    reply(RemoteReply.Answers(answers))
                }) { Text("提交回答") }
            }
        }
    }
}
