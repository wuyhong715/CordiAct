package com.cordiact.app.experience

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.cordiact.app.CordiActApplication
import com.cordiact.core.mission.Mission
import com.cordiact.core.mission.MissionStatus

@Composable
internal fun MissionHomeDialog(
    app: CordiActApplication,
    workspaceId: String,
    onDismiss: () -> Unit,
) {
    val missions = remember(workspaceId) { app.missionCoordinator.listMissions(workspaceId) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Cordi 团队") },
        text = {
            if (missions.isEmpty()) {
                Text("当前工作区还没有 Mission。向 Cordi 描述一个目标后，复杂任务会在这里显示。")
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(missions, key = Mission::id) { mission ->
                        MissionSummary(mission)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun MissionSummary(mission: Mission) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(mission.mode.name.lowercase().replaceFirstChar(Char::uppercase))
            Text(mission.status.label())
        }
        Text(mission.objective, modifier = Modifier.padding(top = 4.dp))
        Text(
            "revision ${mission.revision} · ${mission.budget.maxAgents} agents · ${mission.budget.maxConcurrentTasks} concurrent tasks",
            style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 4.dp),
        )
        HorizontalDivider(Modifier.padding(top = 10.dp))
    }
}

private fun MissionStatus.label(): String = when (this) {
    MissionStatus.DRAFT -> "草稿"
    MissionStatus.PLANNED -> "已计划"
    MissionStatus.RUNNING -> "运行中"
    MissionStatus.REVIEW -> "待审查"
    MissionStatus.SUCCEEDED -> "已完成"
    MissionStatus.FAILED -> "失败"
    MissionStatus.CANCELLED -> "已取消"
    MissionStatus.BLOCKED -> "已阻塞"
}
