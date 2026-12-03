package com.cordiact.app.experience.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.cordiact.app.CordiActApplication
import com.cordiact.app.experience.settings.components.SecretField
import com.cordiact.app.security.CredentialVaultRuntime.EnvironmentCredential
import com.cordiact.app.security.WORKSPACE_CREDENTIAL_SETTINGS
import com.cordiact.core.action.ApprovalDecision
import com.cordiact.core.action.ApprovalOwner
import com.cordiact.core.action.ApprovalRequest
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.security.SecurityDeniedException
import com.cordiact.core.vault.CredentialType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun WorkspaceCredentialProvisioning(
    app: CordiActApplication,
    workspaceId: String,
    workspaceName: String,
    isCurrentWorkspace: () -> Boolean,
    onBusy: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onCreated: (EnvironmentCredential) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val reportBusy by rememberUpdatedState(onBusy)
    val dismiss by rememberUpdatedState(onDismiss)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val formOpen = remember(lifecycle) { AtomicBoolean(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    val conversationSession = remember { app.activeSessionId }
    var label by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var type by remember { mutableStateOf(CredentialType.API_KEY) }
    var owner by remember { mutableStateOf<ApprovalOwner?>(null) }
    var pending by remember { mutableStateOf<ApprovalRequest?>(null) }
    var responding by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val busy = owner != null

    fun isFormOpen(): Boolean {
        if (!isCurrentWorkspace() || app.activeSessionId != conversationSession) formOpen.set(false)
        return formOpen.get()
    }

    fun requireCurrentForm() {
        val session = conversationSession?.let(app.sessions::getSession)
        if (!isFormOpen() || Thread.currentThread().isInterrupted || session == null ||
            session.kind != SessionKind.USER || session.archivedAtMillis != null ||
            app.workspaceManager.findSessionWorkspace(workspaceId) == null || !isFormOpen()
        ) throw SecurityDeniedException("WORKSPACE_CREDENTIAL_FORM_CLOSED")
    }

    SideEffect { reportBusy(busy) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                formOpen.set(false)
                dismiss()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            formOpen.set(false)
            lifecycle.removeObserver(observer)
            reportBusy(false)
        }
    }

    LaunchedEffect(owner) {
        val currentOwner = owner ?: return@LaunchedEffect
        while (true) {
            pending = withContext(Dispatchers.IO) {
                app.approvalGateway.pendingRequests().firstOrNull {
                    it.owner == currentOwner && it.toolName == WORKSPACE_CREDENTIAL_SETTINGS
                }
            }
            delay(180)
        }
    }

    fun submit() {
        if (busy || label.isBlank() || secret.isBlank() || secret.length > 4096) return
        val sessionId = conversationSession ?: run {
            problem = "请先打开一个本地会话。"
            return
        }
        val formId = UUID.randomUUID().toString()
        owner = ApprovalOwner(workspaceId, formId)
        problem = null
        val displayLabel = label.trim()
        val value = secret
        val selectedType = type
        secret = ""
        scope.launch {
            try {
                val credential = runInterruptible(Dispatchers.IO) {
                    app.credentialVaultRuntime.createEnvironmentCredential(
                        workspaceId, sessionId, formId, selectedType, displayLabel, value.toByteArray(Charsets.UTF_8),
                        ::isFormOpen, ::requireCurrentForm,
                    )
                }
                onCreated(credential)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (denied: SecurityDeniedException) {
                problem = when (denied.reasonCode) {
                    "READ_ONLY_WRITE_DENIED" -> "当前工作区的只读权限不允许创建凭据。"
                    "WORKSPACE_CREDENTIAL_FORM_CLOSED" -> "会话或工作区已切换。请重新打开编辑器。"
                    else -> "创建凭据未获批准。"
                }
            } catch (_: Exception) {
                problem = "无法创建凭据，请检查输入后重试。"
            } finally {
                owner = null
                pending = null
            }
        }
    }

    fun respond(request: ApprovalRequest, approved: Boolean) {
        if (responding || request.owner != owner) return
        responding = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val current = runCatching { requireCurrentForm() }.isSuccess
                    app.approvalGateway.respond(request.id, ApprovalDecision(approved && current))
                }
            } finally {
                responding = false
            }
        }
    }

    val request = pending?.takeIf { it.owner == owner }
    AlertDialog(
        onDismissRequest = { if (!responding) { formOpen.set(false); onDismiss() } },
        title = { Text(if (busy) "批准添加凭据" else "新建工作区凭据") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (busy) {
                    Text(request?.summary ?: "正在请求审批…")
                    Text("${type.displayName()} · ${label.trim()}")
                    Text("从设置添加，凭据会加密保存到 $workspaceName。")
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (option in listOf(CredentialType.API_KEY, CredentialType.BEARER_TOKEN)) {
                            FilterChip(type == option, { type = option }, label = { Text(option.displayName()) })
                        }
                    }
                    OutlinedTextField(label, { label = it.take(200) }, Modifier.fillMaxWidth(),
                        label = { Text("凭据名称") }, placeholder = { Text("例如构建服务") }, singleLine = true)
                    SecretField(secret, { secret = it }, label = type.displayName())
                    Text(if (secret.length > 4096) "密钥长度不能超过 4096 字符。" else "密钥直接写入 $workspaceName 的凭据库。")
                }
                problem?.let { Text(it) }
            }
        },
        confirmButton = {
            if (busy) TextButton({ request?.let { respond(it, true) } }, enabled = request != null && !responding) { Text("批准") }
            else TextButton(::submit, enabled = label.isNotBlank() && secret.isNotBlank() && secret.length <= 4096) { Text("请求保存") }
        },
        dismissButton = {
            if (request != null) TextButton({ respond(request, false) }, enabled = !responding) { Text("拒绝") }
            else TextButton({ formOpen.set(false); onDismiss() }) { Text("取消") }
        },
    )
}

private fun CredentialType.displayName(): String = if (this == CredentialType.API_KEY) "API Key" else "Bearer Token"
