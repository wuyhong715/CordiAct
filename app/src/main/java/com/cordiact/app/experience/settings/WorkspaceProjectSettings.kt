package com.cordiact.app.experience.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.cordiact.app.conversation.WorkspaceAutomaticCodeReviewSettings
import com.cordiact.app.experience.GlyphName
import com.cordiact.app.experience.settings.components.SettingsGroup
import com.cordiact.app.experience.settings.components.SettingsRow
import com.cordiact.app.experience.settings.components.SettingsSectionLabel
import com.cordiact.core.development.ProjectImportException
import com.cordiact.core.development.WorkspaceProjectBinding
import com.cordiact.core.development.WorkspaceProjectBindings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

@Composable
internal fun WorkspaceProjectSettings(
    workspaceId: String,
    projects: WorkspaceProjectBindings,
    disabled: Boolean,
    automaticReview: WorkspaceAutomaticCodeReviewSettings,
    importDirectory: (String, WorkspaceProjectBinding?, Uri) -> WorkspaceProjectBinding,
    onBusy: (Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var current by remember(workspaceId) { mutableStateOf<WorkspaceProjectBinding?>(null) }
    var loaded by remember(workspaceId) { mutableStateOf(false) }
    var busy by remember(workspaceId) { mutableStateOf(false) }
    var error by remember(workspaceId) { mutableStateOf<String?>(null) }
    var notice by remember(workspaceId) { mutableStateOf<String?>(null) }
    var draft by remember(workspaceId) { mutableStateOf<String?>(null) }
    var reviewEnabled by remember(workspaceId) { mutableStateOf<Boolean?>(null) }
    var reviewError by remember(workspaceId) { mutableStateOf<String?>(null) }
    var confirmReview by rememberSaveable(workspaceId) { mutableStateOf(false) }
    var confirmImportProjectId by rememberSaveable(workspaceId) { mutableStateOf<String?>(null) }
    var pickerWorkspaceId by rememberSaveable(workspaceId) { mutableStateOf<String?>(null) }
    var pickerProjectId by rememberSaveable(workspaceId) { mutableStateOf<String?>(null) }

    suspend fun refresh() {
        current = withContext(Dispatchers.IO) { projects.current(workspaceId) }
        loaded = true
    }
    fun update(message: String, imported: Boolean = false, change: () -> WorkspaceProjectBinding?) {
        if (busy) return
        busy = true
        onBusy(true)
        error = null
        notice = null
        scope.launch {
            try {
                current = runInterruptible(Dispatchers.IO) { change() }
                loaded = true
                draft = null
                if (imported) notice = current?.let { "已导入到 ${it.relativeRoot}" }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = if (imported && failure is ProjectImportException) failure.message ?: message else message
                try { refresh() } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { loaded = false }
            } finally { busy = false; onBusy(false) }
        }
    }

    fun register(root: String?) {
        if (disabled || !loaded || pickerWorkspaceId != null || confirmImportProjectId != null) return
        val expected = current
        update("未能更新项目。请检查目录是否存在，并在确认后重试。") { projects.replace(workspaceId, expected, root) }
    }

    fun setAutomaticReview(enabled: Boolean) {
        if (busy || disabled || pickerWorkspaceId != null) return
        confirmReview = false
        busy = true
        onBusy(true)
        reviewError = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { automaticReview.setEnabled(workspaceId, enabled) }
                reviewEnabled = enabled
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                reviewError = "无法保存自动代码审查设置。"
            } finally {
                busy = false
                onBusy(false)
            }
        }
    }

    LaunchedEffect(workspaceId, automaticReview) {
        try {
            reviewEnabled = withContext(Dispatchers.IO) { automaticReview.enabled(workspaceId) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            reviewError = "无法读取自动代码审查设置。"
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val owner = pickerWorkspaceId
        val expectedId = pickerProjectId
        pickerWorkspaceId = null
        pickerProjectId = null
        if (owner == workspaceId && uri != null && !disabled) {
            update("未能导入项目。请核对目录权限、项目大小及当前登记后重试。", imported = true) {
                val expected = projects.current(owner)
                check(expected?.id == expectedId) { "Project registration changed while choosing a directory" }
                importDirectory(owner, expected, uri)
            }
        } else if (owner == workspaceId && !loaded && !busy) {
            scope.launch {
                try { refresh() } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { error = "无法读取项目登记。" }
            }
        }
    }

    fun chooseDirectory(expectedId: String?) {
        if (disabled || !loaded || busy || pickerWorkspaceId != null) return
        confirmImportProjectId = null
        pickerWorkspaceId = workspaceId
        pickerProjectId = expectedId
        error = null
        notice = null
        try {
            picker.launch(null)
        } catch (_: android.content.ActivityNotFoundException) {
            pickerWorkspaceId = null
            pickerProjectId = null
            error = "此设备无法打开目录选择器。"
        }
    }

    LaunchedEffect(workspaceId, projects) {
        try { if (pickerWorkspaceId == null && !busy) refresh() } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "无法读取项目登记。" }
    }

    SettingsSectionLabel("开发项目")
    val canEdit = loaded && !busy && !disabled && pickerWorkspaceId == null
    val canChangeReview = reviewEnabled != null && !busy && !disabled && pickerWorkspaceId == null
    SettingsGroup {
        SettingsRow("项目目录", current?.relativeRoot ?: "选择当前工作区中的现有目录", GlyphName.Branch,
            canEdit) {
            error = null
            draft = current?.relativeRoot.orEmpty()
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SettingsRow("导入项目目录", "复制可见文件到当前工作区", GlyphName.Folder, canEdit) {
            val expected = current?.id
            if (expected != null) confirmImportProjectId = expected else chooseDirectory(null)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SettingsRow(
            "自动代码审查",
            when (reviewEnabled) {
                true -> "已开启 · 使用该轮选定的模型"
                false -> "已关闭"
                null -> if (reviewError == null) "正在读取…" else "状态不可用"
            },
            GlyphName.Code,
            canChangeReview,
        ) { confirmReview = true }
    }
    Text("导入的本地副本拥有独立基线，可用 /review --changes 审查后续改动。在「会话项目」中绑定目录并确认是否信任 AGENTS.md。")
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    reviewError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    notice?.let { Text(it) }
    if (draft == null) error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    confirmImportProjectId?.let { expectedId ->
        AlertDialog(
            onDismissRequest = { confirmImportProjectId = null },
            title = { Text("替换当前项目登记？") },
            text = { Text("所选目录的可见文件会复制到工作区，并为副本建立独立基线。原登记目录及文件保留，已绑定会话需要重新绑定。") },
            confirmButton = {
                TextButton(enabled = canEdit && current?.id == expectedId, onClick = { chooseDirectory(expectedId) }) { Text("选择目录") }
            },
            dismissButton = { TextButton(onClick = { confirmImportProjectId = null }) { Text("取消") } },
        )
    }
    if (confirmReview) {
        val wasEnabled = reviewEnabled == true
        AlertDialog(
            onDismissRequest = { confirmReview = false },
            title = { Text(if (wasEnabled) "关闭自动代码审查？" else "启用自动代码审查？") },
            text = {
                Text(if (wasEnabled) "已保存的审查结果会保留。"
                else "开发回合成功完成后，应用会把该轮已写入的补丁及少量相邻上下文交给该轮选定的模型。审查结果显示在当前会话。")
            },
            confirmButton = {
                TextButton(enabled = canChangeReview, onClick = { setAutomaticReview(!wasEnabled) }) {
                    Text(if (wasEnabled) "关闭" else "启用")
                }
            },
            dismissButton = { TextButton(onClick = { confirmReview = false }) { Text("取消") } },
        )
    }
    val path = draft
    if (path != null) {
        AlertDialog(
            onDismissRequest = { if (!busy) { draft = null; error = null } },
            title = { Text("登记项目目录") },
            text = {
                Column {
                    OutlinedTextField(
                        path, { draft = it }, label = { Text("工作区相对路径") },
                        placeholder = { Text("例如 projects/sample") },
                        singleLine = true, enabled = !busy && !disabled,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("登记后可输入 /review --project changes.patch 审查项目目录里的补丁。")
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (current != null) TextButton(enabled = canEdit, onClick = { register(null) }) {
                        Text("移除登记")
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = canEdit && path.isNotBlank(), onClick = { register(path.trim()) }) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { draft = null; error = null }) { Text("取消") }
            },
        )
    }
}
