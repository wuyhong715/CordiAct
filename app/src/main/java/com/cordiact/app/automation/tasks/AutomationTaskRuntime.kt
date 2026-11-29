package com.cordiact.app.automation.tasks

import android.content.Context
import androidx.work.*
import com.cordiact.app.CordiActApplication
import com.cordiact.core.automation.*
import com.cordiact.core.conversation.*
import com.cordiact.core.plugin.PluginState
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.toolloop.*
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Root task execution, never impersonates a delegated parent session. */
class AutomationTaskRuntime(private val app: CordiActApplication) {
    // Acquire before reading snapshots or recovering RUNNING entries. Retain for process life;
    // deleting the lease file would break ownership by allowing a different inode to be locked.
    private val ownedStore = run {
        val lease = AutomationExecutionLease.acquire(File(app.filesDir, "automation/tasks-v1.lease"))
        try {
            val store = AutomationService(File(app.filesDir, "automation/tasks-v1.json"))
            store.recoverInterrupted()
            lease to store
        } catch (error: Throwable) { lease.close(); throw error }
    }
    val service = ownedStore.second
    private val draining = kotlinx.coroutines.sync.Mutex()
    private val active = ConcurrentHashMap<String, String>()
    private val sessionLocks = ConcurrentHashMap<String, Any>()

    fun kick() { AutomationTaskScheduling.kick(app) }
    fun cancel(workspaceId: String, runId: String): AutomationRun? {
        val result = service.cancel(workspaceId, runId)
        active[runId]?.let(app.turnService::cancelTurn)
        return result
    }
    fun enabled(workspaceId: String): Boolean = app.pluginManagerService().inventory(workspaceId).any {
        it.spec.id == TASK_PLUGIN_ID && it.state == PluginState.ENABLED && it.workspaceEnabled != false
    }

    suspend fun drain() = withContext(Dispatchers.IO) {
        if (!draining.tryLock()) return@withContext
        try {
        val workspaces = app.workspaceManager.list(false)
        service.enqueueDue { id -> workspaces.any { it.id == id } && enabled(id) }
        val deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(8)
        var moreQueued = false
        runLoop@ for (workspace in workspaces) {
            if (!enabled(workspace.id)) continue
            for (candidate in service.runs(workspace.id).filter { it.state == TaskRunState.QUEUED }.sortedBy { it.createdAt }) {
                if (System.currentTimeMillis() >= deadline) { moreQueued = true; break@runLoop }
                ensureActive()
                val run = service.claim(candidate.id) ?: continue
                val sessionId = requireNotNull(run.sessionId)
                runInterruptible {
                    synchronized(sessionLocks.getOrPut(sessionId) { Any() }) { execute(run) }
                }
            }
        }
        if (moreQueued) AutomationTaskScheduling.kick(app)
        } finally { draining.unlock() }
    }

    private fun execute(run: AutomationRun) {
        val task = run.taskSnapshot
        val sessionId = run.sessionId
        try {
            publishPresence(run.id, com.cordiact.core.jobs.ExecutionPhase.PREPARING)
            requireNotNull(sessionId)
            check(service.runs(run.workspaceId, run.taskId).any { it.id == run.id && it.state == TaskRunState.RUNNING }) { "运行已取消" }
            check(enabled(run.workspaceId)) { "自动化插件已停用" }
            check(app.workspaceManager.list(false).any { it.id == run.workspaceId }) { "工作区不可用或已归档" }
            val existing = app.sessions.getSession(sessionId)
            val session = if (task.destination == TaskDestination.EXISTING_SESSION) {
                requireNotNull(existing) { "目标会话已删除" }.also {
                    check(it.workspaceId == run.workspaceId && it.archivedAtMillis == null && it.depth == 0) { "目标会话不属于工作区、已归档或非用户会话" }
                    check(!app.turnService.isTurnActive(sessionId)) { "目标会话正在运行，请稍后重试" }
                }
            } else existing?.also {
                check(it.workspaceId == run.workspaceId && it.archivedAtMillis == null) { "预约会话不可用" }
            } ?: com.cordiact.app.conversation.WorkspaceConversationFactory(app)
                .create(run.workspaceId, "自动化 · ${task.name}", allocatedId = sessionId).session
            val available = app.workspaceModels(run.workspaceId)
            val seed = com.cordiact.app.experience.composer.ComposerDraftStore(app).load(session.id)
            val selected = com.cordiact.app.model.ConversationModelSelectionStore(app).forSession(session.id) ?: seed.model
            val model = available.firstOrNull { it.id == selected && it.supportsStreaming }?.id
                ?: available.firstOrNull { it.supportsStreaming && !com.cordiact.app.experience.settings.WorkspaceConnections.isScopedModel(it.id.providerId) }?.id
                ?: error("没有可执行的模型，请先配置模型")
            val security = app.credentialVaultRuntime.newSecurityContext(run.workspaceId, sessionId, model.providerId, model.modelId)
            val projects = app.conversationCatalog.sessionProjects
            val project = projects.captureTurn(run.workspaceId, sessionId)
            fun checkProject() = projects.withExpected(run.workspaceId, sessionId, project?.selection) {}
            val context = ToolInvocationContext(workspaceId = run.workspaceId, sessionId = sessionId,
                modelProviderId = model.providerId, modelId = model.modelId, securityContext = security,
                projectSelection = project?.selection)
            val loop = ToolLoopPlugin(
                ToolLoopLimits(
                    maxRounds = task.maxToolRounds,
                    maxResultChars = app.contextPolicy.maxInlineToolChars,
                    foldToolResultsAfter = app.contextPolicy.foldAfterRounds,
                ),
                gate = app.toolOutputGate,
            ).also { it.onEnable() }
            val timeout = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
            active[run.id] = sessionId
            val expired = java.util.concurrent.atomic.AtomicBoolean(false)
            val timer = timeout.schedule({ expired.set(true); app.turnService.cancelTurn(sessionId) }, task.maxDurationMinutes.coerceAtMost(8).toLong(), TimeUnit.MINUTES)
            try {
                // Tool definitions and dispatch both retain the normal workspace and approval gates.
                publishPresence(run.id, com.cordiact.core.jobs.ExecutionPhase.MODEL)
                val outcome = app.turnService.runTurnToCompletion(sessionId, model, task.prompt,
                    app.automationToolSpecs(run.workspaceId, model).filterNot { it.name == "automation_tasks" }, loop,
                    ToolDispatcher { ctx, call ->
                        check(!expired.get() && service.runs(run.workspaceId, run.taskId).any { it.id == run.id && it.state == TaskRunState.RUNNING }) { "运行已结束，拒绝后续工具调用" }
                        checkProject()
                        val dispatchToken = requireNotNull(service.beginTool(run.id)) { "运行已结束" }
                        publishPresence(run.id, com.cordiact.core.jobs.ExecutionPhase.TOOL)
                        try {
                            app.approvalGateway.observeWaiting({ waiting ->
                                publishPresence(run.id, if (waiting) com.cordiact.core.jobs.ExecutionPhase.WAITING_USER
                                    else com.cordiact.core.jobs.ExecutionPhase.TOOL)
                            }) { app.automationToolDispatcher().dispatch(ctx, call) }.also {
                                check(service.completeTool(run.id, dispatchToken)) { "工具边界回执不匹配" }
                            }
                        }
                        finally {
                            // Preserve unresolved token on a throwing dispatch. Never pretend MODEL
                            // was reached or replace the original dispatch error with a UI error.
                            runCatching {
                                if (service.runs(run.workspaceId, run.taskId).firstOrNull { it.id == run.id }
                                        ?.executionCheckpoint?.pendingToolToken == null)
                                    publishPresence(run.id, com.cordiact.core.jobs.ExecutionPhase.MODEL)
                            }.onFailure { android.util.Log.w("AutomationTaskRuntime", "Stage refresh failed", it) }
                        }
                    }, context,
                    parameters = com.cordiact.core.conversation.GenerationParameters(reasoningEffort = seed.effort),
                    systemContext = listOfNotNull("此轮来源为自动化任务。沿用当前执行权限，禁止递归调度。", project?.modelContext()).joinToString("\n\n"),
                    sourceMetadataJson = org.json.JSONObject().put("source", "automation").put("taskId", task.id).put("runId", run.id)
                        .apply { project?.let { put("project_context", org.json.JSONObject(it.receipt())) } }.toString(),
                    maySendRound = { checkProject(); true })
                when {
                    expired.get() -> service.finish(run.id, TaskRunState.FAILED, "达到后台任务时长上限（本地执行最多8分钟）")
                    outcome is ToolLoopOutcome.Completed -> service.finish(run.id, TaskRunState.SUCCEEDED, summary = outcome.text)
                    outcome is ToolLoopOutcome.Stopped -> service.finish(run.id, TaskRunState.FAILED, outcome.reason.name, outcome.lastText)
                }
            } finally {
                timer.cancel(false); timeout.shutdownNow(); active.remove(run.id); loop.onDisable()
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            sessionId?.let(app.turnService::cancelTurn)
            service.finish(run.id, TaskRunState.INTERRUPTED, "系统停止后台工作，未自动重放")
            throw error
        } catch (error: InterruptedException) {
            sessionId?.let(app.turnService::cancelTurn)
            service.finish(run.id, TaskRunState.INTERRUPTED, "系统停止后台工作，未自动重放")
            throw error
        } catch (error: Exception) {
            service.finish(run.id, TaskRunState.FAILED, error.message?.take(500) ?: error.javaClass.simpleName)
        } finally { clearPresence(run.id) }
    }

    private val presence = java.util.concurrent.ConcurrentHashMap<String, com.cordiact.core.jobs.ExecutionPresence>()
    @Synchronized private fun publishPresence(id: String, phase: com.cordiact.core.jobs.ExecutionPhase) {
        val stage = when (phase) {
            com.cordiact.core.jobs.ExecutionPhase.PREPARING -> TaskExecutionStage.PREPARING
            com.cordiact.core.jobs.ExecutionPhase.MODEL -> TaskExecutionStage.MODEL
            com.cordiact.core.jobs.ExecutionPhase.TOOL -> TaskExecutionStage.TOOL
            com.cordiact.core.jobs.ExecutionPhase.WAITING_USER -> TaskExecutionStage.WAITING_USER
            com.cordiact.core.jobs.ExecutionPhase.STOPPING -> null
        }
        if (stage != null && !service.executionStage(id, stage)) return
        presence[id] = com.cordiact.core.jobs.ExecutionPresence(id, phase)
        // Scheduled agent reasoning has no generic dataSync FGS entitlement. Stay honest:
        // WorkManager owns the execution window; this is only a user-facing projection.
        runCatching { com.cordiact.app.service.ExecutionPresenceHost.replace(app, "automation", presence.values.toList()) }
            .onFailure { android.util.Log.w("AutomationTaskRuntime", "Task notification unavailable", it) }
    }
    @Synchronized private fun clearPresence(id: String) {
        presence.remove(id)
        runCatching { com.cordiact.app.service.ExecutionPresenceHost.replace(app, "automation", presence.values.toList()) }
            .onFailure { android.util.Log.w("AutomationTaskRuntime", "Task notification cleanup failed", it) }
    }

    fun interruptActive() {
        active.toMap().forEach { (id, session) ->
            app.turnService.cancelTurn(session)
            service.finish(id, TaskRunState.INTERRUPTED, "Android 后台工作被系统停止；未自动重放可能含副作用的运行")
        }
    }
}

/** Best-effort clock wake plus a persistent watchdog; no exact-alarm permission. */
object AutomationTaskScheduling {
    private const val PERIODIC = "automation-watchdog-v1"
    private const val MANUAL = "automation-kick-v1"
    private const val PREFS = "automation-wake-v1"
    fun install(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<AutomationTaskWorker>(15, TimeUnit.MINUTES).build())
        kick(context)
    }
    fun kick(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(MANUAL, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<AutomationTaskWorker>().build())
    }
    @Synchronized fun plan(context: Context, at: Long?) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = prefs.getString("name", null)
        val name = at?.let { "automation-wake-$it" }
        if (old != null && old != name) WorkManager.getInstance(context).cancelUniqueWork(old)
        if (name == null) { prefs.edit().remove("name").apply(); return }
        prefs.edit().putString("name", name).apply()
        WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<AutomationTaskWorker>()
                .setInitialDelay((at - System.currentTimeMillis()).let { if (it <= 0) TimeUnit.MINUTES.toMillis(15) else it }, TimeUnit.MILLISECONDS).build())
    }
    @Synchronized fun consuming(context: Context) {
        // The previous wake is no longer a future alarm. Do not cancel this running worker.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("name").apply()
    }
}

class AutomationTaskWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private var runtime: AutomationTaskRuntime? = null
    override suspend fun doWork(): Result {
        return try {
            val app = applicationContext as CordiActApplication
            val tasks = app.automationTasks.also { runtime = it }
            AutomationTaskScheduling.consuming(app)
            tasks.drain()
            AutomationTaskScheduling.plan(app, tasks.service.nextWakeAt())
            Result.success()
        } catch (error: CancellationException) { runtime?.interruptActive(); throw error }
        catch (_: Exception) { Result.failure() } // fail closed: a damaged store is never replaced with empty data
    }
}
