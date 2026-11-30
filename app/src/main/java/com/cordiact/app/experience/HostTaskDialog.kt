package com.cordiact.app.experience

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.cordiact.app.conversation.HostTaskBinding
import com.cordiact.core.development.HostTaskDiff
import com.cordiact.core.development.HostTaskOperation
import com.cordiact.core.development.HostTaskStatus
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

@Composable
internal fun HostTaskDialog(
    read: () -> HostTaskBinding?,
    bind: (String) -> HostTaskBinding,
    disconnect: () -> Unit,
    readStatus: (HostTaskBinding) -> HostTaskStatus,
    readDiff: (HostTaskBinding) -> HostTaskDiff,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val dismiss by rememberUpdatedState(onDismiss)
    var binding by remember { mutableStateOf<HostTaskBinding?>(null) }
    var status by remember { mutableStateOf<HostTaskStatus?>(null) }
    var diff by remember { mutableStateOf<HostTaskDiff?>(null) }
    var grant by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var expired by remember { mutableStateOf(false) }
    var detailOperationId by remember { mutableStateOf<String?>(null) }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) dismiss()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    fun launchRequest(failureMessage: String, request: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                request()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = failureMessage
            } finally {
                busy = false
            }
        }
    }

    suspend fun loadStatus(current: HostTaskBinding?) {
        binding = current
        loaded = true
        expired = current != null && System.currentTimeMillis() >= current.expiresAtMillis
        status = current?.takeUnless { expired }?.let { runInterruptible(Dispatchers.IO) { readStatus(it) } }
    }

    fun refresh() {
        launchRequest("无法读取宿主任务状态。请确认宿主在线且观察授权仍有效。") {
            status = null
            diff = null
            detailOperationId = null
            loadStatus(runInterruptible(Dispatchers.IO) { read() })
        }
    }

    fun connect() {
        val submitted = grant.trim().takeIf { loaded && !busy && it.isNotEmpty() } ?: return
        grant = ""
        launchRequest("无法连接宿主任务。请核对观察授权并确认宿主在线。") {
            loadStatus(runInterruptible(Dispatchers.IO) { bind(submitted) })
        }
    }

    fun unbind() {
        launchRequest("无法解除本会话的宿主任务绑定。请刷新后重试。") {
            runInterruptible(Dispatchers.IO) { disconnect() }
            binding = null
            loaded = true
            expired = false
            status = null
            diff = null
            detailOperationId = null
        }
    }

    fun loadDiff(current: HostTaskBinding) {
        launchRequest("无法读取宿主差异。请刷新任务状态并确认差异读取权限。") {
            diff = null
            diff = runInterruptible(Dispatchers.IO) { readDiff(current) }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    val current = binding
    LaunchedEffect(current) {
        if (current == null) return@LaunchedEffect
        delay((current.expiresAtMillis - System.currentTimeMillis()).coerceAtLeast(0))
        expired = true
        status = null
        diff = null
        detailOperationId = null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("宿主任务") },
        text = {
            Column(
                Modifier.heightIn(max = 490.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                when {
                    current != null -> {
                        val expiry = remember(current.expiresAtMillis) {
                            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                .format(Date(current.expiresAtMillis))
                        }
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("项目 ${displayText(current.projectId)} · 任务 ${displayText(current.runId)}")
                                Text("宿主 ${current.host}:${current.port}")
                                Text("基线 ${current.baseline}", style = MaterialTheme.typography.bodySmall)
                                Text("授权有效至 $expiry", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        status?.let { snapshot ->
                            Text(taskState(snapshot.state), style = MaterialTheme.typography.titleSmall)
                            snapshot.active?.let { active ->
                                val identifier = active.operationId?.let { " · ${displayText(it)}" }.orEmpty()
                                Text("正在${operationKind(active.kind)}$identifier", style = MaterialTheme.typography.bodySmall)
                            }
                            if (snapshot.operations.isEmpty()) Text("尚无操作记录。")
                            for (operation in snapshot.operations.asReversed()) {
                                val expanded = detailOperationId == operation.id
                                TextButton(
                                    onClick = { detailOperationId = operation.id.takeUnless { expanded } },
                                    enabled = !busy,
                                ) {
                                    Text("${operationKind(operation.kind)} · ${displayText(operation.id)} · ${taskState(operation.state)}")
                                }
                                if (expanded) HostTaskOperationDetails(operation)
                            }
                        }
                        if (expired) Text("观察授权已过期。请解除绑定后使用新的授权。")
                        if (current.allowDiff && !expired) {
                            Text("在会话中输入 /review --host，可审查当前宿主差异。", style = MaterialTheme.typography.bodySmall)
                            TextButton(enabled = !busy, onClick = { loadDiff(current) }) { Text("读取差异") }
                            diff?.let { snapshot ->
                                if (snapshot.patch.isEmpty()) Text("任务目录暂无差异。")
                                else {
                                    SelectionContainer {
                                        Text("差异 SHA-256\n${snapshot.revision}", style = MaterialTheme.typography.bodySmall)
                                    }
                                    val copyable = remember(snapshot) { snapshot.patch.encodeToByteArray().size <= CLIPBOARD_LIMIT_BYTES }
                                    if (copyable) TextButton(enabled = !busy, onClick = {
                                        if (System.currentTimeMillis() >= current.expiresAtMillis) {
                                            diff = null
                                            error = "观察授权已过期。请使用新的授权。"
                                        } else {
                                            clipboard.setText(AnnotatedString(snapshot.patch))
                                        }
                                    }) { Text("复制差异") }
                                    else Text("差异较大，请在宿主上导出。", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        TextButton(enabled = !busy, onClick = ::unbind) { Text("解除绑定") }
                    }
                    loaded -> {
                        Text("粘贴宿主提供的观察授权，在当前会话查看任务状态和回执。")
                        OutlinedTextField(
                            value = grant,
                            onValueChange = { value ->
                                if (value.length <= GRANT_INPUT_LIMIT) {
                                    grant = value
                                    error = null
                                } else {
                                    grant = ""
                                    error = "观察授权内容过长。"
                                }
                            },
                            label = { Text("观察授权") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            enabled = !busy,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    busy -> Text("正在读取任务绑定…")
                    error != null -> TextButton(onClick = ::unbind) { Text("清除保存的绑定") }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (current != null || !loaded) {
                TextButton(enabled = !busy, onClick = ::refresh) { Text("刷新") }
            } else {
                TextButton(enabled = !busy && grant.isNotBlank(), onClick = ::connect) { Text("连接") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("返回") } },
    )
}

@Composable
private fun HostTaskOperationDetails(operation: HostTaskOperation) {
    val metadata = buildList<String> {
        operation.preset?.let { add("验证预设 ${displayText(it)}") }
        operation.exitCode?.let { add("退出码 $it") }
        operation.signal?.let { add("信号 ${displayText(it)}") }
        operation.durationMs?.let { add("耗时 $it 毫秒") }
        operation.revision?.let { add("操作差异 SHA-256 ${displayText(it)}") }
        operation.observedAfterRevision?.let { add("验证后差异 SHA-256 ${displayText(it)}") }
        if (operation.truncated == true) add("宿主日志已截断")
        if (operation.requiresReconciliation) add("等待宿主核对结果")
    }
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            metadata.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            operation.files.forEach { file ->
                Text("${displayText(file.path)} · ${taskState(file.state)}", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun taskState(state: String): String = when (state) {
    "CREATING" -> "正在创建任务目录"
    "READY" -> "任务目录已就绪"
    "PREPARED" -> "待批准"
    "RUNNING" -> "正在执行"
    "NOT_RUN" -> "尚未验证"
    "PASSED" -> "验证通过"
    "APPLIED" -> "已写入"
    "UNCHANGED" -> "未写入"
    "PARTIAL" -> "部分写入"
    "TIMEOUT" -> "验证超时"
    "STALE" -> "版本已变化"
    "FAILED" -> "失败"
    "UNKNOWN" -> "结果未确认"
    else -> "未知状态"
}

private fun operationKind(kind: String): String = when (kind) {
    "create", "recover-create" -> "准备任务目录"
    "patch", "prepare", "apply" -> "处理补丁"
    "verify", "verification" -> "验证"
    "plan-verification" -> "准备验证"
    "reconcile" -> "核对回执"
    "diff" -> "读取差异"
    else -> "处理任务"
}

private fun displayText(text: String): String = text.map { character ->
    if (character.isISOControl() || Character.getType(character) == Character.FORMAT.toInt()) '\uFFFD' else character
}.joinToString("")

private const val GRANT_INPUT_LIMIT = 4_096
private const val CLIPBOARD_LIMIT_BYTES = 256 * 1024
