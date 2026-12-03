package com.cordiact.app.experience

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.cordiact.app.CordiActApplication
import com.cordiact.app.experience.composer.ComposerState
import com.cordiact.app.remote.*
import com.cordiact.core.composer.WorkbenchCommand
import com.cordiact.core.goal.GoalState
import com.cordiact.core.goal.WorkspaceGoal
import com.cordiact.interaction.InteractionContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class WorkbenchCommandControls(
    val available: Set<WorkbenchCommand>,
    val planning: Boolean,
    val execute: (WorkbenchCommand, String) -> Boolean,
    val openGoal: () -> Unit,
)

@Composable
internal fun workbenchCommandControls(
    settingsApp: CordiActApplication,
    viewModel: ExperienceViewModel,
    state: ExperienceState,
    composer: ComposerState,
    saveableKey: String,
    tabWorkspace: String?,
    tabSession: String?,
    ownerPending: Boolean,
    sameLoadedOwner: () -> Boolean,
    newConversation: () -> Unit,
    onOpenDirectory: () -> Unit,
    openSession: (String) -> Unit,
): WorkbenchCommandControls {
    val commandScope = rememberCoroutineScope()
    val localCommands = setOf(WorkbenchCommand.HELP, WorkbenchCommand.NEW, WorkbenchCommand.RESUME,
        WorkbenchCommand.FORK, WorkbenchCommand.STATUS, WorkbenchCommand.TASKS, WorkbenchCommand.GOAL,
        WorkbenchCommand.GOAL_VIEW, WorkbenchCommand.MODEL, WorkbenchCommand.PLAN, WorkbenchCommand.DIFF) +
        listOfNotNull(WorkbenchCommand.STOP.takeIf { state.running })
    var localCommandResult by remember(saveableKey) { mutableStateOf<String?>(null) }
    var showGoal by remember(saveableKey) { mutableStateOf(false) }
    var goalBusy by remember(saveableKey) { mutableStateOf(false) }
    var goalError by remember(saveableKey) { mutableStateOf<String?>(null) }
    var currentGoal by remember(saveableKey) { mutableStateOf<WorkspaceGoal?>(null) }
    var goalEvidence by remember(saveableKey) { mutableStateOf(emptyList<String>()) }
    var legacyGoalDraft by remember(saveableKey) { mutableStateOf<Pair<String, String>?>(null) }
    legacyGoalDraft?.let { (original, body) ->
        fun rewrite(text: String) {
            if (sameLoadedOwner() && viewModel.composer.value.text == original) viewModel.composerController.text(text)
            legacyGoalDraft = null
        }
        AlertDialog(
            onDismissRequest = { legacyGoalDraft = null },
            title = { Text("/目标 已改为查看工作区目标") },
            text = { Text("把正文留在普通对话里，或改用 /goal 保存持久目标。") },
            confirmButton = { TextButton(onClick = { rewrite(body) }) { Text("改为普通消息") } },
            dismissButton = {
                if (body in setOf("pause", "resume", "done")) {
                    TextButton(onClick = { legacyGoalDraft = null }) { Text("保留草稿") }
                } else TextButton(onClick = { rewrite("/goal $body") }) { Text("改用 /goal") }
            },
        )
    }
    fun updateGoal(draft: String? = null, operation: () -> Unit = {}) {
        val workspace = tabWorkspace ?: return
        val session = tabSession ?: return
        if (!sameLoadedOwner() || state.archived || goalBusy) return
        showGoal = true
        goalBusy = true
        goalError = null
        commandScope.launch {
            try {
                val (goal, evidence, operationError) = withContext(Dispatchers.IO) {
                    val operationError = try {
                        operation()
                        null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        failure.message ?: "无法更新工作区目标"
                    }
                    val goal = settingsApp.workspaceGoals.current(workspace, session)
                    val evidence = goal?.let {
                        runCatching { workspaceGoalEvidence(settingsApp, it) }.getOrDefault(emptyList())
                    }.orEmpty()
                    Triple(goal, evidence, operationError)
                }
                if (sameLoadedOwner()) {
                    currentGoal = goal
                    goalEvidence = evidence
                    goalError = operationError
                    if (draft != null && operationError == null) viewModel.composerController.clearSubmittedText(session, draft)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (sameLoadedOwner()) goalError = failure.message ?: "无法读取工作区目标"
            } finally {
                goalBusy = false
            }
        }
    }
    if (showGoal && !ownerPending && !state.archived && tabWorkspace != null && tabSession != null) {
        WorkspaceGoalDialog(currentGoal, tabSession, goalEvidence, goalBusy, goalError,
            onDismiss = { showGoal = false },
            onSave = { text ->
                val shown = currentGoal
                updateGoal {
                    if (shown == null) settingsApp.workspaceGoals.create(tabWorkspace, tabSession, text)
                    else settingsApp.workspaceGoals.edit(shown, tabSession, text)
                }
            },
            onTransition = { next ->
                currentGoal?.let { shown -> updateGoal { settingsApp.workspaceGoals.transition(shown, tabSession, next) } }
            },
            onLink = {
                currentGoal?.let { shown -> updateGoal { settingsApp.workspaceGoals.link(shown, tabSession) } }
            },
        )
    }
    var planning by remember(saveableKey) { mutableStateOf(tabWorkspace != null && tabSession != null &&
        settingsApp.conversationCatalog.isPlanning(tabWorkspace, tabSession)) }
    localCommandResult?.let { result ->
        AlertDialog(onDismissRequest = { localCommandResult = null }, title = { Text("Cordi") },
            text = { androidx.compose.foundation.text.selection.SelectionContainer {
                Text(result, Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()))
            } }, confirmButton = { TextButton(onClick = { localCommandResult = null }) { Text("关闭") } })
    }
    fun localCommand(command: WorkbenchCommand, argument: String): Boolean {
        val workspace = tabWorkspace ?: return false
        val session = tabSession ?: return false
        if (!sameLoadedOwner() || state.archived) return false
        val validArgument = when (command) {
            WorkbenchCommand.PLAN -> argument in setOf("", "on", "off")
            WorkbenchCommand.TASKS -> argument.isBlank() || argument.startsWith("stop ")
            WorkbenchCommand.GOAL, WorkbenchCommand.GOAL_VIEW -> true
            else -> argument.isEmpty()
        }
        if (!validArgument) {
            viewModel.composerController.banner("参数用法 ${command.invocation} ${command.usage}")
            return false
        }
        when (command) {
            WorkbenchCommand.HELP -> {
                val context = InteractionContext(session, workspace)
                val registered = settingsApp.interactionService.commandCandidates(context).map { "/${it.name}" }
                val commands = localCommands.map { "${it.invocation} ${it.usage}  ${it.description}".trim() }
                localCommandResult = (commands + registered.filter { name -> localCommands.none { it.invocation == name } }).joinToString("\n")
            }
            WorkbenchCommand.NEW -> newConversation()
            WorkbenchCommand.RESUME -> onOpenDirectory()
            WorkbenchCommand.FORK -> viewModel.forkSession(session, workspace, null, openSession)
            WorkbenchCommand.STATUS -> localCommandResult = listOf(
                "Cordi · ${state.workspace?.name.orEmpty()}", state.sessions.firstOrNull { it.id == session }?.title.orEmpty(),
                composer.modelName, if (state.running) "回合运行中" else "当前无活动回合",
                if (planning) "只读计划模式" else "开发模式",
            ).filter(String::isNotBlank).joinToString("\n")
            WorkbenchCommand.GOAL, WorkbenchCommand.GOAL_VIEW -> {
                if (command == WorkbenchCommand.GOAL_VIEW && argument.isNotBlank()) {
                    legacyGoalDraft = composer.text to argument
                    return false
                }
                if (composer.attachments.isNotEmpty()) {
                    viewModel.composerController.banner("请移除附件后管理工作区目标")
                    return false
                }
                val next = when (argument) {
                    "pause" -> GoalState.PAUSED
                    "resume" -> GoalState.ACTIVE
                    "done" -> GoalState.COMPLETED
                    else -> null
                }
                updateGoal(composer.text) {
                    if (next != null) {
                        val goal = checkNotNull(settingsApp.workspaceGoals.current(workspace, session)) { "当前没有工作区目标" }
                        settingsApp.workspaceGoals.transition(goal, session, next)
                    } else if (argument.isNotBlank()) {
                        settingsApp.workspaceGoals.create(workspace, session, argument)
                    }
                }
                return false // Clear only the submitted draft, after the operation succeeds.
            }
            WorkbenchCommand.TASKS -> {
                val jobs = settingsApp.conversationCatalog.jobRegistry.list(session)
                    .sortedByDescending { it.startedAtMillis }
                val childRuns = settingsApp.conversationStore.runsOf(session).associateBy { it.sessionId }
                val children = settingsApp.conversationStore.listChildren(session).map { child ->
                    val run = childRuns[child.id]
                    val state = run?.state?.name?.lowercase() ?: "untracked"
                    "$state · ${run?.label?.takeIf(String::isNotBlank) ?: child.title.ifBlank { "子 Agent" }} · ${child.id.take(8)}"
                }
                val projectTask = settingsApp.conversationCatalog.projectChangeSets?.let { changes ->
                    runCatching {
                        val status = settingsApp.conversationCatalog.sessionProjects.status(workspace, session)
                        val task = status.selection?.let(changes::developmentStatus)?.task
                        task?.let {
                            val verification = it.latestVerification?.let { result ->
                                " · 验证 ${result.status.lowercase()}"
                            }.orEmpty()
                            "${it.state.name.lowercase()} · 项目任务 ${it.id.take(8)} · 剩余应用 ${it.applicationsRemaining}$verification"
                        }
                    }.getOrNull()
                }
                val taskArgument = argument.removePrefix("stop ").trim()
                if (argument.startsWith("stop ")) {
                    val targetJob = jobs.singleOrNull { it.id == taskArgument || it.id.startsWith(taskArgument) }
                    val targetChild = children.singleOrNull {
                        it.substringAfterLast("· ").trim().startsWith(taskArgument)
                    }
                    localCommandResult = when {
                        targetJob != null -> settingsApp.conversationCatalog.jobRegistry.kill(targetJob.id)?.let {
                            "已请求停止 ${it.label} · ${it.id.take(8)}"
                        } ?: "任务 ${targetJob.id.take(8)} 已结束或不可停止"
                        targetChild != null -> runCatching {
                            val childId = targetChild.substringAfterLast("· ").trim()
                            settingsApp.closeBackgroundChild(session, childId)
                            "已请求停止子 Agent $childId"
                        }.getOrElse { "无法停止子 Agent：${it.message ?: "任务已结束"}" }
                        else -> "未找到任务 $taskArgument"
                    }
                } else {
                    val rows = listOfNotNull(projectTask) + children + jobs.take(24).map { job ->
                        val progress = job.progressLine?.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
                        "${job.state.name.lowercase()} · ${job.label} · ${job.id.take(8)}$progress"
                    }
                    commandScope.launch {
                        val goal = withContext(Dispatchers.IO) {
                            runCatching { settingsApp.workspaceGoals.current(workspace, session) }.getOrNull()
                        }
                        if (sameLoadedOwner()) localCommandResult = (listOfNotNull(goal?.let {
                            "${it.state.label} · 目标 ${it.objective.lineSequence().first().take(100)}"
                        }) + rows).take(24).joinToString("\n").ifEmpty { "当前会话没有后台任务" }
                    }
                }
            }
            WorkbenchCommand.STOP -> viewModel.stop()
            WorkbenchCommand.MODEL -> viewModel.composerController.popover(com.cordiact.app.experience.composer.ComposerPopover.Model)
            WorkbenchCommand.PLAN -> {
                planning = when (argument) { "on" -> true; "off" -> false; else -> !planning }
                settingsApp.conversationCatalog.setPlanning(workspace, session, planning)
                localCommandResult = if (planning) "已开启计划模式。Cordi 可读取项目并提出计划。" else "已退出计划模式"
            }
            WorkbenchCommand.DIFF -> {
                commandScope.launch {
                    try {
                        val diff = withContext(Dispatchers.IO) {
                            val project = requireNotNull(settingsApp.conversationCatalog.sessionProjects.status(workspace, session).project) {
                                "请先绑定已导入的项目"
                            }
                            settingsApp.conversationCatalog.projectImports.exportChanges(project).decodeToString()
                        }
                        if (sameLoadedOwner()) localCommandResult = diff.ifBlank { "工作副本暂无改动" }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (sameLoadedOwner()) localCommandResult = error.message ?: "无法读取项目差异"
                    }
                }
            }
            else -> return false
        }
        return true
    }
    return WorkbenchCommandControls(localCommands, planning, ::localCommand) { updateGoal() }
}
