package com.cordiact.app.conversation

import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.plugin.ExtensionPackageRecord
import com.cordiact.core.plugin.PackageAgentContributions.SessionPresetRef
import org.json.JSONObject
import java.util.UUID

internal class AndroidSessionPackagePresets(private val store: ConversationStorage) {
    @Synchronized
    fun openPublication(record: ExtensionPackageRecord): String =
        store.pluginSetting(record.workspaceId, key(record), PUBLICATION) ?: UUID.randomUUID().toString().also {
            store.putPluginSetting(record.workspaceId, key(record), PUBLICATION, it)
        }

    @Synchronized
    fun retirePublication(record: ExtensionPackageRecord, publication: String) {
        if (store.pluginSetting(record.workspaceId, key(record), PUBLICATION) == publication) {
            store.putPluginSetting(record.workspaceId, key(record), PUBLICATION, null)
        }
    }

    fun selection(workspace: String, sessionId: String): SessionPresetRef? =
        store.pluginSetting(workspace, SELECTIONS, sessionId)?.let {
            val json = JSONObject(it)
            SessionPresetRef(json.getString("id"), json.getString("version"), json.getString("sha256"), json.getString("publication"))
        }

    fun select(workspace: String, sessionId: String, preset: SessionPresetRef?) {
        val session = checkNotNull(store.get(sessionId))
        check(session.workspaceId == workspace && session.kind == SessionKind.USER && session.archivedAtMillis == null)
        val encoded = preset?.let {
            JSONObject().put("id", it.id).put("version", it.version).put("sha256", it.sha256)
                .put("publication", it.publicationId).toString()
        }
        store.putPluginSetting(workspace, SELECTIONS, sessionId, encoded)
    }

    private fun key(record: ExtensionPackageRecord) = "pkg.${record.manifest.id}.${record.installationId}"

    private companion object {
        const val PUBLICATION = "session-preset-publication"
        const val SELECTIONS = "core.session-preset-selections"
    }
}
