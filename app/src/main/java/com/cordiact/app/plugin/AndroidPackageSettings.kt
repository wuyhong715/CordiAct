package com.cordiact.app.plugin

import com.cordiact.app.conversation.ConversationStorage
import com.cordiact.core.plugin.ExtensionPackageRecord
import org.json.JSONObject

/** One private SQLite value per source and exact artifact, so a script sees one settings snapshot. */
internal class AndroidPackageSettings(private val store: ConversationStorage) {
    fun read(record: ExtensionPackageRecord): Map<String, String> {
        val fields = record.manifest.client?.settingsPage?.fields.orEmpty()
        if (fields.isEmpty()) return emptyMap()
        val raw = store.pluginSetting(record.workspaceId, "pkg.${record.manifest.id}", key(record))
        val stored = raw?.let(::JSONObject)
        return fields.associate { field ->
            field.id to ((stored?.opt(field.id) as? String)?.takeIf(field::accepts) ?: field.default)
        }
    }

    @Synchronized
    fun write(record: ExtensionPackageRecord, field: String, value: String) {
        val values = read(record) + (field to value)
        store.putPluginSetting(
            record.workspaceId, "pkg.${record.manifest.id}", key(record), JSONObject(values).toString(),
        )
    }

    private fun key(record: ExtensionPackageRecord): String {
        val source = record.sourceReceipt?.let { "${it.sourceId}:${it.publisherId}" } ?: "local"
        return "settings:$source:${record.manifest.sha256}"
    }
}
