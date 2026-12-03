package com.cordiact.app.plugin

import com.cordiact.app.CordiActApplication
import com.cordiact.app.plugin.AndroidAuthoredPluginInstallStore
import com.cordiact.core.plugin.AuthoredPluginDrafts
import com.cordiact.core.plugin.AuthoredPluginInstallations
import com.cordiact.core.plugin.AuthoredPluginInstalledRecord
import com.cordiact.core.plugin.AuthoredPluginReceipt
import com.cordiact.core.plugin.AuthoredPluginRuntime
import com.cordiact.core.plugin.AuthoredPluginTurn
import com.cordiact.core.security.AccessEnvelope
import com.cordiact.core.security.EffectiveSecurityProfile
import com.cordiact.interaction.InteractionContext

internal class AndroidSessionPluginActions(
    private val app: CordiActApplication,
    private val runtime: () -> AuthoredPluginRuntime,
) {
    private val authoredPluginDrafts by lazy { AuthoredPluginDrafts(app.workspaceFiles) }
    private val authoredPluginInstallations by lazy {
        AuthoredPluginInstallations(app.workspaceFiles, AndroidAuthoredPluginInstallStore(app))
    }

    /** Workspace plugin page: only private, verified saved trials can become a package candidate. */
    internal fun listSavedTrialsForPackage(workspaceId: String) = withPackageWorkspace(workspaceId) {
        authoredPluginInstallations.list(workspaceId)
    }

    internal fun readSavedTrialPackage(workspaceId: String, record: AuthoredPluginInstalledRecord) =
        withPackageWorkspace(workspaceId) {
            require(record.workspaceId == workspaceId)
            authoredPluginInstallations.previewSavedPackage(record)
        }

    private fun <T> withPackageWorkspace(workspaceId: String, read: () -> T): T {
        fun available() = app.workspaceManager.findSessionWorkspace(workspaceId) != null
        check(available()) { "PACKAGE_WORKSPACE_UNAVAILABLE" }
        return read().also { check(available()) { "PACKAGE_WORKSPACE_UNAVAILABLE" } }
    }

    /** Trusted workbench actions. The UI supplies only the currently open, persisted user session. */
    internal fun listSessionPluginDrafts(context: InteractionContext, cursor: String? = null) =
        withOpenPluginSession(context) { authoredPluginDrafts.list(context.workspaceId, cursor) }

    internal fun previewSessionPluginDraft(context: InteractionContext, pluginId: String) =
        withOpenPluginSession(context) { authoredPluginDrafts.preview(context.workspaceId, pluginId) }

    internal fun sessionPluginProfile(context: InteractionContext): EffectiveSecurityProfile =
        withOpenPluginSession(context) { app.credentialVaultRuntime.profileStore.profileFor(context.workspaceId) }

    /** Only the actual preview dialog may call this, after its explicit confirmation. */
    internal fun activateSessionPlugin(
        context: InteractionContext,
        confirmation: AuthoredPluginTurn,
        expectedProfile: EffectiveSecurityProfile,
        pluginId: String,
        sha256: String,
    ): AuthoredPluginReceipt {
        require(confirmation.matches(context.workspaceId, context.sessionId)) { "插件确认不属于该会话" }
        return runtime().activateForSession(confirmation, pluginId, sha256) {
            canConfirmPluginChange(context, expectedProfile)
        }
    }

    internal fun saveSessionPluginVersion(
        context: InteractionContext,
        confirmation: AuthoredPluginTurn,
        expectedProfile: EffectiveSecurityProfile,
        pluginId: String,
        sha256: String,
    ): AuthoredPluginInstalledRecord {
        require(confirmation.matches(context.workspaceId, context.sessionId)) { "插件确认不属于该会话" }
        return authoredPluginInstallations.saveConfirmed(confirmation, pluginId, sha256) {
            canConfirmPluginChange(context, expectedProfile)
        }
    }

    internal fun listWorkspacePluginVersions(context: InteractionContext) =
        withOpenPluginSession(context) { authoredPluginInstallations.list(context.workspaceId) }

    internal fun previewSavedPluginVersion(context: InteractionContext, record: AuthoredPluginInstalledRecord) =
        withOpenPluginSession(context) {
            require(record.workspaceId == context.workspaceId)
            authoredPluginInstallations.previewSaved(context.workspaceId, record.id, record.sha256, record.installationId)
        }

    internal fun activateSavedPluginVersion(
        context: InteractionContext,
        confirmation: AuthoredPluginTurn,
        expectedProfile: EffectiveSecurityProfile,
        record: AuthoredPluginInstalledRecord,
    ): AuthoredPluginReceipt {
        require(confirmation.matches(context.workspaceId, context.sessionId) && record.workspaceId == context.workspaceId)
        return runtime().activateSavedForSession(authoredPluginInstallations, confirmation, record.id, record.sha256, record.installationId) {
            canConfirmPluginChange(context, expectedProfile)
        }
    }

    internal fun removeSavedPluginVersion(
        context: InteractionContext, confirmation: AuthoredPluginTurn,
        expectedProfile: EffectiveSecurityProfile, expected: AuthoredPluginInstalledRecord,
    ) {
        require(confirmation.matches(context.workspaceId, context.sessionId) && expected.workspaceId == context.workspaceId)
        authoredPluginInstallations.removeConfirmed(confirmation, expected) { canConfirmPluginChange(context, expectedProfile) }
    }

    internal fun replaceSavedPluginVersion(
        context: InteractionContext, confirmation: AuthoredPluginTurn,
        expectedProfile: EffectiveSecurityProfile, expected: AuthoredPluginInstalledRecord, newSha256: String,
    ): AuthoredPluginInstalledRecord {
        require(confirmation.matches(context.workspaceId, context.sessionId) && expected.workspaceId == context.workspaceId)
        return authoredPluginInstallations.replaceConfirmed(confirmation, expected, newSha256) { canConfirmPluginChange(context, expectedProfile) }
    }

    private fun canConfirmPluginChange(context: InteractionContext, expectedProfile: EffectiveSecurityProfile): Boolean =
        app.isOpenPluginSession(context) && expectedProfile.workspaceId == context.workspaceId &&
            expectedProfile.accessEnvelope != AccessEnvelope.READ_ONLY &&
            app.credentialVaultRuntime.profileStore.profileFor(context.workspaceId) == expectedProfile

    internal fun listSessionPlugins(context: InteractionContext): List<AuthoredPluginReceipt> =
        withOpenPluginSession(context) { runtime().listForSession(context.workspaceId, context.sessionId) }

    private inline fun <T> withOpenPluginSession(context: InteractionContext, read: () -> T): T {
        requireOpenPluginSession(context)
        return read().also { requireOpenPluginSession(context) }
    }

    internal fun revokeSessionPlugin(context: InteractionContext, confirmation: AuthoredPluginTurn, receipt: AuthoredPluginReceipt) {
        require(confirmation.matches(context.workspaceId, context.sessionId)) { "插件确认不属于该会话" }
        requireOpenPluginSession(context)
        runtime().revokeConfirmed(confirmation, receipt)
    }

    private fun requireOpenPluginSession(context: InteractionContext) {
        require(app.isOpenPluginSession(context)) { "该会话已离开、归档或不可用" }
    }
}
