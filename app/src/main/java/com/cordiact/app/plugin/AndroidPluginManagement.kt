package com.cordiact.app.plugin

import android.util.Log
import com.cordiact.app.CordiActApplication
import com.cordiact.core.mcp.MCP_PLUGIN_ID
import com.cordiact.core.plugin.AuthoredPluginRuntime
import com.cordiact.core.plugin.ManagedPlugin
import com.cordiact.core.plugin.PluginControlPlane
import com.cordiact.core.plugin.PluginLifecycleException
import com.cordiact.core.plugin.PluginManagerService
import com.cordiact.core.plugin.PluginSpec
import com.cordiact.core.plugin.PluginState
import com.cordiact.mcp.client.HttpMcpClientFactory
import com.cordiact.mcp.client.McpPlugin
import com.cordiact.mcp.client.probeTools

internal class AndroidPluginManagement(
    private val app: CordiActApplication,
    private val authoredRuntime: () -> AuthoredPluginRuntime,
    private val remoteCapabilityEnabled: (String, String) -> Boolean,
) {
    val packages = AndroidWorkspacePluginPackages(app)
    val sessionActions = AndroidSessionPluginActions(app, authoredRuntime)
    val toolOwners by lazy {
        PluginControlPlane(
            globalRecord = app.pluginLifecycle.manager::get,
            workspacePackageState = { owner ->
                packages.workspacePackages.scopedOwnerState(owner.pluginId, checkNotNull(owner.workspaceId), owner.sessionId)
            },
            sessionTrialState = { owner -> PluginState.ENABLED.takeIf { authoredRuntime().isActive(owner) } },
        )
    }

    /**
     * Live user-installed plugins, keyed by plugin id.
     *
     * Needed because "which tools does this plugin publish" is a question about the live object,
     * not about the durable record, and the inventory answers it for the user and the model.
     */
    private val userPlugins = java.util.concurrent.ConcurrentHashMap<String, McpPlugin>()

    /**
     * Build the management service lazily: it needs the lifecycle manager (created earlier) and
     * the live plugin map (filled by [restoreUserPlugins] and by installs).
     */
    private val builtinCapabilityInventory by lazy {
        val settings = com.cordiact.app.settings.CapabilitySettingsStore(app)
        val readiness = com.cordiact.app.settings.AutomationReadiness(app, app.automationRuntime)
        com.cordiact.app.plugin.BuiltinCapabilityInventory(app.conversationCatalog.toolRegistry, settings::enabled, readiness::probe)
    }

    fun hasPluginCapabilityConsent(workspaceId: String, capability: String): Boolean {
        if (com.cordiact.app.remote.builtinRemoteConnectors.any { it.capability == capability }) {
            return remoteCapabilityEnabled(workspaceId, capability)
        }
        val records = app.pluginLifecycle.manager.all().filter {
            com.cordiact.core.settings.WorkspaceCapabilityPolicy.capabilityFor(it.spec.id) == capability
        }
        return records.isNotEmpty() && records.all { record ->
            app.pluginLifecycle.store.workspaceConsents(workspaceId, record.spec.id).containsAll(record.spec.requestedCapabilities)
        }
    }

    /** Settings-only consent entry point; never called by model/plugin-manager tools. */
    fun setPluginCapabilityConsent(workspaceId: String, capability: String, enabled: Boolean) {
        require(app.workspaceManager.get(workspaceId) != null) { "WORKSPACE_UNAVAILABLE" }
        app.pluginLifecycle.manager.all().filter {
            com.cordiact.core.settings.WorkspaceCapabilityPolicy.capabilityFor(it.spec.id) == capability
        }.forEach { app.pluginLifecycle.store.setWorkspaceConsent(workspaceId, it.spec.id, enabled) }
    }

    private val managerService by lazy {
        AndroidPluginManagerService(
            bundledInventory = builtinCapabilityInventory::entries,
            workspaceProjection = builtinCapabilityInventory::project,
            manager = app.pluginLifecycle.manager,
            publishedTools = { pluginId -> userPlugins[pluginId]?.publishedTools()?.keys?.sorted().orEmpty() },
            workspacePackages = packages::inventory,
            onSpecInstalled = ::installUserPlugin,
            probeMcp = { config ->
                val credential = com.cordiact.app.settings.McpCredentialStore(app).readForExecution(config.serverName)
                HttpMcpClientFactory.probeTools(config, credential)
            },
            afterRemoved = { id ->
                if (id.startsWith("$MCP_PLUGIN_ID.")) {
                    userPlugins.remove(id)
                    com.cordiact.app.settings.McpCredentialStore(app).set(id.removePrefix("$MCP_PLUGIN_ID."), null)
                }
            },
        )
    }

    fun pluginManagerService(): PluginManagerService = managerService

    /**
     * Install one user plugin: construct it, register it, enable it, and remember the live object.
     *
     * @return false when this build cannot construct the plugin, so the manager can report
     *   "unsupported" instead of leaving a half-installed record.
     */
    private fun installUserPlugin(spec: PluginSpec): Boolean {
        if (!spec.id.startsWith(MCP_PLUGIN_ID)) return false
        val plugin = try {
            createMcpPlugin(spec)
        } catch (failure: Exception) {
            Log.e(TAG, "Cannot construct plugin ${spec.id}", failure)
            return false
        }
        return try {
            app.pluginLifecycle.manager.register(plugin)
            userPlugins[spec.id] = plugin
            app.pluginLifecycle.manager.enable(spec.id)
            true
        } catch (failure: Exception) {
            Log.e(TAG, "Installing plugin ${spec.id} failed", failure)
            userPlugins.remove(spec.id)
            runCatching { plugin.onDisable() }
            runCatching { app.pluginLifecycle.manager.uninstall(spec.id) }
            false
        }
    }

    /**
     * Bring back whatever the user installed in an earlier process.
     *
     * Order matters: bundled plugins register first so a user plugin's declared dependencies
     * already exist, and a user plugin must never be able to claim a bundled id (the verifier
     * only trusts the APK catalog, and this path never registers as bundled).
     *
     * A plugin this build cannot host stays `FAILED` with a reason instead of disappearing, so
     * the settings screen can show it rather than silently losing the user's configuration.
     */
    fun restoreUserPlugins() {
        val report = try {
            app.pluginLifecycle.manager.rebuildUserPlugins { spec ->
                if (spec.id.startsWith(MCP_PLUGIN_ID)) {
                    createMcpPlugin(spec).also {
                        userPlugins[spec.id] = it
                    }
                } else {
                    null
                }
            }
        } catch (failure: Exception) {
            Log.e(TAG, "Restoring user plugins failed", failure)
            return
        }
        if (report.unsupported.isNotEmpty()) {
            Log.e(TAG, "User plugins this build cannot host: ${report.unsupported}")
        }
        if (report.pendingCleanup.isNotEmpty()) {
            Log.e(TAG, "User plugins still need cleanup: ${report.pendingCleanup}")
        }
    }

    fun registerAndEnableSystemPlugin(plugin: ManagedPlugin) {
        try {
            val current = app.pluginLifecycle.manager.registerBundledSystem(plugin)
            if (current.state != PluginState.ENABLED) {
                app.pluginLifecycle.manager.enable(plugin.spec.id)
            } else {
                // Rebind in-memory services after process recovery; hooks are required to be idempotent.
                plugin.onEnable()
            }
        } catch (failure: PluginLifecycleException) {
            Log.e(TAG, "Protected conversation plugin '${plugin.spec.id}' failed to start", failure)
        }
    }

    private fun createMcpPlugin(spec: PluginSpec): McpPlugin = McpPlugin(
        spec, app.conversationCatalog.toolRegistry, HttpMcpClientFactory,
        credentialProvider = { name -> com.cordiact.app.settings.McpCredentialStore(app).readForExecution(name) },
    )

    private companion object {
        const val TAG = "CordiActPluginHost"
    }
}
