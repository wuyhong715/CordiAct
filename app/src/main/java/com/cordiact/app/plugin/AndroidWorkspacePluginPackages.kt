package com.cordiact.app.plugin

import com.cordiact.app.CordiActApplication
import com.cordiact.core.plugin.ExtensionPackageRecord
import com.cordiact.core.plugin.ManagedPlugin
import com.cordiact.core.plugin.PluginInventoryEntry
import com.cordiact.core.plugin.PluginOrigin
import com.cordiact.core.plugin.PluginState
import com.cordiact.core.plugin.SignedCatalogObservation
import com.cordiact.core.plugin.WorkspacePackageRuntime
import com.cordiact.core.plugin.phase
import com.cordiact.core.plugin.toUnifiedPluginManifest
import java.util.concurrent.CancellationException

internal class AndroidWorkspacePluginPackages(private val app: CordiActApplication) {
    private val extensionPackageStore = lazy { com.cordiact.app.plugin.AndroidExtensionPackageStore(app) }
    private val signedCatalogPolicy by lazy { runCatching { com.cordiact.app.plugin.AndroidSignedCatalogAccess.fromApk(app) } }
    internal val signedCatalogAccess get() = signedCatalogPolicy.getOrNull()
    internal val signedCatalogPolicyInvalid get() = signedCatalogPolicy.isFailure
    private val userCatalogStorage = lazy {
        runCatching { com.cordiact.app.plugin.AndroidUserCatalogs(app.noBackupFilesDir, signedCatalogAccess?.sources.orEmpty()) }
    }
    internal val userSignedCatalogs get() = userCatalogStorage.value.getOrNull()
    internal val userSignedCatalogsInvalid get() = userCatalogStorage.value.isFailure || userSignedCatalogs?.uncertain == true
    private val workspacePackageRuntime = lazy {
        app.conversationCatalog.workspacePackageRuntime(com.cordiact.app.sandbox.AndroidPackageScriptRuntime(app), app.workspaceConnections::retirePackage)
    }
    @Volatile var bundledDiagnosticPlugins: List<ManagedPlugin> = emptyList()

    /** Passive management inventory scoped to the caller's validated workspace. */
    internal fun inventory(workspaceId: String): List<PluginInventoryEntry> {
        if (app.workspaceManager.findSessionWorkspace(workspaceId) == null) return emptyList()
        val records = try {
            extensionPackageStore.value.readExistingForDiagnostics(workspaceId).orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return emptyList()
        }
        if (app.workspaceManager.findSessionWorkspace(workspaceId) == null) return emptyList()
        return records.filter { it.workspaceId == workspaceId }.map { record ->
            val manifest = record.toUnifiedPluginManifest()
            val runtime = observeRuntime(record)
            PluginInventoryEntry(
                spec = manifest.toPluginSpec(), origin = PluginOrigin.USER_INSTALLED,
                state = if (record.enableIntent) PluginState.ENABLED else PluginState.DISABLED,
                readOnlyReason = PluginInventoryEntry.ReadOnlyReason.WORKSPACE_MANAGED,
                workspaceId = workspaceId, workspaceEnabled = record.enableIntent, runtimePhase = runtime.status.phase(),
            )
        }
    }

    internal fun readPluginDiagnostics(workspaceId: String, isSelected: () -> Boolean): com.cordiact.core.plugin.PluginDiagnosticSnapshot =
        com.cordiact.core.plugin.PluginDiagnostics(
            isCurrentWorkspace = { id -> isSelected() && app.workspaceManager.findSessionWorkspace(id) != null },
            readExistingPackages = { id -> extensionPackageStore.value.readExistingForDiagnostics(id) },
            observePackageRuntime = ::observeRuntime,
            bundled = bundledDiagnosticPlugins,
            signedObservation = {
                val stored = userCatalogStorage.takeIf { it.isInitialized() }?.value
                val users = stored?.getOrNull()
                if (signedCatalogPolicyInvalid || stored?.isFailure == true || users?.uncertain == true) SignedCatalogObservation.invalidPolicy()
                else {
                    val directories = listOfNotNull(signedCatalogAccess) + users?.directories?.value.orEmpty().map { it.access }
                    SignedCatalogObservation.combine(directories.map { directory ->
                        directory.sources.mapTo(hashSetOf()) { it.id } to directory.diagnosticObservation()
                    })
                }
            },
            globalMcpObservation = {
                app.pluginLifecycle.manager.observeMcpDiagnostics(app.pluginLifecycle.store::readExistingMcpDiagnostics)
            },
        ).snapshot(workspaceId)

    private fun observeRuntime(record: ExtensionPackageRecord): WorkspacePackageRuntime.Observation =
        if (workspacePackageRuntime.isInitialized()) workspacePackageRuntime.value.observation(record)
        else WorkspacePackageRuntime.Observation(WorkspacePackageRuntime.Status.INACTIVE)

    val workspacePackages by lazy {
        com.cordiact.core.plugin.WorkspaceExtensionPackages(
            installer = com.cordiact.core.plugin.ExtensionPackageInstaller(
                extensionPackageStore.value,
                // A malformed shipped policy cannot reveal which names it meant to reserve. Deny new local admissions.
                reservedSourceId = { id -> signedCatalogPolicyInvalid || userSignedCatalogsInvalid ||
                    signedCatalogAccess?.reserves(id) == true || userSignedCatalogs?.reserves(id) == true },
                signedCatalogProvider = { signedCatalogAccess?.catalog() },
                signedCatalogBySource = { sourceId ->
                    if (signedCatalogPolicyInvalid) null else {
                        signedCatalogAccess?.takeIf { it.ownsSource(sourceId) }?.catalog() ?: userSignedCatalogs?.catalogForSource(sourceId)
                    }
                },
                openedSignedCatalogs = {
                    listOfNotNull(signedCatalogAccess?.catalog()) + userSignedCatalogs?.directories?.value.orEmpty().mapNotNull { it.access.catalog() }
                },
            ),
            profileForLiveWorkspace = { id ->
                app.workspaceManager.findSessionWorkspace(id)?.let { app.credentialVaultRuntime.profileStore.profileFor(id) }
            },
            reservedPackageIds = setOf(com.cordiact.app.plugin.BundledDeclarativePackages.manifest.id),
            runtime = workspacePackageRuntime.value,
        )
    }

    internal fun approveUserCatalogImport(page: com.cordiact.core.plugin.WorkspaceExtensionPackages.Page,
        candidate: com.cordiact.app.plugin.AndroidUserCatalogs.Candidate): com.cordiact.core.plugin.WorkspaceExtensionPackages.CatalogConfigurationChange {
        check(!signedCatalogPolicyInvalid)
        val store = checkNotNull(userSignedCatalogs)
        return page.approveCatalogConfiguration(validate = {
            fun claims(id: String) = candidate.sources.any { id.startsWith(it.packagePrefix) }
            check(!claims(com.cordiact.app.plugin.BundledDeclarativePackages.manifest.id)) { "CATALOG_SOURCE_CONFLICT" }
            check(app.workspaceManager.list(includeArchived = true).none { workspace ->
                extensionPackageStore.value.list(workspace.id).any { it.sourceReceipt == null && claims(it.manifest.id) }
            }) { "CATALOG_SOURCE_CONFLICT" }
        }) { store.add(candidate) }
    }

    internal fun approveUserCatalogRemoval(page: com.cordiact.core.plugin.WorkspaceExtensionPackages.Page,
        directory: com.cordiact.app.plugin.AndroidUserCatalogs.Directory): com.cordiact.core.plugin.WorkspaceExtensionPackages.CatalogConfigurationChange {
        val store = checkNotNull(userSignedCatalogs)
        return page.approveCatalogConfiguration(allowReadOnly = true) { store.remove(directory) }
    }
}
