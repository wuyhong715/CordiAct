package com.cordiact.core.plugin

import com.cordiact.core.tool.ToolPluginStateLookup

/**
 * Routes each contribution owner to its lifecycle authority using the scope on the host-issued
 * registration. Each source owns its writes and cleanup. A missing scoped owner stays missing.
 */
class PluginControlPlane(
    private val globalRecord: (String) -> PluginRecord?,
    private val workspacePackageState: (PluginInstanceId) -> PluginState?,
    private val sessionTrialState: (PluginInstanceId) -> PluginState?,
) : ToolPluginStateLookup {
    override fun state(pluginId: String): PluginState? =
        globalRecord(pluginId)?.takeIf { it.spec.id == pluginId }?.let { record ->
            val runtime = record.runtimeStatus
            if (record.state == PluginState.ENABLED && runtime != null &&
                (runtime.id != PluginInstanceId(pluginId) || runtime.state != PluginInstanceState.ACTIVE)
            ) null else record.state
        }

    override fun scopedState(pluginId: String, workspaceId: String, sessionId: String?): PluginState? {
        val instance = PluginInstanceId(pluginId, workspaceId, sessionId)
        return when {
            pluginId.startsWith("pkg.") && sessionId == null -> workspacePackageState(instance)
            AuthoredPluginNames.isOwner(pluginId) && sessionId != null ->
                sessionTrialState(instance).takeIf { state(AUTHORED_PLUGIN_HOST_ID) == PluginState.ENABLED }
            else -> null
        }
    }
}

/** Passive, display-safe observation. It carries no configuration, action token or grant. */
data class PluginInstanceSnapshot(
    val instanceId: PluginInstanceId,
    val version: String?,
    val source: PluginSource,
    val target: PluginExecutionTarget,
    val desiredEnabled: Boolean?,
    val runtime: PluginRuntimePhase,
    val activationId: String? = null,
)

enum class PluginRuntimePhase {
    INACTIVE, WAITING, STARTING, ACTIVE, FAILED, CLEANUP_PENDING, TRUST_WITHDRAWN, UNKNOWN,
}

internal fun PluginInstanceState?.phase(): PluginRuntimePhase = when (this) {
    PluginInstanceState.DISABLED -> PluginRuntimePhase.INACTIVE
    PluginInstanceState.WAITING -> PluginRuntimePhase.WAITING
    PluginInstanceState.STARTING -> PluginRuntimePhase.STARTING
    PluginInstanceState.ACTIVE -> PluginRuntimePhase.ACTIVE
    PluginInstanceState.FAILED -> PluginRuntimePhase.FAILED
    null -> PluginRuntimePhase.UNKNOWN
}

fun WorkspacePackageRuntime.Status?.phase(): PluginRuntimePhase = when (this) {
    WorkspacePackageRuntime.Status.INACTIVE -> PluginRuntimePhase.INACTIVE
    WorkspacePackageRuntime.Status.STARTING -> PluginRuntimePhase.STARTING
    WorkspacePackageRuntime.Status.ACTIVE -> PluginRuntimePhase.ACTIVE
    WorkspacePackageRuntime.Status.FAILED -> PluginRuntimePhase.FAILED
    WorkspacePackageRuntime.Status.CLEANUP_PENDING -> PluginRuntimePhase.CLEANUP_PENDING
    WorkspacePackageRuntime.Status.TRUST_WITHDRAWN -> PluginRuntimePhase.TRUST_WITHDRAWN
    null -> PluginRuntimePhase.UNKNOWN
}
