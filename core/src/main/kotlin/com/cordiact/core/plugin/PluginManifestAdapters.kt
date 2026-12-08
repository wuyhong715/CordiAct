package com.cordiact.core.plugin

import com.cordiact.core.mcp.MCP_PLUGIN_ID
import com.cordiact.core.mcp.MCP_PLUGIN_VERSION
import com.cordiact.core.mcp.McpServerConfig
import com.cordiact.core.mcp.mcpPluginSpec

/**
 * Projects host-owned lifecycle metadata. The runtime adapter retains the legacy configuration.
 */
fun PluginSpec.toUnifiedPluginManifest(
    source: PluginSource = defaultSource(),
    publisher: String? = null,
    artifactDigest: String? = null,
    apiVersion: Int = 1,
    protectedPlugin: Boolean = false,
): UnifiedPluginManifest {
    val mcp = source == PluginSource.MCP
    return UnifiedPluginManifest(
        id = id,
        version = version,
        apiVersion = apiVersion,
        executionTarget = if (mcp) PluginExecutionTarget.REMOTE_MCP else target.toExecutionTarget(),
        entrypoint = "plugin:$id",
        dependencies = dependencies.toSet(),
        requestedCapabilities = if (mcp) requestedCapabilities + setOf("mcp.connect", "tool.publish")
        else requestedCapabilities.toSet(),
        workspaceScopes = setOf("app"),
        contributions = if (mcp) listOf(
            PluginContributionDescriptor(id, PluginContributionKind.MCP_CONNECTION),
        ) else emptyList(),
        protectedPlugin = protectedPlugin,
        provenance = PluginProvenance(source, publisher, artifactDigest),
    )
}

private fun PluginSpec.defaultSource(): PluginSource = when {
    id.startsWith("$MCP_PLUGIN_ID.") -> PluginSource.MCP
    target == PluginTarget.HARNESS_REMOTE -> PluginSource.HARNESS
    else -> PluginSource.BUNDLED
}

fun ExtensionPackageManifest.toUnifiedPluginManifest(
    source: PluginSource = PluginSource.LOCAL,
    publisher: String? = null,
    sourceId: String? = null,
): UnifiedPluginManifest = UnifiedPluginManifest(
    id = "pkg.$id",
    version = version,
    apiVersion = hostApi,
    executionTarget = hostTarget().toExecutionTarget(),
    entrypoint = "package:$id",
    requestedCapabilities = capabilities.mapTo(linkedSetOf()) { it.wireName },
    contributions = packageContributions(),
    minHostVersion = minHostVersion,
    provenance = PluginProvenance(source, publisher, sha256, sourceId),
    packageSchemaVersion = schemaVersion,
)

fun ExtensionPackageRecord.toUnifiedPluginManifest(): UnifiedPluginManifest = manifest.toUnifiedPluginManifest(
    source = if (sourceReceipt == null) PluginSource.LOCAL else PluginSource.SIGNED_CATALOG,
    publisher = sourceReceipt?.publisherId,
    sourceId = sourceReceipt?.sourceId,
)

fun McpServerConfig.toUnifiedPluginManifest(
    version: String = MCP_PLUGIN_VERSION,
    publisher: String? = null,
): UnifiedPluginManifest = mcpPluginSpec(McpServerConfig.validated(this), version)
    .toUnifiedPluginManifest(source = PluginSource.MCP, publisher = publisher)

private fun PluginTarget.toExecutionTarget(): PluginExecutionTarget = when (this) {
    PluginTarget.ANDROID_NATIVE -> PluginExecutionTarget.MOBILE_NATIVE
    PluginTarget.ANDROID_ISOLATED_JS -> PluginExecutionTarget.MOBILE_ISOLATED_SCRIPT
    PluginTarget.CORDIS_JS -> PluginExecutionTarget.MOBILE_CORDIS
    PluginTarget.HARNESS_REMOTE -> PluginExecutionTarget.HARNESS_HOSTED
}

private fun ExtensionPackageManifest.packageContributions(): List<PluginContributionDescriptor> = buildList {
    fun contribute(kind: PluginContributionKind, suffix: String) =
        add(PluginContributionDescriptor("pkg.${id}.$suffix", kind))

    if (tools.isNotEmpty()) contribute(PluginContributionKind.TOOL, "tools")
    if (commands.isNotEmpty()) contribute(PluginContributionKind.COMMAND, "commands")
    if (client?.settingsPage != null) contribute(PluginContributionKind.UI_SETTINGS, "settings")
    if (client?.sessionActions.orEmpty().isNotEmpty()) contribute(PluginContributionKind.UI_SESSION_ACTION, "session-actions")
    if (client?.workbenchPanel != null) contribute(PluginContributionKind.UI_WORKBENCH_PANEL, "workbench-panel")
    if (client?.conversation != null) contribute(PluginContributionKind.UI_CONVERSATION, "conversation")
    if (client?.components.orEmpty().isNotEmpty()) contribute(PluginContributionKind.UI_COMPONENT, "components")
    if (client?.verificationView != null) contribute(PluginContributionKind.UI_VERIFICATION_VIEW, "verification-view")
    if (client?.settingsPage?.fields.orEmpty().isNotEmpty()) contribute(PluginContributionKind.UI_SETTINGS_FIELDS, "settings-fields")
    if (client?.workbenchPanel?.controls.orEmpty().isNotEmpty()) contribute(PluginContributionKind.UI_WORKBENCH_CONTROLS, "workbench-controls")
    if (agent?.skills.orEmpty().isNotEmpty()) contribute(PluginContributionKind.AGENT_SKILL, "skills")
    if (agent?.context != null) contribute(PluginContributionKind.AGENT_CONTEXT, "context")
    if (agent?.beforeTool.orEmpty().isNotEmpty()) contribute(PluginContributionKind.AGENT_TOOL_POLICY, "before-tool")
    if (agent?.beforeTurn != null) contribute(PluginContributionKind.AGENT_TURN_POLICY, "before-turn")
    if (agent?.subagents.orEmpty().isNotEmpty()) contribute(PluginContributionKind.AGENT_SUBAGENT_PRESET, "subagents")
    if (agent?.presets.orEmpty().isNotEmpty()) contribute(PluginContributionKind.AGENT_SESSION_PRESET, "presets")
    if (searchProviders.isNotEmpty()) contribute(PluginContributionKind.SEARCH_PROVIDER, "search")
    if (modelProviders.isNotEmpty()) contribute(PluginContributionKind.MODEL_PROVIDER, "model")
    if (workflows.isNotEmpty()) contribute(PluginContributionKind.WORKFLOW, "workflows")
}
