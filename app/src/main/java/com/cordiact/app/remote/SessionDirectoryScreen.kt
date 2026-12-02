package com.cordiact.app.remote

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.cordiact.core.conversation.ConversationSession
import com.cordiact.core.remote.RemoteBackendKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable
internal fun SessionDirectoryScreen(
    workspace: String,
    local: List<ConversationSession>,
    connectors: List<RemoteConnector>,
    directory: RemoteDirectory,
    localDirectory: (String) -> String?,
    onLocal: (String) -> Unit,
    onRemote: (RemoteTarget) -> Unit,
    onConnect: (RemoteBackendKind) -> Unit,
    onNew: () -> Unit,
    onBack: () -> Unit,
) {
    var query by rememberSaveable(workspace) { mutableStateOf("") }
    var filter by rememberSaveable(workspace) { mutableStateOf("all") }
    var filtersOpen by remember { mutableStateOf(false) }
    var connectionsOpen by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var snapshot by remember(workspace, connectors) { mutableStateOf<RemoteDirectorySnapshot?>(null) }
    LaunchedEffect(workspace, revision, connectors) {
        loading = true
        snapshot = withContext(Dispatchers.IO) { directory.list(workspace) }
        loading = false
    }
    val localDirectories by produceState<Map<String, String?>>(emptyMap(), workspace, local) {
        value = withContext(Dispatchers.IO) {
            local.filter { it.archivedAtMillis == null }.associate { session ->
                session.id to runCatching { localDirectory(session.id) }.getOrNull()
            }
        }
    }
    val available = connectors.map { it.kind }.toSet()
    BackHandler(onBack = onBack)
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("返回") }
                Text("工作区会话", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = { revision++ }, enabled = !loading) { Text("刷新") }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            OutlinedTextField(query, { query = it }, label = { Text("搜索会话标题或项目目录") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    TextButton(onClick = { filtersOpen = true }) {
                        Text(when (filter) {
                            "local" -> "Cordi"
                            "all" -> "全部后端"
                            else -> available.firstOrNull { it.name == filter }?.title ?: "全部后端"
                        })
                    }
                    DropdownMenu(filtersOpen, { filtersOpen = false }) {
                        val options = listOf("all" to "全部后端", "local" to "Cordi") + available.map { it.name to it.title }
                        for ((key, label) in options) DropdownMenuItem(
                            text = { Text(label) }, onClick = { filter = key; filtersOpen = false },
                        )
                    }
                }
                if (connectors.isNotEmpty()) Box {
                    TextButton(onClick = { connectionsOpen = true }) { Text("连接宿主") }
                    DropdownMenu(connectionsOpen, { connectionsOpen = false }) {
                        for (connector in connectors) DropdownMenuItem(
                            text = { Text(connector.title) }, onClick = { connectionsOpen = false; onConnect(connector.kind) },
                        )
                    }
                }
                TextButton(onClick = onNew) { Text("新建 Cordi 会话") }
            }
            snapshot?.let { value ->
                Text("远端列表更新时间 ${DateFormat.getTimeInstance().format(Date(value.refreshedAt))}",
                    style = MaterialTheme.typography.labelSmall)
                for (address in value.failedHosts) {
                    Text("连接失败 · ${address.kind.title} · ${address.url}", style = MaterialTheme.typography.labelSmall)
                }
            }
            val shownLocal = if (filter == "all" || filter == "local") local.filter {
                it.archivedAtMillis == null && listOfNotNull(it.title, localDirectories[it.id]).any { label ->
                    label.contains(query.trim(), ignoreCase = true)
                }
            } else emptyList()
            val shownRemote = snapshot?.rows.orEmpty().filter { row ->
                row.target.address.kind in available && (filter == "all" || filter == row.target.address.kind.name) &&
                    listOfNotNull(row.target.title, row.target.directory).any { it.contains(query.trim(), ignoreCase = true) }
            }
            LazyColumn(Modifier.weight(1f)) {
                items(shownLocal, key = { "local:" + it.id }) { session ->
                    TextButton(onClick = { onLocal(session.id) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(session.title.orEmpty().ifBlank { "新会话" })
                            Text("Cordi · 手机工作区", style = MaterialTheme.typography.bodySmall)
                            localDirectories[session.id]?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
                items(shownRemote, key = { it.target.key }) { row ->
                    val target = row.target
                    TextButton(onClick = { onRemote(target) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(target.title.ifBlank { target.id })
                            Text("${target.address.kind.title} · ${target.address.url}", style = MaterialTheme.typography.bodySmall)
                            target.directory?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            if (row.session.active) Text("运行中", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                if (!loading && shownLocal.isEmpty() && shownRemote.isEmpty()) item { Text("没有匹配的会话") }
            }
        }
    }
}
