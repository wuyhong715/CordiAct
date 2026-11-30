package com.cordiact.app.experience

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.cordiact.core.development.DevelopmentException
import com.cordiact.core.development.ProjectPatchOperation
import com.cordiact.core.development.ProjectPatchReviewState
import com.cordiact.core.development.ProjectPatchState
import com.cordiact.core.development.ProjectInstructionRevision
import com.cordiact.core.development.RepositoryInstruction
import com.cordiact.core.development.SessionProjectSelection
import com.cordiact.core.development.SessionProjectStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class InstructionPreview(
    val selection: SessionProjectSelection?,
    val projectId: String,
    val cwd: String,
    val instructions: List<RepositoryInstruction>,
)

@Composable
internal fun SessionProjectDialog(
    editable: Boolean,
    read: () -> SessionProjectStatus,
    previewInstructions: (String, String) -> List<RepositoryInstruction>,
    bind: (SessionProjectSelection?, String, String, Boolean, List<ProjectInstructionRevision>?) -> Unit,
    detach: (SessionProjectSelection) -> Unit,
    onDismiss: () -> Unit,
    readPatchResults: (() -> List<ProjectPatchOperation>)? = null,
    openHostTask: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<SessionProjectStatus?>(null) }
    var cwd by remember { mutableStateOf(".") }
    var trusted by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<InstructionPreview?>(null) }
    var patchResults by remember { mutableStateOf<List<ProjectPatchOperation>?>(null) }

    suspend fun readStatus() {
        val snapshot = withContext(Dispatchers.IO) { read() }
        status = snapshot
        val active = snapshot.selection?.takeIf { snapshot.isCurrent }
        cwd = active?.cwd ?: "."
        trusted = active?.trustInstructions ?: false
    }

    fun update(change: () -> Unit) {
        if (!editable || busy) return
        busy = true
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { change() }
                onDismiss()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = if (preview != null && failure is DevelopmentException && failure.code == DevelopmentException.Code.STALE)
                    "项目或指令版本已变化。请重新预览并确认。"
                else "无法更新会话项目。请核对当前登记、工作目录及会话状态后重试。"
                preview = null
                try { readStatus() } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { status = null }
            } finally { busy = false }
        }
    }

    fun openPreview(selection: SessionProjectSelection?, projectId: String, cwd: String) {
        if (!editable || busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val sources = withContext(Dispatchers.IO) { previewInstructions(projectId, cwd).toList() }
                preview = InstructionPreview(selection, projectId, cwd, sources)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "无法读取项目指令。请核对项目登记和工作目录。"
            } finally { busy = false }
        }
    }

    LaunchedEffect(Unit) {
        try { readStatus() } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "无法读取会话项目。" }
    }

    patchResults?.let {
        ProjectPatchResultsDialog(it) { patchResults = null }
        return
    }

    val candidate = preview
    if (candidate != null) {
        AlertDialog(
            onDismissRequest = { if (!busy) preview = null },
            title = { Text("确认项目指令") },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("工作目录 ${candidate.cwd}。确认后，这些版本的可用内容可作为会话指令发给模型。")
                    if (candidate.instructions.isEmpty()) Text("此范围内没有 AGENTS.md。新增指令后需要重新确认。")
                    candidate.instructions.forEach { source ->
                        Text(source.path, style = MaterialTheme.typography.titleSmall)
                        source.revision?.let { Text("版本 $it", style = MaterialTheme.typography.bodySmall) }
                        val body = when (source.status) {
                            RepositoryInstruction.Status.AVAILABLE -> source.text?.takeIf { it.isNotBlank() } ?: "文件为空"
                            RepositoryInstruction.Status.FILE_LIMIT -> "已跳过，文件超过大小限制"
                            RepositoryInstruction.Status.TOTAL_LIMIT -> "已跳过，超出指令总预算"
                            RepositoryInstruction.Status.INVALID_UTF8 -> "已跳过，内容无法解析为 UTF-8 文本"
                        }
                        Text(body)
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = editable && !busy, onClick = {
                    val revisions = candidate.instructions.map { ProjectInstructionRevision(it.path, it.revision, it.status) }
                    update { bind(candidate.selection, candidate.projectId, candidate.cwd, true, revisions) }
                }) { Text("确认并信任") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { preview = null }) { Text("返回") } },
        )
        return
    }

    val snapshot = status
    val project = snapshot?.project
    val selection = snapshot?.selection
    val current = snapshot?.isCurrent == true
    val needsTrustRefresh = current && selection?.trustInstructions == true && snapshot?.instructionsCurrent == false
    val controlsEnabled = editable && !busy && snapshot != null
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("会话项目") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (snapshot != null) {
                    Text(when {
                        current -> "已绑定 · 工作目录 ${selection?.cwd.orEmpty()}"
                        selection != null -> "绑定已失效 · 原工作目录 ${selection.cwd}"
                        else -> "会话尚未绑定项目"
                    })
                    if (project == null) {
                        Text("可在工作区默认设置的「开发项目」中登记目录。")
                    } else {
                        Text("当前项目 · ${project.relativeRoot}")
                        Text("开发工具使用此项目范围。其他工具依据工作区权限执行。")
                        OutlinedTextField(
                            value = cwd,
                            onValueChange = {
                                cwd = it
                                if (it.trim() != selection?.cwd) trusted = false
                            },
                            label = { Text("项目内工作目录") },
                            supportingText = { Text("用 . 表示项目根目录，或填写项目内相对目录。") },
                            singleLine = true,
                            enabled = controlsEnabled,
                            modifier = Modifier.fillMaxWidth().testTag("session-project-cwd"),
                        )
                        Row(Modifier.fillMaxWidth().toggleable(trusted, enabled = controlsEnabled, role = Role.Checkbox) { trusted = it },
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Checkbox(trusted, onCheckedChange = null, enabled = controlsEnabled)
                            Text("信任此目录的 AGENTS.md")
                        }
                        Text("预览并确认指定版本后，AGENTS.md 可作为会话指令。新增或修改规则后需再次确认。")
                        if (needsTrustRefresh) Text("项目指令已变化。请重新预览。",
                            color = MaterialTheme.colorScheme.error)
                    }
                    if (!editable) Text("请等待会话和待确认请求结束后再修改。")
                    if (selection != null) TextButton(
                        enabled = controlsEnabled, onClick = { update { detach(selection) } },
                    ) { Text("解除绑定") }
                    if (readPatchResults != null) TextButton(enabled = !busy, onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try { patchResults = withContext(Dispatchers.IO) { readPatchResults() } }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = "无法读取补丁记录。" }
                            finally { busy = false }
                        }
                    }) { Text("补丁记录") }
                } else if (error == null) Text("正在读取会话项目…")
                if (openHostTask != null) TextButton(enabled = !busy, onClick = openHostTask) {
                    Text("宿主任务")
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (project != null) TextButton(
                enabled = controlsEnabled && cwd.isNotBlank() &&
                    (!current || needsTrustRefresh || selection?.cwd != cwd.trim() || selection?.trustInstructions != trusted),
                onClick = {
                    val requestedCwd = cwd.trim()
                    if (trusted) openPreview(selection, project.id, requestedCwd)
                    else update { bind(selection, project.id, requestedCwd, false, null) }
                },
            ) { Text(if (trusted) "预览项目指令" else if (current) "保存" else "绑定项目") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun ProjectPatchResultsDialog(results: List<ProjectPatchOperation>, onBack: () -> Unit) {
    AlertDialog(
        onDismissRequest = onBack,
        title = { Text("补丁记录") },
        text = {
            Column(Modifier.heightIn(max = 410.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (results.isEmpty()) Text("此会话还没有补丁操作。")
                results.forEach { receipt ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("${receipt.path}:${receipt.line}", style = MaterialTheme.typography.titleSmall)
                        Text(receipt.state.displayName(), style = MaterialTheme.typography.bodyMedium)
                        receipt.automaticReview?.let { review ->
                            val state = when (review.state) {
                                ProjectPatchReviewState.QUEUED -> "等待审查"
                                ProjectPatchReviewState.RUNNING -> "正在审查"
                                ProjectPatchReviewState.COMPLETED -> "已完成 · 结果见会话"
                                ProjectPatchReviewState.FAILED -> "审查失败"
                                ProjectPatchReviewState.CANCELLED -> "已取消"
                                ProjectPatchReviewState.UNKNOWN -> "结果未确认"
                            }
                            Text("自动代码审查 · $state", style = MaterialTheme.typography.bodyMedium)
                        }
                        SelectionContainer {
                            Text(buildString {
                                append("操作 ").appendLine(receipt.id)
                                append("原修订 ").append(receipt.expectedRevision)
                                receipt.resultRevision?.let { append("\n实际修订 ").append(it) }
                                if (receipt.state == ProjectPatchState.UNKNOWN) append("\n预期摘要 ").append(receipt.resultDigest)
                            }, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onBack) { Text("返回") } },
    )
}

private fun ProjectPatchState.displayName(): String = when (this) {
    ProjectPatchState.PREPARED -> "已预览"
    ProjectPatchState.WAITING_APPROVAL -> "待批准"
    ProjectPatchState.APPLYING -> "正在写入"
    ProjectPatchState.APPLIED -> "已写入"
    ProjectPatchState.REJECTED -> "已拒绝"
    ProjectPatchState.STALE -> "已失效"
    ProjectPatchState.CANCELLED -> "已取消"
    ProjectPatchState.FAILED -> "失败"
    ProjectPatchState.UNKNOWN -> "写入结果未确认"
}
