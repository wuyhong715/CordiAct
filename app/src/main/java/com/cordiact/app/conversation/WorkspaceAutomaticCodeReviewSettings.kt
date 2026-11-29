package com.cordiact.app.conversation

import com.cordiact.interaction.INTERACTION_PLUGIN_ID
import java.util.UUID

/** A host-owned choice scoped to a workspace. Turning it on issues a new authorization. */
internal class WorkspaceAutomaticCodeReviewSettings(private val store: ConversationStorage) {
    fun authorization(workspaceId: String): String? =
        store.pluginSetting(workspaceId, INTERACTION_PLUGIN_ID, KEY)?.takeIf(TOKEN::matches)

    fun enabled(workspaceId: String): Boolean = authorization(workspaceId) != null

    fun setEnabled(workspaceId: String, enabled: Boolean) {
        val token = if (enabled) UUID.randomUUID().toString() else null
        store.putPluginSetting(workspaceId, INTERACTION_PLUGIN_ID, KEY, token)
    }

    private companion object {
        const val KEY = "automaticCodeReviewAuthorization"
        val TOKEN = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}
