package com.cordiact.app.conversation

import com.cordiact.core.development.WorkspaceProjectBinding
import com.cordiact.core.development.WorkspaceProjectStore
import com.cordiact.core.workspace.WORKSPACE_MANAGER_PLUGIN_ID
import org.json.JSONObject

/** Host-owned registration, stored separately from writable workspace documents. */
internal class AndroidWorkspaceProjectStore(private val store: ConversationStorage) : WorkspaceProjectStore {
    override fun get(workspaceId: String): WorkspaceProjectBinding? =
        store.pluginSetting(workspaceId, WORKSPACE_MANAGER_PLUGIN_ID, SETTING)?.let {
            val content = JSONObject(it)
            WorkspaceProjectBinding(workspaceId, content.getString("id"), content.getString("relativeRoot"))
        }

    override fun put(workspaceId: String, binding: WorkspaceProjectBinding?) {
        val value = binding?.let {
            require(it.workspaceId == workspaceId) { "Project belongs to another workspace" }
            JSONObject().put("id", it.id).put("relativeRoot", it.relativeRoot).toString()
        }
        store.putPluginSetting(workspaceId, WORKSPACE_MANAGER_PLUGIN_ID, SETTING, value)
    }

    private companion object {
        const val SETTING = "activeProjectBinding"
    }
}
