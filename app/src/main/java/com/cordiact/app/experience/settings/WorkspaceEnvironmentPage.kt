package com.cordiact.app.experience.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.cordiact.app.CordiActApplication
import com.cordiact.app.experience.GlyphName
import com.cordiact.app.experience.settings.components.SettingsGroup
import com.cordiact.app.experience.settings.components.SettingsRow
import com.cordiact.app.security.CredentialVaultRuntime.EnvironmentCredential
import com.cordiact.core.vault.CredentialType
import com.cordiact.core.vault.WorkspaceEnvironmentEntry
import com.cordiact.core.vault.WorkspaceEnvironmentValue
import com.cordiact.core.vault.parseWorkspaceEnvironmentTarget
import com.cordiact.core.vault.validWorkspaceEnvironmentName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class EnvironmentDraft(
    val name: String = "",
    val plainValue: String = "",
    val alias: Boolean = false,
    val credential: EnvironmentCredential? = null,
    val url: String = "",
    val method: String = "GET",
    val entry: WorkspaceEnvironmentEntry? = null,
)

@Composable
internal fun WorkspaceEnvironmentPage(
    app: CordiActApplication,
    workspaceId: String,
    workspaceName: String,
    isCurrentWorkspace: () -> Boolean,
    onState: (dirty: Boolean, busy: Boolean) -> Unit,
) {
    val runtime = app.credentialVaultRuntime
    val scope = rememberCoroutineScope()
    val reportState by rememberUpdatedState(onState)
    var entries by remember { mutableStateOf(emptyList<WorkspaceEnvironmentEntry>()) }
    var credentials by remember { mutableStateOf(emptyList<EnvironmentCredential>()) }
    var draft by remember { mutableStateOf<EnvironmentDraft?>(null) }
    var initial by remember { mutableStateOf<EnvironmentDraft?>(null) }
    var deleting by remember { mutableStateOf<WorkspaceEnvironmentEntry?>(null) }
    var refreshing by remember { mutableStateOf(true) }
    var loaded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var addingCredential by remember { mutableStateOf(false) }
    var provisioningCredential by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    val busy = refreshing || saving || provisioningCredential
    SideEffect { reportState(draft != initial || addingCredential, saving || provisioningCredential) }
    DisposableEffect(workspaceId) { onDispose { reportState(false, false) } }

    LaunchedEffect(workspaceId, revision) {
        refreshing = true
        try {
            val (rows, choices) = withContext(Dispatchers.IO) {
                runtime.environmentStore.entries(workspaceId) to runtime.environmentCredentials(workspaceId)
            }
            entries = rows
            credentials = choices
            loaded = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            problem = "无法读取环境变量，请刷新重试。"
        } finally {
            refreshing = false
        }
    }

    fun edit(value: EnvironmentDraft?) {
        initial = value
        draft = value
        problem = null
    }

    fun save(name: String, expectedRevision: String?, value: WorkspaceEnvironmentValue?) {
        if (busy) return
        saving = true
        problem = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    check(app.workspaceManager.findSessionWorkspace(workspaceId) != null)
                    runtime.updateEnvironment(workspaceId, name, expectedRevision, value)
                }
                edit(null)
                deleting = null
                revision++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                deleting = null
                problem = when (failure.message) {
                    "ENVIRONMENT_REVISION_CHANGED", "ENVIRONMENT_CREDENTIAL_REVISION_CHANGED" ->
                        "变量或凭据已更新。请刷新后重新选择。"
                    "ENVIRONMENT_ENTRY_LIMIT" -> "此工作区已达到 64 个环境变量的上限。"
                    else -> "无法保存环境变量，请刷新检查当前状态。"
                }
            } finally {
                saving = false
            }
        }
    }

    Text("Cordi 可在当前工作区按需读取普通值，读取的内容可能发送给所选模型服务。密码和密钥请使用凭据别名。",
        style = MaterialTheme.typography.bodySmall)
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({ edit(EnvironmentDraft()) }, enabled = loaded && !busy && draft == null) { Text("添加变量") }
        TextButton({ problem = null; revision++ }, enabled = !busy) { Text("刷新") }
    }
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }

    draft?.let { editor ->
        EnvironmentEditor(editor, credentials, busy, onEdit = { draft = it }, onCancel = { edit(null) },
            canSave = editor != initial, onDelete = { deleting = editor.entry },
            onAddCredential = { addingCredential = true }) {
            val value = try {
                if (editor.alias) {
                    val target = parseWorkspaceEnvironmentTarget(editor.url.trim(), editor.method)
                    val credential = requireNotNull(editor.credential)
                    WorkspaceEnvironmentValue.CredentialAlias(credential.id, credential.revision, target)
                } else WorkspaceEnvironmentValue.Plain(editor.plainValue)
            } catch (_: IllegalArgumentException) {
                problem = if (editor.alias) "请输入完整的 HTTPS 地址。地址不能含查询参数或片段。" else "变量值包含无效字符。"
                return@EnvironmentEditor
            }
            save(editor.name, editor.entry?.revision, value)
        }
    }
    if (addingCredential) {
        WorkspaceCredentialProvisioning(app, workspaceId, workspaceName, isCurrentWorkspace,
            onBusy = { provisioningCredential = it }, onDismiss = { addingCredential = false }) { credential ->
            credentials = credentials + credential
            draft = draft?.copy(credential = credential)
            addingCredential = false
        }
    }
    if (loaded && entries.isEmpty() && draft == null) Text("暂无环境变量。可以添加构建渠道、部署区域等普通值。")
    if (entries.isNotEmpty()) SettingsGroup {
        for (entry in entries) {
            val alias = entry.value as? WorkspaceEnvironmentValue.CredentialAlias
            val credential = alias?.let { bound ->
                credentials.firstOrNull { it.id == bound.credentialId && it.revision == bound.credentialRevision }
            }
            val summary = when {
                alias == null -> "普通值"
                credential == null -> "凭据已更新或不可用"
                else -> "${alias.target.method} · ${alias.target.host}"
            }
            SettingsRow(entry.name, summary, GlyphName.Code, enabled = !busy && draft == null) {
                edit(EnvironmentDraft(entry.name, (entry.value as? WorkspaceEnvironmentValue.Plain)?.value.orEmpty(),
                    alias = alias != null, credential = credential,
                    url = alias?.target?.let { it.origin() + it.path }.orEmpty(),
                    method = alias?.target?.method ?: "GET", entry = entry))
            }
        }
    }
    deleting?.let { entry ->
        AlertDialog(
            onDismissRequest = { if (!saving) deleting = null },
            title = { Text("删除 ${entry.name}？") },
            confirmButton = { TextButton({ save(entry.name, entry.revision, null) }, enabled = !busy) { Text("删除") } },
            dismissButton = { TextButton({ deleting = null }, enabled = !busy) { Text("取消") } },
        )
    }
}

@Composable
private fun EnvironmentEditor(
    draft: EnvironmentDraft,
    credentials: List<EnvironmentCredential>,
    busy: Boolean,
    onEdit: (EnvironmentDraft) -> Unit,
    onCancel: () -> Unit,
    canSave: Boolean,
    onDelete: () -> Unit,
    onAddCredential: () -> Unit,
    onSave: () -> Unit,
) {
    var pickerOpen by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(draft.name, { onEdit(draft.copy(name = it.take(64))) }, Modifier.fillMaxWidth(),
            enabled = !busy && draft.entry == null, label = { Text("变量名") }, placeholder = { Text("BUILD_CHANNEL") },
            singleLine = true, supportingText = { Text("以字母或下划线开头，后续可用字母、数字和下划线。") })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!draft.alias, { onEdit(draft.copy(alias = false)) }, label = { Text("普通值") }, enabled = !busy)
            FilterChip(draft.alias, { onEdit(draft.copy(alias = true)) }, label = { Text("凭据别名") }, enabled = !busy)
        }
        if (draft.alias) {
            Text("每次使用均需审批。凭据交给绑定的 HTTPS 接口，Cordi 只收到状态码。", style = MaterialTheme.typography.bodySmall)
            if (credentials.isEmpty()) Text("此工作区暂无可绑定的 API Key 或 Bearer Token。")
            else Box {
                TextButton({ pickerOpen = true }, enabled = !busy) {
                    Text(draft.credential?.label() ?: "选择工作区凭据")
                }
                DropdownMenu(pickerOpen, { pickerOpen = false }, Modifier.heightIn(max = 280.dp)) {
                    for (credential in credentials) DropdownMenuItem(text = { Text(credential.label()) }, onClick = {
                        pickerOpen = false
                        onEdit(draft.copy(credential = credential))
                    })
                }
            }
            TextButton(onAddCredential, enabled = !busy) { Text("新建工作区凭据") }
            OutlinedTextField(draft.url, { onEdit(draft.copy(url = it.take(2000))) }, Modifier.fillMaxWidth(),
                enabled = !busy, label = { Text("HTTPS 接口地址") }, singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (method in listOf("GET", "HEAD")) FilterChip(draft.method == method, { onEdit(draft.copy(method = method)) },
                    label = { Text(method) }, enabled = !busy)
            }
        } else {
            OutlinedTextField(draft.plainValue, { onEdit(draft.copy(plainValue = it.take(4096))) }, Modifier.fillMaxWidth(),
                enabled = !busy, label = { Text("变量值") }, minLines = 2, maxLines = 6)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onSave, enabled = !busy && canSave && validWorkspaceEnvironmentName(draft.name) &&
                (!draft.alias || (draft.credential != null && draft.credential in credentials && draft.url.isNotBlank()))) { Text("保存") }
            TextButton(onCancel, enabled = !busy) { Text("取消") }
            if (draft.entry != null) TextButton(onDelete, enabled = !busy) { Text("删除") }
        }
    }
}

private fun EnvironmentCredential.label(): String =
    "${if (type == CredentialType.API_KEY) "API Key" else "Bearer Token"} · ${id.take(8)} · 版本 $revision"
