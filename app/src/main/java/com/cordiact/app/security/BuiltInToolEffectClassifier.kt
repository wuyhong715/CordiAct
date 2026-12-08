package com.cordiact.app.security

import com.cordiact.core.security.ToolEffectClass
import com.cordiact.core.security.ToolEffectClassifier

/** Host-owned allowlist. Unknown effects fail closed instead of impersonating a file read. */
class BuiltInToolEffectClassifier : ToolEffectClassifier {
    override fun classify(toolId: String, ownerPluginId: String): ToolEffectClass = when {
        toolId == com.cordiact.core.plugin.AUTHORED_PLUGIN_TOOL_ID ->
            if (ownerPluginId == com.cordiact.core.plugin.AUTHORED_PLUGIN_HOST_ID) ToolEffectClass.WORKSPACE_WRITE
            else ToolEffectClass.UNKNOWN
        toolId.startsWith("extension.authored.") || com.cordiact.core.plugin.AuthoredPluginNames.isOwner(ownerPluginId) ->
            if (com.cordiact.core.plugin.AuthoredPluginNames.isPureTool(toolId, ownerPluginId)) ToolEffectClass.PURE
            else ToolEffectClass.UNKNOWN
        ownerPluginId == com.cordiact.core.security.CREDENTIAL_VAULT_PLUGIN_ID &&
            toolId in setOf(com.cordiact.core.vault.WorkspaceEnvironmentToolIds.LIST,
                com.cordiact.core.vault.WorkspaceEnvironmentToolIds.READ) -> ToolEffectClass.BOUNDED_WORKSPACE_READ
        ownerPluginId == com.cordiact.core.security.CREDENTIAL_VAULT_PLUGIN_ID -> ToolEffectClass.CREDENTIAL
        toolId.startsWith("security_audit_") -> ToolEffectClass.PURE
        toolId in setOf("job_list", "job_output", "job_probe", "tool_output_read", "skill.open") -> ToolEffectClass.WORKSPACE_READ
        toolId == "job_kill" -> ToolEffectClass.COMMAND
        toolId == "screen" -> ToolEffectClass.DEVICE_READ
        toolId == "list_image_models" -> ToolEffectClass.PURE
        toolId == "generate_image" -> ToolEffectClass.WORKSPACE_WRITE
        ownerPluginId == "core.file-manager" && toolId in setOf(
            com.cordiact.app.memory.MemoryTools.SEARCH, com.cordiact.app.memory.MemoryTools.READ,
        ) -> ToolEffectClass.WORKSPACE_READ
        ownerPluginId == "core.file-manager" && toolId == com.cordiact.app.memory.MemoryTools.PROPOSE -> ToolEffectClass.PURE
        ownerPluginId == com.cordiact.core.file.FILE_MANAGER_PLUGIN_ID && toolId == "workspace.files.write_text" -> ToolEffectClass.WORKSPACE_WRITE
        ownerPluginId == com.cordiact.core.file.FILE_MANAGER_PLUGIN_ID && toolId in setOf(
            "workspace.files.list", "workspace.files.read_text",
            com.cordiact.app.file.DEVELOPMENT_SEARCH_TOOL_ID,
            com.cordiact.app.file.DEVELOPMENT_READ_TOOL_ID,
            com.cordiact.app.file.DEVELOPMENT_PREVIEW_TOOL_ID,
            com.cordiact.app.file.DEVELOPMENT_INSTRUCTIONS_TOOL_ID,
        ) -> ToolEffectClass.BOUNDED_WORKSPACE_READ
        ownerPluginId == com.cordiact.core.tool.TOOL_MANAGER_PLUGIN_ID &&
            toolId in setOf("cordi_remote_sessions", "cordi_remote_progress", "cordi_remote_diff") -> ToolEffectClass.BOUNDED_WORKSPACE_READ
        ownerPluginId == com.cordiact.core.tool.TOOL_MANAGER_PLUGIN_ID &&
            toolId == "cordi_remote_interrupt" -> ToolEffectClass.COMMAND
        ownerPluginId == com.cordiact.core.tool.TOOL_MANAGER_PLUGIN_ID &&
            toolId == "cordi_remote_capabilities" -> ToolEffectClass.BOUNDED_WORKSPACE_READ
        ownerPluginId == com.cordiact.core.tool.TOOL_MANAGER_PLUGIN_ID &&
            toolId == "cordi_remote_command" -> ToolEffectClass.COMMAND
        ownerPluginId == com.cordiact.core.tool.TOOL_MANAGER_PLUGIN_ID &&
            toolId == "cordi_remote_draft" -> ToolEffectClass.PURE
        toolId in setOf("search.web", "search.fetch") -> ToolEffectClass.NETWORK
        toolId.startsWith("ssh_") -> ToolEffectClass.COMMAND
        toolId.startsWith("browser_") -> if (toolId in BROWSER_READ_ONLY) {
            ToolEffectClass.DEVICE_READ
        } else {
            ToolEffectClass.DEVICE_WRITE
        }
        toolId.startsWith("screen_") -> if (toolId == "screen_list" || toolId == "screen_wait") {
            ToolEffectClass.DEVICE_READ
        } else {
            ToolEffectClass.DEVICE_WRITE
        }
        toolId == "priv_status" -> ToolEffectClass.DEVICE_READ
        toolId == "priv_root" -> ToolEffectClass.ROOT
        toolId in setOf("priv_exec", "priv_shell") -> ToolEffectClass.COMMAND
        toolId == "termux_status" -> ToolEffectClass.DEVICE_READ
        toolId.startsWith("termux_") -> ToolEffectClass.COMMAND
        toolId == "linux_status" -> ToolEffectClass.BOUNDED_WORKSPACE_READ
        toolId == "linux_workspace_create" -> ToolEffectClass.WORKSPACE_WRITE
        toolId in setOf("linux_exec", "linux_project_task") -> ToolEffectClass.COMMAND
        // Keep the manager destructive and classify remote calls only for their host-owned lanes.
        toolId == "plugin_manager" -> ToolEffectClass.DESTRUCTIVE
        ownerPluginId == com.cordiact.core.tool.TOOL_MANAGER_PLUGIN_ID && toolId.startsWith("core.mcp.wsmcp_") -> ToolEffectClass.NETWORK
        ownerPluginId == "core.mcp" && toolId.startsWith("core.mcp.") && !toolId.startsWith("core.mcp.wsmcp_") -> ToolEffectClass.NETWORK
        ownerPluginId.startsWith("core.mcp.") && !ownerPluginId.startsWith("core.mcp.wsmcp_") && toolId.startsWith("$ownerPluginId.") -> ToolEffectClass.NETWORK
        toolId.startsWith("plugin_") -> ToolEffectClass.UNKNOWN
        toolId.startsWith("core.subagent.") || toolId.startsWith("core.orchestration.") -> ToolEffectClass.PURE
        toolId == "preview.push" -> ToolEffectClass.PURE
        else -> ToolEffectClass.UNKNOWN
    }

    private companion object {
        val BROWSER_READ_ONLY = setOf(
            "browser_read_screen",
            "browser_snapshot",
            "browser_screenshot",
            "browser_wait",
        )
    }
}
