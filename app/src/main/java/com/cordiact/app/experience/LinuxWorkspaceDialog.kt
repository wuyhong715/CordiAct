package com.cordiact.app.experience

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.webkit.WebViewFeature
import com.cordiact.app.CordiActApplication
import com.cordiact.app.linux.LinuxTerminalSession
import com.cordiact.app.settings.CapabilitySettingsStore
import com.cordiact.core.linux.LinuxNetworkPolicy
import com.cordiact.core.linux.LinuxPtyExit
import com.cordiact.core.linux.LinuxPtySpec
import com.cordiact.core.linux.LinuxRootfsManifest
import com.cordiact.core.linux.LinuxWorkspace
import com.cordiact.core.linux.LinuxWorkspaceProfile
import com.cordiact.core.linux.LinuxWorkspaceState
import com.cordiact.interaction.InteractionContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private data class LinuxWorkspaceDetails(
    val workspace: LinuxWorkspace?,
    val image: LinuxRootfsManifest?,
    val launcherAvailable: Boolean,
    val allowed: Boolean,
    val ready: Boolean,
)

@Composable
internal fun LinuxWorkspaceDialog(
    app: CordiActApplication,
    owner: InteractionContext,
    workspaceName: String,
    onDismiss: () -> Unit,
) {
    val runtime = app.linuxPlugin.runtime
    val catalog = app.linuxWorkspaceCatalog
    val capability = remember(app) { CapabilitySettingsStore(app) }
    val allowed = remember(app, owner) {
        { app.isOpenPluginSession(owner) && capability.enabled(owner.workspaceId, "linux") }
    }
    val scope = rememberCoroutineScope()
    var details by remember(owner) { mutableStateOf<LinuxWorkspaceDetails?>(null) }
    var revision by remember(owner) { mutableIntStateOf(0) }
    var shell by remember(owner) { mutableStateOf<LinuxWorkspace?>(null) }
    var busy by remember(owner) { mutableStateOf(false) }
    var confirmNetwork by remember(owner) { mutableStateOf(false) }
    var message by remember(owner) { mutableStateOf<String?>(null) }
    val supportsTerminal = remember { WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) }

    LaunchedEffect(owner, revision) {
        try {
            details = withContext(Dispatchers.IO) {
                val workspace = catalog.get(owner.workspaceId)
                val manifests = runtime.availableManifests()
                LinuxWorkspaceDetails(
                    workspace, manifests.firstOrNull { it == workspace?.profile?.rootfs } ?: manifests.firstOrNull(),
                    runtime.status().launcherAvailable, allowed(), workspace?.let(runtime::canExecute) == true,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            message = "无法读取 Linux 工作区。"
        }
    }

    fun install(image: LinuxRootfsManifest, network: LinuxNetworkPolicy) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                runInterruptible(Dispatchers.IO) {
                    check(allowed()) { "当前会话没有 Linux 工作区权限。" }
                    val profile = LinuxWorkspaceProfile(owner.workspaceId, runtime.kind, image, network)
                    catalog.install(profile) {
                        runtime.install(profile, image).also { check(allowed()) { "Linux 工作区权限已变更。" } }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = "无法配置 Linux 工作区。请检查可用存储和正在运行的任务后重试。"
            } finally {
                busy = false
                revision++
            }
        }
    }

    val active = shell
    if (active != null) {
        LinuxShellDialog(
            workspaceName = workspaceName,
            workspace = active,
            open = { size ->
                LinuxTerminalSession.open(
                    runtime, catalog, app.conversationCatalog.jobRegistry, active, owner.sessionId,
                    LinuxPtySpec(
                        argv = listOf("/usr/bin/bash", "--noprofile", "--norc", "-i"),
                        columns = size.columns,
                        rows = size.rows,
                        network = active.profile.network,
                    ),
                    canStart = allowed,
                )
            },
            stillAllowed = allowed,
            onDismiss = { shell = null; revision++ },
        )
        return
    }

    val current = details
    val workspace = current?.workspace
    val image = current?.image
    val locked = workspace?.state in setOf(
        LinuxWorkspaceState.INSTALLING, LinuxWorkspaceState.STARTING, LinuxWorkspaceState.RUNNING, LinuxWorkspaceState.STOPPING,
    )
    val configurable = !busy && !locked && current?.allowed == true && current.launcherAvailable && image != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Linux 工作区") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(workspaceName, style = MaterialTheme.typography.titleSmall)
                image?.let {
                    Text(
                        "${it.id.replaceFirstChar(Char::uppercase)} ${it.version} · ${it.abi} · PRoot",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                workspace?.profile?.let { profile ->
                    Text(
                        "资源 ${formatBytes(profile.diskQuotaBytes)} 磁盘 · ${profile.processLimit} 个进程 · " +
                            "${formatBytes(profile.memoryLimitBytes)} 地址空间 · ${profile.maxCommandMillis / 60_000} 分钟命令",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val status = when {
                    busy -> "正在验证并安装镜像…"
                    current == null -> if (message == null) "正在读取工作区…" else ""
                    !current.allowed -> "此工作区的 Linux 能力已关闭。"
                    !current.launcherAvailable || image == null -> "此版本缺少适用于设备的 Linux 运行时或签名镜像。"
                    locked -> "工作区正由另一个任务使用。"
                    current.ready -> if (workspace?.profile?.network == LinuxNetworkPolicy.FULL) "已允许联网" else "离线"
                    workspace == null -> "安装签名镜像后，可在 /workspace 打开终端。"
                    else -> "请重新配置工作区后启动终端。"
                }
                if (status.isNotEmpty()) Text(status)
                if (current?.ready == true && !supportsTerminal) Text("请更新 Android System WebView 后打开终端。")
                if (busy || current == null && message == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (configurable && current.ready) {
                    if (workspace?.profile?.network == LinuxNetworkPolicy.FULL) {
                        TextButton(onClick = { install(image, LinuxNetworkPolicy.OFF) }) { Text("切换为离线") }
                    } else {
                        TextButton(onClick = { confirmNetwork = true }) { Text("允许联网") }
                    }
                }
            }
        },
        confirmButton = {
            when {
                current?.ready == true -> Button(
                    enabled = !busy && current.allowed && supportsTerminal,
                    onClick = { shell = workspace },
                ) { Text("打开终端") }
                configurable -> Button(
                    onClick = { install(image, LinuxNetworkPolicy.OFF) },
                ) { Text(if (workspace == null) "安装离线镜像" else "重新配置为离线") }
                !busy && (locked || message != null) -> TextButton(onClick = { revision++ }) { Text("刷新") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
    if (confirmNetwork && image != null) {
        AlertDialog(
            onDismissRequest = { confirmNetwork = false },
            title = { Text("允许 Linux 工作区联网？") },
            text = { Text("此授权适用于工作区的终端和开发命令。你可以随时切换回离线。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmNetwork = false
                    install(image, LinuxNetworkPolicy.FULL)
                }) { Text("允许联网") }
            },
            dismissButton = { TextButton(onClick = { confirmNetwork = false }) { Text("取消") } },
        )
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes % (1024L * 1024 * 1024) == 0L -> "${bytes / (1024L * 1024 * 1024)} GiB"
    bytes % (1024L * 1024) == 0L -> "${bytes / (1024L * 1024)} MiB"
    else -> "${bytes / 1024} KiB"
}

@Composable
private fun LinuxShellDialog(
    workspaceName: String,
    workspace: LinuxWorkspace,
    open: (TerminalSize) -> LinuxTerminalSession,
    stillAllowed: () -> Boolean,
    onDismiss: () -> Unit,
) {
    var status by remember { mutableStateOf("正在启动终端…") }
    var running by remember { mutableStateOf(false) }
    var bridgeFailed by remember { mutableStateOf(false) }
    var inputRejected by remember { mutableStateOf(false) }
    val sizes = remember { MutableStateFlow<TerminalSize?>(null) }
    val input = remember { Channel<ByteArray>(32) }
    val fontSize = (14 * LocalDensity.current.fontScale).toInt().coerceIn(10, 40)
    val context = LocalContext.current
    fun enqueue(bytes: ByteArray) {
        if (running) inputRejected = input.trySend(bytes).isFailure
    }
    val surface = remember(context) {
        LinuxTerminalView(context, fontSize, { sizes.value = it }, ::enqueue, { inputRejected = true }) {
            status = it
            bridgeFailed = true
        }
    }
    DisposableEffect(surface) {
        onDispose {
            input.close()
            surface.close()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP, onEvent = onDismiss)
    LaunchedEffect(surface, bridgeFailed) {
        if (bridgeFailed) return@LaunchedEffect
        var run: LinuxTerminalSession? = null
        try {
            val startSize = withTimeoutOrNull(8_000) { sizes.filterNotNull().first() }
                ?: error("终端显示未就绪，请关闭后重试。")
            // Keep ownership even if closing the dialog races with process launch.
            withContext(Dispatchers.IO) { run = open(startSize) }
            val terminal = requireNotNull(run).terminal
            running = true
            status = "/workspace"
            var lastSize = startSize
            var pending = ByteArray(0)
            var nextPolicyCheck = 0L
            while (true) {
                val (chunk, exit) = withContext(Dispatchers.IO) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now >= nextPolicyCheck) {
                        check(stillAllowed()) { "工作区或 Linux 权限已变更。" }
                        nextPolicyCheck = now + 500
                    }
                    try {
                        if (terminal.isAlive) {
                            val size = sizes.value ?: lastSize
                            if (size != lastSize) {
                                terminal.resize(size.columns, size.rows)
                                lastSize = size
                            }
                            if (pending.isEmpty()) pending = input.tryReceive().getOrNull() ?: pending
                            if (pending.isNotEmpty()) {
                                val written = terminal.write(pending)
                                if (written > 0) pending = pending.copyOfRange(written, pending.size)
                            }
                        }
                    } catch (failure: IllegalStateException) {
                        if (terminal.exit == null) throw failure
                    }
                    // An observed exit must precede the final nonblocking drain.
                    val exit = terminal.exit
                    val bytes = try {
                        terminal.read()
                    } catch (failure: IllegalStateException) {
                        if (terminal.exit == null) throw failure
                        ByteArray(0)
                    }
                    bytes to exit
                }
                if (chunk.isNotEmpty()) {
                    surface.write(chunk)
                } else if (exit != null) {
                    status = when (exit) {
                        is LinuxPtyExit.Exited -> "终端已退出 · ${exit.code}"
                        is LinuxPtyExit.Signaled -> "终端已终止 · 信号 ${exit.number}"
                        LinuxPtyExit.Unknown -> "终端退出状态未知"
                    }
                    break
                } else {
                    delay(20)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            status = failure.message ?: "终端无法继续运行。"
        } finally {
            running = false
            withContext(NonCancellable + Dispatchers.IO) { runCatching { run?.close() } }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Linux 终端", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "$workspaceName · ${if (workspace.profile.network == LinuxNetworkPolicy.FULL) "联网" else "离线"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = onDismiss) { AppGlyph(GlyphName.Close, "关闭终端") }
                }
                HorizontalDivider()
                Text(
                    if (inputRejected && running) "输入未送达，请分段粘贴。" else status,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!bridgeFailed) AndroidView(factory = { surface.view }, modifier = Modifier.weight(1f).fillMaxWidth())
                if (running) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { enqueue(byteArrayOf(3)) }) { Text("Ctrl+C") }
                        TextButton(onClick = { enqueue(byteArrayOf(27)) }) { Text("Esc") }
                        TextButton(onClick = { enqueue(byteArrayOf(9)) }) { Text("Tab") }
                        TextButton(onClick = { enqueue("\u001b[A".encodeToByteArray()) }) { Text("上一条") }
                    }
                }
            }
        }
    }
}
