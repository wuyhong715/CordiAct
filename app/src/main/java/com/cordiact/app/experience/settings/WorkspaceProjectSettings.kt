package com.cordiact.app.experience.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.cordiact.app.experience.GlyphName
import com.cordiact.app.experience.settings.components.SettingsGroup
import com.cordiact.app.experience.settings.components.SettingsRow
import com.cordiact.app.experience.settings.components.SettingsSectionLabel
import com.cordiact.core.development.WorkspaceProjectBinding
import com.cordiact.core.development.WorkspaceProjectBindings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun WorkspaceProjectSettings(workspaceId: String, projects: WorkspaceProjectBindings, disabled: Boolean) {
    val scope = rememberCoroutineScope()
    var current by remember(workspaceId) { mutableStateOf<WorkspaceProjectBinding?>(null) }
    var loaded by remember(workspaceId) { mutableStateOf(false) }
    var busy by remember(workspaceId) { mutableStateOf(false) }
    var error by remember(workspaceId) { mutableStateOf<String?>(null) }
    var draft by remember(workspaceId) { mutableStateOf<String?>(null) }

    suspend fun refresh() {
        current = withContext(Dispatchers.IO) { projects.current(workspaceId) }
        loaded = true
    }
    fun update(root: String?) {
        val expected = current
        busy = true
        error = null
        scope.launch {
            try {
                current = withContext(Dispatchers.IO) { projects.replace(workspaceId, expected, root) }
                draft = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "未能更新项目。请检查目录是否存在，并在确认后重试。"
                try { refresh() } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { loaded = false }
            } finally { busy = false }
        }
    }

    LaunchedEffect(workspaceId, projects) {
        try { refresh() } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "无法读取项目登记。" }
    }

    SettingsSectionLabel("开发项目")
    SettingsGroup {
        SettingsRow("项目目录", current?.relativeRoot ?: "选择当前工作区中的现有目录", GlyphName.Branch,
            loaded && !busy && !disabled) {
            error = null
            draft = current?.relativeRoot.orEmpty()
        }
    }
    Text("在当前会话的操作菜单打开「会话项目」，即可绑定已登记的目录和选择工作目录。")
    if (draft == null) error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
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
                    if (current != null) TextButton(enabled = loaded && !busy && !disabled, onClick = { update(null) }) {
                        Text("移除登记")
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = loaded && !busy && !disabled && path.isNotBlank(), onClick = { update(path.trim()) }) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { draft = null; error = null }) { Text("取消") }
            },
        )
    }
}
