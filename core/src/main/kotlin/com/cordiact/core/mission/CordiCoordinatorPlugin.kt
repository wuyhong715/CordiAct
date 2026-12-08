package com.cordiact.core.mission

import com.cordiact.core.plugin.ContextManagedPlugin
import com.cordiact.core.plugin.ContextPlugin
import com.cordiact.core.plugin.PluginContext
import com.cordiact.core.plugin.PluginKernel
import com.cordiact.core.plugin.PluginSpec
import com.cordiact.core.plugin.PluginToolContributions
import com.cordiact.core.plugin.RuntimeAwarePlugin

/**
 * Host-facing system plugin for the Mission control plane.
 *
 * The coordinator is intentionally injected. Android owns the durable adapter, while JVM tests
 * can use [InMemoryCordiCoordinator]. Keeping persistence outside this plugin prevents a plugin
 * from silently choosing its own storage or recovery semantics.
 */
class CordiCoordinatorPlugin(
    private val coordinator: CordiCoordinatorService,
    kernel: PluginKernel,
    tools: PluginToolContributions,
) : RuntimeAwarePlugin, CordiCoordinatorService {
    override val spec: PluginSpec = cordiCoordinatorPluginSpec()

    @Volatile
    private var activeContext: PluginContext? = null

    private val runtime = ContextManagedPlugin(spec, kernel, object : ContextPlugin {
        override fun start(context: PluginContext) {
            publishMissionTools(tools, context, coordinator)
            context.effect { activeContext = null }
            activeContext = context
        }
    })

    override fun onRegister() = runtime.onRegister()
    override fun onEnable() {
        // A durable record can be restored before this process has registered its instance.
        runtime.onRegister()
        runtime.onEnable()
    }
    override fun onDisable() = runtime.onDisable()
    override fun onUninstall() = runtime.onUninstall()
    override fun runtimeStatus() = runtime.runtimeStatus()

    private fun service(): CordiCoordinatorService {
        check(activeContext?.isContributionActive() == true) { "Cordi coordinator plugin is not enabled" }
        return coordinator
    }

    override fun createMission(request: MissionCreateRequest): Mission = service().createMission(request)
    override fun getMission(missionId: String): Mission? = service().getMission(missionId)
    override fun listMissions(workspaceId: String): List<Mission> = service().listMissions(workspaceId)
    override fun proposePlan(missionId: String, expectedRevision: Long, tasks: List<TaskDraft>): Mission =
        service().proposePlan(missionId, expectedRevision, tasks)
    override fun listTasks(missionId: String): List<Task> = service().listTasks(missionId)
    override fun getTask(taskId: String): Task? = service().getTask(taskId)
    override fun startMission(missionId: String, expectedRevision: Long): Mission =
        service().startMission(missionId, expectedRevision)
    override fun transitionMission(missionId: String, expectedRevision: Long, status: MissionStatus): Mission =
        service().transitionMission(missionId, expectedRevision, status)
    override fun claimTask(taskId: String, agentSessionId: String, leaseMillis: Long): TaskClaim =
        service().claimTask(taskId, agentSessionId, leaseMillis)
    override fun heartbeatTask(taskId: String, claim: TaskClaim, leaseMillis: Long): Task =
        service().heartbeatTask(taskId, claim, leaseMillis)
    override fun transitionTask(taskId: String, claim: TaskClaim, status: TaskStatus): Task =
        service().transitionTask(taskId, claim, status)
    override fun attachArtifact(taskId: String, claim: TaskClaim, artifactId: String): Task =
        service().attachArtifact(taskId, claim, artifactId)
    override fun publishArtifact(artifact: ArtifactRef): ArtifactRef = service().publishArtifact(artifact)
    override fun listArtifacts(missionId: String): List<ArtifactRef> = service().listArtifacts(missionId)
    override fun appendEvent(event: EventEnvelope): EventEnvelope = service().appendEvent(event)
    override fun events(missionId: String, afterSequence: Long): List<EventEnvelope> =
        service().events(missionId, afterSequence)
}
