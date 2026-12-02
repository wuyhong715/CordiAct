package com.cordiact.app.experience

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.cordiact.app.CordiActApplication
import com.cordiact.app.conversation.BundledConversationPlugins
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.plugin.VerificationViewContent
import com.cordiact.core.plugin.VerificationViewReport
import com.cordiact.interaction.WorkspaceClientContributions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ProjectVerificationButton(
    app: CordiActApplication,
    workspaceId: String,
    sessionId: String,
    replyId: String?,
    running: Boolean,
    views: List<WorkspaceClientContributions.VerificationView>,
    provider: String?,
    onProvider: (suspend (String?) -> Unit)?,
) {
    var report by remember(workspaceId, sessionId) { mutableStateOf<VerificationViewReport?>(null) }
    LaunchedEffect(workspaceId, sessionId, replyId, running) {
        if (running) return@LaunchedEffect
        report = withContext(Dispatchers.IO) {
            val session = app.sessions.getSession(sessionId)
            if (session?.workspaceId != workspaceId) return@withContext null
            val projectStatus = runCatching {
                app.conversationCatalog.sessionProjects.status(workspaceId, sessionId)
            }.getOrNull() ?: return@withContext null
            val projectId = projectStatus.project?.takeIf { projectStatus.isCurrent }?.id ?: return@withContext null
            app.sessions.messages(sessionId).asReversed().asSequence().filter { it.role == MessageRole.ASSISTANT }
                .mapNotNull { VerificationViewReport.latest(it.metadataJson) }
                .firstOrNull { it.projectId == projectId }
        }
    }
    val currentReport = report ?: return
    var show by remember(workspaceId, sessionId) { mutableStateOf(false) }
    IconButton(onClick = { show = true }) { AppGlyph(GlyphName.Preview, "测试结果") }
    if (show) key(workspaceId, sessionId, currentReport) {
        ProjectVerificationDialog(app.conversationCatalog, workspaceId, sessionId, currentReport, views, provider, onProvider) { show = false }
    }
}

@Composable
internal fun ProjectVerificationDialog(
    catalog: BundledConversationPlugins,
    workspaceId: String,
    sessionId: String,
    report: VerificationViewReport,
    views: List<WorkspaceClientContributions.VerificationView>,
    provider: String?,
    onProvider: (suspend (String?) -> Unit)?,
    onClose: () -> Unit,
) {
    val view = views.firstOrNull { it.profileKey == provider && it.isCurrent() }
    val currentView by rememberUpdatedState(view)
    var content by remember(view) { mutableStateOf<VerificationViewContent?>(null) }
    var renderFailed by remember(view) { mutableStateOf(false) }
    var waiting by remember(view) { mutableStateOf(view != null) }
    var source by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    suspend fun readSource(): String = withContext(Dispatchers.IO) {
        runCatching {
            catalog.sessionProjects.withCurrentScope(workspaceId, sessionId) { selected ->
                check(selected != null && selected.id == report.projectId)
                val page = catalog.workspaceDevelopment.readLines(
                    workspaceId, report.entry, 1, 100, null, selected,
                )
                page.lines.mapIndexed { index, line -> "${index + 1}  $line" }.joinToString("\n") +
                    if (page.nextLine != null) "\n… 尚有更多行" else ""
            }
        }.getOrDefault("此测试对应的项目已切换，或当前文件无法读取。")
    }
    suspend fun render(target: WorkspaceClientContributions.VerificationView, state: String, action: String?) {
        try {
            val rendered = kotlinx.coroutines.runInterruptible(Dispatchers.IO) { target.render(report, state, action) }
            if (target === currentView && target.isCurrent()) content = rendered
            if (rendered.openSource && target === currentView && target.isCurrent()) {
                val lines = readSource()
                if (target === currentView && target.isCurrent()) source = lines
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (target === currentView && target.isCurrent()) renderFailed = true
        } finally {
            waiting = false
        }
    }
    LaunchedEffect(view) { if (view != null) render(view, "", null) }
    if (source != null) {
        AlertDialog(
            onDismissRequest = { source = null },
            title = { Text(report.entry) },
            text = {
                SelectionContainer {
                    Text(source.orEmpty(), Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { source = null }) { Text("返回测试结果") } },
        )
        return
    }
    var choosing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    fun selectProvider(value: String?) {
        val save = onProvider ?: return
        if (saving) return
        saving = true
        scope.launch {
            try {
                save(value)
                choosing = false
                saveFailed = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                saveFailed = true
            } finally {
                saving = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(view?.title ?: "测试结果") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(when (report.status) { "PASSED" -> "通过"; "FAILED" -> "发现失败用例"; else -> "运行错误" })
                Text(report.entry, style = MaterialTheme.typography.bodySmall)
                Text("版本 ${report.revision}", style = MaterialTheme.typography.bodySmall)
                if (view == null || renderFailed) {
                    if (renderFailed) Text("插件无法呈现本次结果，已显示内置报告。")
                    else if (provider != null) Text("此方案固定的插件版本未启用，已显示内置报告。")
                    report.error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    report.cases.forEach { case ->
                        Text("${if (case.passed) "通过" else "失败"} · ${case.name}")
                        case.error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                    if (report.status != "PASSED" && report.projectId != null) TextButton(onClick = {
                        scope.launch { source = readSource() }
                    }) { Text("查看当前测试源文件") }
                } else {
                    if (waiting) Text("正在生成测试视图…")
                    val displayed = content
                    displayed?.lines?.forEach { Text(it) }
                    displayed?.actions?.forEach { action ->
                        TextButton(enabled = !waiting, onClick = {
                            if (view.isCurrent() && !waiting) {
                                waiting = true
                                scope.launch { render(view, displayed.state, action.id) }
                            }
                        }) { Text(action.label) }
                    }
                }
                if (choosing) {
                    if (saveFailed) Text("测试视图配置未能保存。")
                    TextButton(enabled = !saving, onClick = { selectProvider(null) }) { Text("内置测试视图") }
                    views.filter { it.isCurrent() }.forEach { offer ->
                        TextButton(enabled = !saving, onClick = {
                            if (offer.isCurrent()) selectProvider(offer.profileKey)
                        }) { Text(offer.title) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
        dismissButton = {
            if (onProvider != null && (views.isNotEmpty() || provider != null)) TextButton(onClick = { choosing = !choosing }) { Text("切换测试视图") }
        },
    )
}
