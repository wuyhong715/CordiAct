package com.cordiact.core.plugin

import java.util.concurrent.CancellationException

/** Display-only snapshot. Nothing here can be passed back as an installation or operation token. */
data class PluginDiagnosticSnapshot(
    val workspaceId: String,
    val packages: WorkspacePackageDiagnostics,
    val bundled: List<BundledPluginDiagnostic>,
    val signedCatalog: SignedCatalogDiagnosticState? = null,
    val observedRootRevision: Long? = null,
    val globalMcp: McpPluginDiagnostics = McpPluginDiagnostics.Unavailable,
    val instances: List<PluginInstanceSnapshot> = emptyList(),
)

sealed interface WorkspacePackageDiagnostics {
    data object StorageNotCreated : WorkspacePackageDiagnostics
    data object StorageUnavailable : WorkspacePackageDiagnostics
    data class Entries(val items: List<WorkspacePackageDiagnostic>) : WorkspacePackageDiagnostics
}

data class WorkspacePackageDiagnostic(
    val id: String,
    val version: String,
    val format: ExtensionPackageArtifact.Format,
    val enableIntent: Boolean,
    val runtime: WorkspacePackageRuntime.Status?,
    /** Install-time receipt for this artifact; not a runtime, workspace or OS permission. */
    val approvedContributions: List<ExtensionPackageCapability>,
    val hasRollback: Boolean,
    val sourceReceipt: ExtensionPackageSourceReceipt? = null,
    val signedRelease: SignedReleaseDiagnostic? = null,
)

data class BundledPluginDiagnostic(val id: String, val version: String, val runtime: PluginInstanceState?)

sealed interface McpPluginDiagnostics {
    data object StorageNotCreated : McpPluginDiagnostics
    data object Unavailable : McpPluginDiagnostics
    data class Entries(val items: List<McpPluginDiagnostic>) : McpPluginDiagnostics

    companion object {
        const val MAX_ENTRIES = 256
        internal fun acceptsId(id: String) = id.matches(Regex("core\\.mcp\\.[a-z0-9_-]{1,32}"))
    }
}

/** Global installed connection, not its endpoint, config, workspace consent or credential. */
data class McpPluginDiagnostic(
    val id: String,
    val state: PluginState,
    val runtime: PluginInstanceState?,
    val version: String? = null,
    val activationId: String? = null,
)

/** Host supplies passive reads only; notably no lifecycle manager, credential or effect port. */
class PluginDiagnostics(
    private val isCurrentWorkspace: (String) -> Boolean,
    private val readExistingPackages: (String) -> List<ExtensionPackageRecord>?,
    private val packageRuntime: (ExtensionPackageRecord) -> WorkspacePackageRuntime.Status? = { null },
    private val bundled: List<ManagedPlugin>,
    private val globalMcpObservation: () -> McpPluginDiagnostics = { McpPluginDiagnostics.Unavailable },
    private val signedObservation: () -> SignedCatalogObservation? = { null },
    private val observePackageRuntime: ((ExtensionPackageRecord) -> WorkspacePackageRuntime.Observation)? = null,
) {
    fun snapshot(workspaceId: String): PluginDiagnosticSnapshot {
        check(workspaceId.isNotBlank() && isCurrentWorkspace(workspaceId)) { "PLUGIN_DIAGNOSTICS_WORKSPACE_UNAVAILABLE" }
        val trust = readObservation(signedObservation)
        check(isCurrentWorkspace(workspaceId)) { "PLUGIN_DIAGNOSTICS_WORKSPACE_UNAVAILABLE" }
        val instances = mutableListOf<PluginInstanceSnapshot>()
        val packages = try {
            val records = readExistingPackages(workspaceId)
            check(isCurrentWorkspace(workspaceId)) { "PLUGIN_DIAGNOSTICS_WORKSPACE_UNAVAILABLE" }
            if (records == null) WorkspacePackageDiagnostics.StorageNotCreated
            else {
                check(records.all { it.workspaceId == workspaceId })
                check(records.size <= ExtensionPackageStore.MAX_PER_WORKSPACE && records.distinctBy { it.manifest.id }.size == records.size)
                val observed = records.sortedBy { it.manifest.id }.map { record ->
                    val runtime = readObservation {
                        val observe = observePackageRuntime
                        if (observe != null) observe(record) else packageRuntime(record)?.let {
                            WorkspacePackageRuntime.Observation(it)
                        }
                    }
                    val manifest = record.toUnifiedPluginManifest()
                    val instance = PluginInstanceSnapshot(PluginInstanceId(manifest.id, workspaceId), manifest.version,
                        manifest.provenance.source, manifest.executionTarget, record.enableIntent, runtime?.status.phase(),
                        runtime?.activationId)
                    WorkspacePackageDiagnostic(record.manifest.id, record.manifest.version, record.artifact.format, record.enableIntent,
                        runtime?.status, record.grantedCapabilities.sortedBy(ExtensionPackageCapability::wireName),
                        record.previous != null, record.sourceReceipt, readObservation { trust?.release(record) }) to instance
                }
                instances += observed.map { it.second }
                WorkspacePackageDiagnostics.Entries(observed.map { it.first })
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            WorkspacePackageDiagnostics.StorageUnavailable
        }
        check(isCurrentWorkspace(workspaceId)) { "PLUGIN_DIAGNOSTICS_WORKSPACE_UNAVAILABLE" }
        val builtins = bundled.map { plugin ->
            val spec = plugin.spec
            val runtime = readObservation {
                (plugin as? RuntimeAwarePlugin)?.runtimeStatus()?.takeIf {
                    it.id == PluginInstanceId(spec.id)
                }
            }
            val manifest = spec.toUnifiedPluginManifest()
            instances += PluginInstanceSnapshot(PluginInstanceId(spec.id), spec.version,
                manifest.provenance.source, manifest.executionTarget, null, runtime?.state.phase(), runtime?.activationId)
            BundledPluginDiagnostic(spec.id, spec.version, runtime?.state)
        }.sortedBy { it.id }
        check(isCurrentWorkspace(workspaceId)) { "PLUGIN_DIAGNOSTICS_WORKSPACE_UNAVAILABLE" }
        val mcp = readObservation(globalMcpObservation) ?: McpPluginDiagnostics.Unavailable
        check(isCurrentWorkspace(workspaceId)) { "PLUGIN_DIAGNOSTICS_WORKSPACE_UNAVAILABLE" }
        if (mcp is McpPluginDiagnostics.Entries) {
            instances += mcp.items.map { row ->
                PluginInstanceSnapshot(PluginInstanceId(row.id), row.version, PluginSource.MCP,
                    PluginExecutionTarget.REMOTE_MCP, row.state == PluginState.ENABLED, row.runtime.phase(), row.activationId)
            }
        }
        return PluginDiagnosticSnapshot(workspaceId, packages, builtins, trust?.state, trust?.rootRevision,
            mcp, instances.sortedBy { it.instanceId.pluginId })
    }

    private fun <T> readObservation(read: () -> T?): T? = try { read() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null }
}
