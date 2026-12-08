package com.cordiact.core.plugin

/** Host API and minimum host version this build accepts for declarative extension packages. */
const val EXTENSION_PACKAGE_HOST_API = 1
const val EXTENSION_PACKAGE_HOST_VERSION = "0.1.0"

/**
 * A capability a package declares before its contributions may be published. The host records the
 * user's consent per exact package version; a version that adds a capability needs a new consent.
 */
enum class ExtensionPackageCapability(val wireName: String) {
    TOOL_PUBLISH("tool.publish"),
    COMMAND_PUBLISH("command.publish"),
    UI_SETTINGS_PUBLISH("ui.settings.publish"),
    UI_SESSION_ACTION_PUBLISH("ui.session-action.publish"),
    UI_WORKBENCH_PANEL_PUBLISH("ui.workbench-panel.publish"),
    TOOL_SCRIPT_EXECUTE("tool.script.execute"),
    AGENT_SKILL_PUBLISH("agent.skill.publish"),
    AGENT_CONTEXT_PUBLISH("agent.context.publish"),
    SEARCH_PROVIDER_PUBLISH("provider.search.publish"),
    MODEL_PROVIDER_PUBLISH("provider.model.publish"),
    AGENT_TOOL_POLICY_PUBLISH("agent.tool-policy.publish"),
    WORKFLOW_PUBLISH("workflow.publish"),
    AGENT_SUBAGENT_PRESET_PUBLISH("agent.subagent-preset.publish"),
    UI_CONVERSATION_PUBLISH("ui.conversation.publish"),
    AGENT_TURN_POLICY_PUBLISH("agent.turn-policy.publish"),
    UI_WORKBENCH_CONTROLS_PUBLISH("ui.workbench-controls.publish"),
    UI_COMPONENTS_PUBLISH("ui.components.publish"),
    UI_COMPONENT_SCRIPT_EXECUTE("ui.component-script.execute"),
    UI_VERIFICATION_VIEW_PUBLISH("ui.verification-view.publish"),
    UI_SETTINGS_FIELDS_PUBLISH("ui.settings-fields.publish"),
    AGENT_SESSION_PRESET_PUBLISH("agent.session-preset.publish"),
}

/** One host-executed tool. [operation] is null for a fixed-text tool. */
data class ExtensionPackageTool(
    val name: String,
    val description: String,
    val text: String,
    val operation: AuthoredTextOperation? = null,
    val script: String? = null,
    val useSettings: Boolean = false,
    val useState: Boolean = false,
) {
    init {
        require(operation == null || text.isEmpty())
        require(script == null || (operation == null && text.isEmpty()))
        require(!useSettings || script != null)
        require(!useState || (script != null && !useSettings))
    }
}

/** One host-executed slash command. It never calls a model or runs package code. */
data class ExtensionPackageCommand(
    val name: String,
    val aliases: Set<String>,
    val description: String,
    val text: String,
)

/** Client contributions rendered by the host from validated declarations. */
data class ExtensionPackageClient(
    val settingsPage: ExtensionPackageSettingsPage? = null,
    val sessionActions: List<ExtensionPackageSessionAction> = emptyList(),
    val workbenchPanel: ExtensionPackageSettingsPage? = null,
    val conversation: ExtensionPackageConversation? = null,
    val components: List<ExtensionPackageComponent> = emptyList(),
    val verificationView: ExtensionPackageVerificationView? = null,
)

data class ExtensionPackageVerificationView(val title: String, val script: String)

enum class ExtensionPackageComponentSlot(val wireName: String) {
    SESSION_TOOLBAR("session.toolbar"), COMPOSER_ACCESSORIES("composer.accessories"),
    WORKSPACE_SIDEBAR("workspace.sidebar"), SESSION_INSPECTOR("session.inspector"),
}

data class ExtensionPackageComponent(
    val id: String, val slot: ExtensionPackageComponentSlot, val label: String, val nodes: List<ExtensionPackageComponentNode>,
    val script: String? = null,
) {
    init { require((script != null) == nodes.isEmpty()) }
}

sealed interface ExtensionPackageComponentNode {
    data class Text(val text: String) : ExtensionPackageComponentNode
    data class Action(val action: String) : ExtensionPackageComponentNode
    data class Group(val label: String, val children: List<ExtensionPackageComponentNode>) : ExtensionPackageComponentNode
}

enum class ExtensionPackageMessageEvent(val wireName: String) { USER("user.message"), ASSISTANT("assistant.message") }

data class ExtensionPackageConversation(
    val messages: List<ExtensionPackageView<ExtensionPackageMessageEvent>> = emptyList(),
    val toolResults: List<ExtensionPackageView<String>> = emptyList(),
)

data class ExtensionPackageView<T>(val selector: T, val title: String, val lines: List<String>)

data class ExtensionPackageSettingsPage(
    val title: String,
    val description: String,
    val rows: List<ExtensionPackageSettingsRow> = emptyList(),
    val controls: List<ExtensionPackagePanelControl> = emptyList(),
    val fields: List<ExtensionPackageSetting> = emptyList(),
)

sealed interface ExtensionPackageSetting {
    val id: String
    val label: String
    val default: String

    data class Toggle(override val id: String, override val label: String, val initial: Boolean) : ExtensionPackageSetting {
        override val default: String get() = initial.toString()
    }

    data class Choice(
        override val id: String, override val label: String, override val default: String, val options: Set<String>,
    ) : ExtensionPackageSetting

    fun accepts(value: String): Boolean = when (this) {
        is Toggle -> value == "true" || value == "false"
        is Choice -> value in options
    }
}

data class ExtensionPackageSettingsRow(val label: String, val value: String)

data class ExtensionPackagePanelControl(
    val id: String,
    val label: String,
    val content: String,
    val initiallyExpanded: Boolean,
    val action: String? = null,
)

/** [command] is the primary name of a command from this package, without a leading slash. */
data class ExtensionPackageSessionAction(val id: String, val label: String, val command: String)

data class ExtensionPackageAgent(
    val skills: List<ExtensionPackageSkill> = emptyList(),
    val context: String? = null,
    val beforeTool: List<ExtensionPackageToolPolicy> = emptyList(),
    val subagents: List<ExtensionPackageSubagent> = emptyList(),
    val beforeTurn: ExtensionPackageTurnPolicy? = null,
    val presets: List<ExtensionPackageSubagent> = emptyList(),
)

data class ExtensionPackageSubagent(val name: String, val title: String, val instructions: String, val tools: Set<String>)

data class ExtensionPackageSkill(val name: String, val description: String, val body: String)

data class ExtensionPackageToolPolicy(val name: String, val tools: Set<String>, val script: String)
data class ExtensionPackageTurnPolicy(val name: String, val script: String)

data class ExtensionPackageWorkflow(val name: String, val title: String, val steps: List<ExtensionPackageWorkflowStep>)

data class ExtensionPackageWorkflowStep(val title: String, val script: String)

data class ExtensionPackageSearchProvider(val name: String, val title: String, val script: String)

data class ExtensionPackageModelProvider(
    val name: String,
    val title: String,
    val protocol: String,
    val endpoint: String,
    val models: List<String>,
)

/** Immutable, validated package manifest. [sha256] covers the exact source bytes. */
data class ExtensionPackageManifest(
    val schemaVersion: Int,
    val id: String,
    val version: String,
    val title: String,
    val description: String,
    val hostApi: Int,
    val minHostVersion: String,
    val capabilities: Set<ExtensionPackageCapability>,
    val tools: List<ExtensionPackageTool>,
    val commands: List<ExtensionPackageCommand>,
    val sha256: String,
    val sizeBytes: Int,
    val client: ExtensionPackageClient? = null,
    val agent: ExtensionPackageAgent? = null,
    val searchProviders: List<ExtensionPackageSearchProvider> = emptyList(),
    val modelProviders: List<ExtensionPackageModelProvider> = emptyList(),
    val workflows: List<ExtensionPackageWorkflow> = emptyList(),
)


/** The one stable spec projection of a package manifest; hosts and the runtime must agree. */
fun extensionPackageSpec(manifest: ExtensionPackageManifest): PluginSpec = PluginSpec(
    id = "pkg.${manifest.id}",
    version = manifest.version,
    target = manifest.hostTarget(),
    requestedCapabilities = manifest.capabilities.mapTo(linkedSetOf()) { it.wireName },
    config = manifest.sha256,
)

internal fun ExtensionPackageManifest.hostTarget(): PluginTarget =
    if (tools.any { it.script != null } || searchProviders.isNotEmpty() ||
        !agent?.beforeTool.isNullOrEmpty() || agent?.beforeTurn != null || workflows.isNotEmpty() ||
        client?.verificationView != null || client?.components.orEmpty().any { it.script != null }
    ) PluginTarget.ANDROID_ISOLATED_JS else PluginTarget.ANDROID_NATIVE
