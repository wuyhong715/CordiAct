package com.cordiact.app.experience.composer

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.cordiact.app.CordiActApplication
import com.cordiact.app.conversation.CODE_REVIEW_COMMAND_ID
import com.cordiact.interaction.*
import com.cordiact.core.composer.WorkbenchCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun emphasisCompletion(target: InputCompletionTarget): InputCompletionCandidate? {
    if (target.kind != '#' || target.endExclusive != target.start + 1) return null
    return InputCompletionCandidate("标为重点", "重点: ", "在消息中插入可编辑的重点标记")
}

@Composable
internal fun CompletionEditor(app: CordiActApplication?, sessionId: String, workspaceId: String?, text: String,
    enabled: Boolean, onText: (String) -> Unit, onSubmit: () -> Unit, maxLines: Int = 6, compact: Boolean = false,
    commandRevision: Any? = null, workbenchCommands: Set<WorkbenchCommand> = emptySet()) {
    var editor by remember(sessionId, workspaceId) { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    var candidates by remember(sessionId, workspaceId, commandRevision) { mutableStateOf(emptyList<InputCompletionCandidate>()) }
    var candidateOwner by remember(sessionId, workspaceId, commandRevision) { mutableStateOf<TextFieldValue?>(null) }
    var dismissed by remember(sessionId, workspaceId) { mutableStateOf<TextFieldValue?>(null) }
    var selected by remember(sessionId, workspaceId) { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(text) { if (text != editor.text) editor = TextFieldValue(text, TextRange(text.length)) }
    val target = if (enabled && editor.composition == null && editor.selection.collapsed && workspaceId != null)
        InputSyntax.completionTarget(editor.text, editor.selection.start) else null
    val snapshot = editor
    LaunchedEffect(snapshot, sessionId, workspaceId, enabled, dismissed, commandRevision, workbenchCommands) {
        candidates = emptyList(); candidateOwner = null; selected = 0
        if (target != null && snapshot != dismissed && workspaceId != null) {
            val builtIn = when (target.kind) {
                '/' -> workbenchCommands.filter {
                    it.invocation.startsWith(snapshot.text.substring(target.start, target.endExclusive), ignoreCase = true)
                }.map { InputCompletionCandidate(it.invocation, it.invocation + " ", "${it.description} ${it.usage}".trim()) }
                '#' -> if (app == null) emptyList() else listOfNotNull(emphasisCompletion(target))
                else -> emptyList()
            }
            val registered = if (app == null) emptyList() else withContext(Dispatchers.IO) {
                runCatching {
                    val registry = app.conversationCatalog.interactionPlugin.commandRegistry
                    val context = InteractionContext(sessionId, workspaceId)
                    completionCandidates(target, registry, app.conversationCatalog.interactionDirectory, app.fillValues, context)
                        .asSequence().flatMap { candidate ->
                            if (target.kind == '/' && registry.find(candidate.label.removePrefix("/"), context)?.id == CODE_REVIEW_COMMAND_ID) {
                                sequenceOf(
                                    candidate.copy(detail = "审查补丁文件"),
                                    InputCompletionCandidate("${candidate.label} --changes", "${candidate.insertText}--changes",
                                        "审查已导入项目的改动"),
                                    InputCompletionCandidate("${candidate.label} --pr", "${candidate.insertText}--pr ",
                                        "公开 GitHub PR 地址或 OWNER/REPO#N"),
                                ) + if (runCatching { app.hostTasks?.get(workspaceId, sessionId)?.allowDiff == true }.getOrDefault(false)) {
                                    sequenceOf(InputCompletionCandidate("${candidate.label} --host", "${candidate.insertText}--host",
                                        "审查已连接宿主任务的差异"))
                                } else emptySequence()
                            } else sequenceOf(candidate)
                        }.take(8).toList()
                }.getOrDefault(emptyList())
            }
            if (editor == snapshot) { candidates = (builtIn + registered).distinctBy { it.label }.take(12); candidateOwner = snapshot }
        }
    }
    fun apply(candidate: InputCompletionCandidate) {
        val current = target ?: return
        if (editor != snapshot || candidateOwner != editor || !enabled || editor.composition != null) return
        val updated = editor.text.replaceRange(current.start, current.endExclusive, candidate.insertText)
        editor = TextFieldValue(updated, TextRange(current.start + candidate.insertText.length))
        dismissed = editor; candidates = emptyList(); onText(updated); focus.requestFocus()
    }
    Column(Modifier.fillMaxWidth()) {
        if (candidates.isNotEmpty() && candidateOwner == editor) Surface(tonalElevation = 2.dp) {
            Column(Modifier.fillMaxWidth().heightIn(max = 250.dp).verticalScroll(rememberScrollState()).padding(4.dp)) {
                Row(Modifier.fillMaxWidth()) {
                    Text("补全", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                    TextButton(onClick = { dismissed = editor; candidates = emptyList() }) { Text("收起") }
                }
                candidates.forEachIndexed { index, candidate ->
                    TextButton(onClick = { apply(candidate) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth()) {
                            Text((if (selected == index) "› " else "") + candidate.label)
                            if (candidate.detail.isNotBlank()) Text(candidate.detail, maxLines = 1, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
        BasicTextField(value = editor, onValueChange = { editor = it; onText(it.text) }, enabled = enabled,
            modifier = Modifier.fillMaxWidth().padding(horizontal = if (compact) 3.dp else 10.dp, vertical = if (compact) 5.dp else 12.dp)
                .heightIn(min = 24.dp, max = 160.dp).testTag("composer-input").focusRequester(focus)
                .onPreviewKeyEvent { event ->
                    if (editor.composition != null || event.type != KeyEventType.KeyDown) false
                    else if ((event.key == Key.Enter || event.key == Key.NumPadEnter) && (event.isCtrlPressed || event.isMetaPressed ||
                        (compact && !event.isShiftPressed && event.nativeKeyEvent.device?.isVirtual == false))) {
                        if (candidateOwner == editor && candidates.isNotEmpty()) {
                            if (event.nativeKeyEvent.repeatCount == 0) apply(candidates[selected.coerceIn(candidates.indices)])
                        } else if (enabled && event.nativeKeyEvent.repeatCount == 0) onSubmit()
                        true
                    } else if (candidateOwner != editor || candidates.isEmpty()) false
                    else when (event.key) {
                        Key.DirectionDown -> { selected = (selected + 1) % candidates.size; true }
                        Key.DirectionUp -> { selected = (selected - 1 + candidates.size) % candidates.size; true }
                        Key.Tab -> { apply(candidates[selected.coerceIn(candidates.indices)]); true }
                        Key.Escape -> { dismissed = editor; candidates = emptyList(); true }
                        else -> false
                    }
                }, minLines = 1, maxLines = maxLines,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary), decorationBox = { field ->
                Box { if (editor.text.isEmpty()) Text(if (app == null) "输入远端消息，或键入 /" else if (compact) "输入指令，支持 / @ #" else "输入消息，可用 / @ #", color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1); field() }
            })

    }
}
