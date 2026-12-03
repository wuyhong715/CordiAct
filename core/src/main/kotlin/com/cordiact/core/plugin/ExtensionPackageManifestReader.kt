package com.cordiact.core.plugin

import com.cordiact.core.plugin.ExtensionPackageSource.MAX_DESCRIPTION_BYTES
import com.cordiact.core.plugin.ExtensionPackageSource.MAX_TITLE_BYTES
import com.cordiact.core.plugin.ExtensionPackageSource.isVersion
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.security.MessageDigest
import java.util.Collections

private const val HEX = "0123456789abcdef"

internal fun readExtensionPackageManifest(reader: JsonReader, bytes: ByteArray): ExtensionPackageManifest {
    require(reader.peek() == JsonToken.BEGIN_OBJECT) { "Package source must be a JSON object" }
    reader.beginObject()
    val fields = mutableSetOf<String>()
    var schemaVersion: Int? = null
    var id: String? = null
    var packageVersion: String? = null
    var title: String? = null
    var description: String? = null
    var hostApi: Int? = null
    var minHostVersion: String? = null
    var capabilities: Set<ExtensionPackageCapability>? = null
    var tools: List<ExtensionPackageTool>? = null
    var commands: List<ExtensionPackageCommand>? = null
    var client: ExtensionPackageClient? = null
    var agent: ExtensionPackageAgent? = null
    var providers: PackageProviders? = null
    var workflows = emptyList<ExtensionPackageWorkflow>()
    while (reader.hasNext()) {
        val field = reader.nextName()
        require(fields.add(field)) { "Duplicate package field" }
        when (field) {
            "schemaVersion" -> schemaVersion = readSchemaVersion(reader)
            "id" -> id = reader.readString().also { validateSlug(it, "Invalid package ID") }
            "version" -> packageVersion = reader.readString().also {
                require(isVersion(it)) { "Invalid package version" }
            }
            "title" -> title = reader.readString().validatedText(MAX_TITLE_BYTES, multiline = false, error = "Invalid package title")
            "description" -> description = reader.readString()
                .validatedText(MAX_DESCRIPTION_BYTES, multiline = false, error = "Invalid package description")
            "host" -> {
                val host = readHost(reader)
                hostApi = host.first
                minHostVersion = host.second
            }
            "capabilities" -> capabilities = readCapabilities(reader)
            "tools" -> tools = readTools(reader)
            "commands" -> commands = readCommands(reader)
            "client" -> client = readClient(reader)
            "agent" -> agent = readAgent(reader)
            "providers" -> providers = readProviders(reader)
            "workflows" -> workflows = readWorkflows(reader)
            else -> throw IllegalArgumentException("Unknown package field")
        }
    }
    reader.endObject()
    require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing package source content" }
    val compiledSchema = requireNotNull(schemaVersion) { "Missing package schemaVersion" }
    when (compiledSchema) {
        1 -> require(client == null) { "Unknown package field" }
        2, 3 -> require(client != null) { "Schema version $compiledSchema requires a client declaration" }
    }
    val hasPanel = client?.workbenchPanel != null
    require((!hasPanel || compiledSchema >= 3) && (compiledSchema != 3 || hasPanel)) {
        "A workbench panel requires schema version 3 or later"
    }
    require((agent == null || compiledSchema >= 5) && (compiledSchema != 5 || agent != null)) {
        "Agent contributions require schema version 5 or later"
    }
    val searchProviders = providers?.search.orEmpty()
    val modelProviders = providers?.model.orEmpty()
    require((searchProviders.isEmpty() || compiledSchema >= 6) && (compiledSchema != 6 || searchProviders.isNotEmpty())) {
        "Search provider declarations require schema version 6 or later"
    }
    require((modelProviders.isEmpty() || compiledSchema >= 7) && (compiledSchema != 7 || modelProviders.isNotEmpty())) {
        "Model provider declarations require schema version 7 or later"
    }
    val hasToolPolicy = !agent?.beforeTool.isNullOrEmpty()
    require((!hasToolPolicy || compiledSchema >= 8) && (compiledSchema != 8 || hasToolPolicy)) { "Before-tool policies require schema version 8 or later" }
    require((workflows.isEmpty() || compiledSchema >= 9) && (compiledSchema != 9 || workflows.isNotEmpty())) { "Workflows require schema version 9 or later" }
    val hasSubagents = !agent?.subagents.isNullOrEmpty()
    require((!hasSubagents || compiledSchema >= 10) && (compiledSchema != 10 || hasSubagents)) { "Subagent presets require schema version 10 or later" }
    val conversation = client?.conversation
    require((conversation == null || compiledSchema >= 11) && (compiledSchema != 11 || conversation != null)) {
        "Conversation views require schema version 11 or later"
    }
    val hasTurnPolicy = agent?.beforeTurn != null
    require((!hasTurnPolicy || compiledSchema >= 12) && (compiledSchema != 12 || hasTurnPolicy)) {
        "Before-turn policy requires schema version 12 or later"
    }
    val hasPanelControls = !client?.workbenchPanel?.controls.isNullOrEmpty()
    require((!hasPanelControls || compiledSchema >= 13) && (compiledSchema != 13 || hasPanelControls)) {
        "Workbench controls require schema version 13 or later"
    }
    val hasComponents = !client?.components.isNullOrEmpty()
    require((!hasComponents || compiledSchema >= 14) && (compiledSchema != 14 || hasComponents)) {
        "Slot components require schema version 14 or later"
    }
    val hasSettingsFields = !client?.settingsPage?.fields.isNullOrEmpty()
    require((!hasSettingsFields || compiledSchema >= 15) && (compiledSchema != 15 || hasSettingsFields)) {
        "Settings fields require schema version 15 or later"
    }
    val hasNewSlots = client?.components.orEmpty().any {
        it.slot == ExtensionPackageComponentSlot.WORKSPACE_SIDEBAR || it.slot == ExtensionPackageComponentSlot.SESSION_INSPECTOR
    }
    require((!hasNewSlots || compiledSchema >= 16) && (compiledSchema != 16 || hasNewSlots)) {
        "Workspace and inspector slots require schema version 16 or later"
    }
    val hasPresets = !agent?.presets.isNullOrEmpty()
    require((!hasPresets || compiledSchema >= 17) && (compiledSchema != 17 || hasPresets)) {
        "Session presets require schema version 17 or later"
    }
    val hasVerificationView = client?.verificationView != null
    require((!hasVerificationView || compiledSchema >= 18) && (compiledSchema != 18 || hasVerificationView)) {
        "Programmable verification views require schema version 18"
    }
    require(fields.size == 9 + listOfNotNull(client, agent, providers, workflows.takeIf { it.isNotEmpty() }).size) { "Missing package field" }
    val compiledTools = Collections.unmodifiableList(requireNotNull(tools))
    val hasStatefulTool = compiledTools.any { it.useState }
    require((!hasStatefulTool || compiledSchema >= 19) && (compiledSchema != 19 || hasStatefulTool)) { "Stateful tools require schema version 19" }
    val hasProgrammableComponent = client?.components.orEmpty().any { it.script != null }
    require(hasProgrammableComponent == (compiledSchema == 20)) { "Programmable components require schema version 20" }
    val compiledCommands = Collections.unmodifiableList(requireNotNull(commands))
    val required = requireNotNull(capabilities)
    val hasScript = compiledTools.any { it.script != null }
    require(hasSettingsFields || compiledTools.none { it.useSettings }) { "Configured tools require settings fields" }
    require((ExtensionPackageCapability.UI_SETTINGS_FIELDS_PUBLISH in required) == hasSettingsFields) {
        "ui.settings-fields.publish must exactly match the settings fields"
    }
    require((ExtensionPackageCapability.AGENT_SESSION_PRESET_PUBLISH in required) == hasPresets) {
        "agent.session-preset.publish must exactly match the session presets"
    }
    require((!hasScript || compiledSchema >= 4) && (compiledSchema != 4 || hasScript)) {
        "Script tools require schema version 4 or later"
    }
    require(required.contains(ExtensionPackageCapability.TOOL_SCRIPT_EXECUTE) == hasScript) {
        "tool.script.execute must exactly match the script declaration"
    }
    require(required.contains(ExtensionPackageCapability.SEARCH_PROVIDER_PUBLISH) == searchProviders.isNotEmpty()) {
        "provider.search.publish must exactly match the search provider declaration"
    }
    require(required.contains(ExtensionPackageCapability.MODEL_PROVIDER_PUBLISH) == modelProviders.isNotEmpty()) {
        "provider.model.publish must exactly match the model provider declaration"
    }
    if (compiledSchema == 1) {
        require(compiledTools.isNotEmpty() || compiledCommands.isNotEmpty()) {
            "Package must declare at least one contribution"
        }
        require(ExtensionPackageCapability.UI_SETTINGS_PUBLISH !in required &&
            ExtensionPackageCapability.UI_SESSION_ACTION_PUBLISH !in required) {
            "Unknown package capability"
        }
    }
    require(required.contains(ExtensionPackageCapability.TOOL_PUBLISH) == compiledTools.isNotEmpty()) {
        "tool.publish must exactly match the tools declaration"
    }
    require(required.contains(ExtensionPackageCapability.COMMAND_PUBLISH) == compiledCommands.isNotEmpty()) {
        "command.publish must exactly match the commands declaration"
    }
    require(required.contains(ExtensionPackageCapability.UI_WORKBENCH_PANEL_PUBLISH) == (client?.workbenchPanel != null)) {
        "ui.workbench-panel.publish must exactly match the workbenchPanel declaration"
    }
    require(required.contains(ExtensionPackageCapability.UI_WORKBENCH_CONTROLS_PUBLISH) == hasPanelControls) {
        "ui.workbench-controls.publish must exactly match the workbench controls"
    }
    require(required.contains(ExtensionPackageCapability.UI_COMPONENTS_PUBLISH) == hasComponents) {
        "ui.components.publish must exactly match the component declaration"
    }
    require(required.contains(ExtensionPackageCapability.UI_COMPONENT_SCRIPT_EXECUTE) == hasProgrammableComponent) {
        "ui.component-script.execute must exactly match programmable components"
    }
    require(required.contains(ExtensionPackageCapability.UI_VERIFICATION_VIEW_PUBLISH) == hasVerificationView) {
        "ui.verification-view.publish must exactly match the verification view declaration"
    }
    require(required.contains(ExtensionPackageCapability.UI_CONVERSATION_PUBLISH) == (conversation != null)) {
        "ui.conversation.publish must exactly match the conversation declaration"
    }
    require(conversation?.toolResults.orEmpty().all { view -> compiledTools.any { it.name == view.selector } }) {
        "A tool result card must name a tool declared by its own package"
    }
    require(required.contains(ExtensionPackageCapability.AGENT_SKILL_PUBLISH) == !agent?.skills.isNullOrEmpty()) {
        "agent.skill.publish must exactly match the skills declaration"
    }
    require(required.contains(ExtensionPackageCapability.AGENT_CONTEXT_PUBLISH) == (agent?.context != null)) {
        "agent.context.publish must exactly match the context declaration"
    }
    require(required.contains(ExtensionPackageCapability.AGENT_TOOL_POLICY_PUBLISH) == hasToolPolicy) {
        "agent.tool-policy.publish must exactly match the beforeTool declaration"
    }
    require(required.contains(ExtensionPackageCapability.AGENT_TURN_POLICY_PUBLISH) == hasTurnPolicy) {
        "agent.turn-policy.publish must exactly match the beforeTurn declaration"
    }
    require(required.contains(ExtensionPackageCapability.WORKFLOW_PUBLISH) == workflows.isNotEmpty()) {
        "workflow.publish must exactly match the workflow declaration"
    }
    require(required.contains(ExtensionPackageCapability.AGENT_SUBAGENT_PRESET_PUBLISH) == hasSubagents) {
        "agent.subagent-preset.publish must exactly match the subagent declaration"
    }
    if (client != null) {
        require(required.contains(ExtensionPackageCapability.UI_SETTINGS_PUBLISH) == (client.settingsPage != null)) {
            "ui.settings.publish must exactly match the settingsPage declaration"
        }
        require(required.contains(ExtensionPackageCapability.UI_SESSION_ACTION_PUBLISH) == client.sessionActions.isNotEmpty()) {
            "ui.session-action.publish must exactly match the sessionActions declaration"
        }
        require(client.sessionActions.all { action -> compiledCommands.any { it.name == action.command } }) {
            "Session action must name a primary command from this package"
        }
        require(client.workbenchPanel?.controls.orEmpty().all { control ->
            control.action == null || client.sessionActions.any { it.id == control.action }
        }) { "Workbench control must name a session action from this package" }
        fun validateComponentActions(nodes: List<ExtensionPackageComponentNode>, allowActions: Boolean) {
            nodes.forEach { node ->
                when (node) {
                    is ExtensionPackageComponentNode.Action -> require(allowActions && client.sessionActions.any { it.id == node.action }) {
                        "Component must name a session action from this package"
                    }
                    is ExtensionPackageComponentNode.Group -> validateComponentActions(node.children, allowActions)
                    is ExtensionPackageComponentNode.Text -> Unit
                }
            }
        }
        client.components.forEach { validateComponentActions(it.nodes, it.slot != ExtensionPackageComponentSlot.WORKSPACE_SIDEBAR) }
    }
    return ExtensionPackageManifest(
        schemaVersion = compiledSchema,
        id = requireNotNull(id),
        version = requireNotNull(packageVersion),
        title = requireNotNull(title),
        description = requireNotNull(description),
        hostApi = requireNotNull(hostApi),
        minHostVersion = requireNotNull(minHostVersion),
        capabilities = required,
        tools = compiledTools,
        commands = compiledCommands,
        sha256 = sha256(bytes),
        sizeBytes = bytes.size,
        client = client,
        agent = agent,
        searchProviders = searchProviders,
        modelProviders = modelProviders,
        workflows = workflows,
    )
}

private fun readHost(reader: JsonReader): Pair<Int, String> {
    var api: Int? = null
    var minVersion: String? = null
    val fieldCount = reader.readPackageObject("host") { field ->
        when (field) {
            "api" -> {
                require(reader.peek() == JsonToken.NUMBER) { "Invalid package host API" }
                api = reader.nextString().toIntOrNull()
                require(api != null) { "Invalid package host API" }
            }
            "minVersion" -> minVersion = reader.readString().also {
                require(isVersion(it)) { "Invalid package host version" }
            }
            else -> throw IllegalArgumentException("Unknown package host field")
        }
    }
    require(fieldCount == 2) { "Missing package host field" }
    return requireNotNull(api) to requireNotNull(minVersion)
}

private fun readCapabilities(reader: JsonReader): Set<ExtensionPackageCapability> {
    require(reader.peek() == JsonToken.BEGIN_ARRAY) { "Package capabilities must be an array" }
    reader.beginArray()
    val values = linkedSetOf<ExtensionPackageCapability>()
    while (reader.hasNext()) {
        val wire = reader.readString()
        val capability = ExtensionPackageCapability.entries.find { it.wireName == wire }
            ?: throw IllegalArgumentException("Unknown package capability")
        require(values.add(capability)) { "Duplicate package capability" }
    }
    reader.endArray()
    return Collections.unmodifiableSet(values)
}

private fun sha256(bytes: ByteArray): String = buildString(64) {
    for (byte in MessageDigest.getInstance("SHA-256").digest(bytes)) {
        val value = byte.toInt() and 0xff
        append(HEX[value ushr 4]).append(HEX[value and 0xf])
    }
}


private fun readSchemaVersion(reader: JsonReader): Int {
    require(reader.peek() == JsonToken.NUMBER) { "Unsupported package schemaVersion" }
    val value = reader.nextString()
    val schema = value.toIntOrNull()
    require(schema != null && schema in 1..20 && value == schema.toString()) { "Unsupported package schema version" }
    return schema
}
