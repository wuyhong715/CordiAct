package com.cordiact.app.experience

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.cordiact.core.goal.GoalState
import com.cordiact.core.goal.WorkspaceGoal
import com.cordiact.core.goal.WorkspaceGoals

internal val GoalState.label: String
    get() = when (this) {
        GoalState.ACTIVE -> "进行中"
        GoalState.PAUSED -> "已暂停"
        GoalState.COMPLETED -> "已完成"
        GoalState.ARCHIVED -> "已归档"
    }

@Composable
internal fun WorkspaceGoalDialog(
    goal: WorkspaceGoal?,
    sessionId: String,
    evidence: List<String>,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
    onTransition: (GoalState) -> Unit,
    onLink: () -> Unit,
) {
    var editing by rememberSaveable(goal?.id, goal?.revision) { mutableStateOf(false) }
    var archiving by rememberSaveable(goal?.id, goal?.revision) { mutableStateOf(false) }
    var objective by rememberSaveable(goal?.id, goal?.revision) { mutableStateOf(goal?.objective.orEmpty()) }
    val showInput = editing || goal == null && !busy && error == null
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (archiving) "归档目标？" else "工作区目标") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
                when {
                    archiving -> Text("归档后可以为工作区设置新目标。")
                    busy && goal == null -> Text("正在读取目标…")
                    showInput -> OutlinedTextField(
                        value = objective,
                        onValueChange = { objective = it.take(WorkspaceGoals.MAX_OBJECTIVE_LENGTH) },
                        label = { Text("目标描述") },
                        enabled = !busy,
                        minLines = 2,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    goal != null -> {
                        Text(goal.state.label, style = MaterialTheme.typography.labelLarge)
                        SelectionContainer { Text(goal.objective, style = MaterialTheme.typography.bodyMedium) }
                        Text(if (sessionId in goal.sessionIds) "已关联当前会话" else "当前会话尚未关联",
                            style = MaterialTheme.typography.bodySmall)
                        evidence.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                        if (goal.state != GoalState.COMPLETED) {
                            if (sessionId !in goal.sessionIds) {
                                TextButton(onClick = onLink, enabled = !busy) { Text("关联当前会话") }
                            }
                            val next = if (goal.state == GoalState.PAUSED) GoalState.ACTIVE else GoalState.PAUSED
                            TextButton(onClick = { onTransition(next) }, enabled = !busy) {
                                Text(if (next == GoalState.ACTIVE) "恢复目标" else "暂停目标")
                            }
                            TextButton(onClick = { onTransition(GoalState.COMPLETED) }, enabled = !busy) { Text("标为完成") }
                            TextButton(onClick = { editing = true }, enabled = !busy) { Text("编辑目标") }
                        }
                        TextButton(onClick = { archiving = true }, enabled = !busy) { Text("归档目标") }
                    }
                }
            }
        },
        confirmButton = {
            when {
                archiving -> TextButton(onClick = { onTransition(GoalState.ARCHIVED) }, enabled = !busy) { Text("归档") }
                showInput -> TextButton(onClick = { onSave(objective) }, enabled = !busy && objective.isNotBlank()) { Text("保存") }
                else -> TextButton(onClick = onDismiss, enabled = !busy) { Text("关闭") }
            }
        },
        dismissButton = {
            if (archiving || showInput) TextButton(onClick = {
                when {
                    archiving -> archiving = false
                    editing -> editing = false
                    else -> onDismiss()
                }
            }, enabled = !busy) { Text("取消") }
        },
    )
}
