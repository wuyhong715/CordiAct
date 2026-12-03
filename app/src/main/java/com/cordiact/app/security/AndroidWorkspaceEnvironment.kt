package com.cordiact.app.security

import android.content.Context
import com.cordiact.core.vault.WorkspaceEnvironmentEntry
import com.cordiact.core.vault.WorkspaceEnvironmentStore
import com.cordiact.core.vault.WorkspaceEnvironmentValue
import com.cordiact.core.vault.parseWorkspaceEnvironmentTarget
import com.cordiact.core.vault.validWorkspaceEnvironmentName
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** App-private workspace settings. Alias entries store a vault reference and never hold a key. */
internal class AndroidWorkspaceEnvironment(context: Context) : WorkspaceEnvironmentStore {
    private val preferences = context.getSharedPreferences("workspace-environment-v1", Context.MODE_PRIVATE)

    private fun key(workspaceId: String): String {
        require(workspaceId.isNotBlank())
        return "workspace.$workspaceId"
    }

    @Synchronized
    override fun entries(workspaceId: String): List<WorkspaceEnvironmentEntry> {
        val stored = JSONArray(preferences.getString(key(workspaceId), null) ?: return emptyList())
        return List(stored.length()) { index -> decode(stored.getJSONObject(index)) }
    }

    override fun get(workspaceId: String, name: String): WorkspaceEnvironmentEntry? =
        entries(workspaceId).singleOrNull { it.name == name }

    @Synchronized
    fun update(workspaceId: String, name: String, expectedRevision: String?, value: WorkspaceEnvironmentValue?) {
        require(validWorkspaceEnvironmentName(name))
        val entries = entries(workspaceId).associateBy { it.name }.toMutableMap()
        check(entries[name]?.revision == expectedRevision) { "ENVIRONMENT_REVISION_CHANGED" }
        if (value == null) entries.remove(name)
        else entries[name] = WorkspaceEnvironmentEntry(name, UUID.randomUUID().toString(), value)
        require(entries.size <= 64) { "ENVIRONMENT_ENTRY_LIMIT" }
        val result = JSONArray(entries.values.sortedBy { it.name }.map(::encode))
        check(preferences.edit().putString(key(workspaceId), result.toString()).commit()) { "ENVIRONMENT_SAVE_FAILED" }
    }

    private fun encode(entry: WorkspaceEnvironmentEntry) = JSONObject().apply {
        put("name", entry.name).put("revision", entry.revision)
        when (val value = entry.value) {
            is WorkspaceEnvironmentValue.Plain -> put("kind", "plain").put("value", value.value)
            is WorkspaceEnvironmentValue.CredentialAlias -> put("kind", "alias")
                .put("credential", value.credentialId).put("credentialRevision", value.credentialRevision)
                .put("url", value.target.origin() + value.target.path).put("method", value.target.method)
        }
    }

    private fun decode(record: JSONObject): WorkspaceEnvironmentEntry {
        val value = when (record.getString("kind")) {
            "plain" -> WorkspaceEnvironmentValue.Plain(record.getString("value"))
            "alias" -> WorkspaceEnvironmentValue.CredentialAlias(
                record.getString("credential"), record.getLong("credentialRevision"),
                parseWorkspaceEnvironmentTarget(record.getString("url"), record.getString("method")),
            )
            else -> error("INVALID_ENVIRONMENT_ENTRY")
        }
        return WorkspaceEnvironmentEntry(record.getString("name"), record.getString("revision"), value)
    }
}
