package com.cordiact.core.plugin

import com.cordiact.core.plugin.ExtensionPackageSource.MAX_DESCRIPTION_BYTES
import com.cordiact.core.plugin.ExtensionPackageSource.MAX_TITLE_BYTES
import com.cordiact.core.plugin.ExtensionPackageSource.MAX_TOOLS
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.util.Collections

private const val MAX_SETTINGS_ROWS = 4
private const val MAX_SESSION_ACTIONS = 2

internal fun readClient(reader: JsonReader): ExtensionPackageClient {
    var settingsPage: ExtensionPackageSettingsPage? = null
    var sessionActions: List<ExtensionPackageSessionAction> = emptyList()
    var workbenchPanel: ExtensionPackageSettingsPage? = null
    var conversation: ExtensionPackageConversation? = null
    var components: List<ExtensionPackageComponent> = emptyList()
    var verificationView: ExtensionPackageVerificationView? = null
    reader.readPackageObject("client") { field ->
        when (field) {
            "settingsPage" -> settingsPage = readSettingsPage(reader)
            "sessionActions" -> sessionActions = readSessionActions(reader)
            "workbenchPanel" -> workbenchPanel = readSettingsPage(reader, "workbench panel", allowControls = true)
            "conversation" -> conversation = readConversation(reader)
            "components" -> components = readComponents(reader)
            "verificationView" -> verificationView = readVerificationView(reader)
            else -> throw IllegalArgumentException("Unknown package client field")
        }
    }
    require(settingsPage != null || sessionActions.isNotEmpty() || workbenchPanel != null || conversation != null || components.isNotEmpty() || verificationView != null) {
        "Package client must declare a contribution"
    }
    return ExtensionPackageClient(settingsPage, sessionActions, workbenchPanel, conversation, components, verificationView)
}

private fun readVerificationView(reader: JsonReader): ExtensionPackageVerificationView {
    var title: String? = null
    var script: String? = null
    reader.readPackageObject("verification view") { field ->
        when (field) {
            "title" -> title = reader.readPackageLabel(MAX_TITLE_BYTES, "verification view title")
            "source" -> script = reader.readString().validatedText(
                PACKAGE_SCRIPT_MAX_SOURCE_BYTES, multiline = true, error = "Invalid verification view script",
            )
            else -> throw IllegalArgumentException("Unknown verification view field")
        }
    }
    return ExtensionPackageVerificationView(requireNotNull(title), requireNotNull(script))
}

private fun readComponents(reader: JsonReader): List<ExtensionPackageComponent> {
    require(reader.peek() == JsonToken.BEGIN_ARRAY) { "Slot components must be an array" }
    val components = mutableListOf<ExtensionPackageComponent>()
    reader.beginArray()
    while (reader.hasNext()) {
        require(components.size < 2) { "Too many slot components" }
        var id: String? = null
        var slot: ExtensionPackageComponentSlot? = null
        var label: String? = null
        var nodes: List<ExtensionPackageComponentNode>? = null
        var script: String? = null
        var budget = 12
        reader.readPackageObject("slot component") { field ->
            when (field) {
                "id" -> id = reader.readString().also { validateSlug(it, "Invalid component ID") }
                "slot" -> {
                    val wire = reader.readString()
                    slot = requireNotNull(ExtensionPackageComponentSlot.entries.find { it.wireName == wire }) {
                        "Unknown client component slot"
                    }
                }
                "label" -> label = reader.readPackageLabel(MAX_TITLE_BYTES, "component label")
                "nodes" -> nodes = readComponentNodes(reader, 1) {
                    require(budget-- > 0) { "Too many component nodes" }
                }
                "source" -> script = reader.readString().validatedText(
                    PACKAGE_SCRIPT_MAX_SOURCE_BYTES, multiline = true, error = "Invalid component script",
                )
                else -> throw IllegalArgumentException("Unknown slot component field")
            }
        }
        require((nodes == null) != (script == null)) { "Choose declarative nodes or an isolated component script" }
        val component = ExtensionPackageComponent(requireNotNull(id), requireNotNull(slot), requireNotNull(label), nodes.orEmpty(), script)
        require(components.none { it.id == component.id || it.slot == component.slot }) { "Duplicate component ID or slot" }
        components += component
    }
    reader.endArray()
    require(components.isNotEmpty()) { "Declare at least one slot component" }
    return Collections.unmodifiableList(components)
}

private fun readComponentNodes(reader: JsonReader, depth: Int, consumeNode: () -> Unit): List<ExtensionPackageComponentNode> {
    require(depth <= 3) { "Component groups nested too deeply" }
    require(reader.peek() == JsonToken.BEGIN_ARRAY) { "Component nodes must be an array" }
    val nodes = mutableListOf<ExtensionPackageComponentNode>()
    reader.beginArray()
    while (reader.hasNext()) {
        consumeNode()
        var text: String? = null
        var action: String? = null
        var label: String? = null
        var children: List<ExtensionPackageComponentNode>? = null
        reader.readPackageObject("component node") { field ->
            when (field) {
                "text" -> text = reader.readString().validatedText(MAX_DESCRIPTION_BYTES, multiline = true, error = "Invalid component text")
                "action" -> action = reader.readString().also { validateSlug(it, "Invalid component action ID") }
                "label" -> label = reader.readPackageLabel(MAX_TITLE_BYTES, "component group label")
                "children" -> children = readComponentNodes(reader, depth + 1, consumeNode)
                else -> throw IllegalArgumentException("Unknown component node field")
            }
        }
        nodes += when {
            text != null && action == null && label == null && children == null -> ExtensionPackageComponentNode.Text(requireNotNull(text))
            action != null && text == null && label == null && children == null -> ExtensionPackageComponentNode.Action(requireNotNull(action))
            label != null && children != null && text == null && action == null ->
                ExtensionPackageComponentNode.Group(requireNotNull(label), requireNotNull(children))
            else -> throw IllegalArgumentException("Declare a text, action, or group component node")
        }
    }
    reader.endArray()
    require(nodes.isNotEmpty()) { "Component nodes must not be empty" }
    return Collections.unmodifiableList(nodes)
}

private fun readConversation(reader: JsonReader): ExtensionPackageConversation {
    var messages = emptyList<ExtensionPackageView<ExtensionPackageMessageEvent>>()
    var toolResults = emptyList<ExtensionPackageView<String>>()
    reader.readPackageObject("conversation") { field ->
        when (field) {
            "messages" -> messages = readViews(reader, "event", 2) { wire ->
                requireNotNull(ExtensionPackageMessageEvent.entries.find { it.wireName == wire }) { "Unknown conversation message event" }
            }
            "toolResults" -> toolResults = readViews(reader, "tool", MAX_TOOLS) { name ->
                name.also { validateSlug(it, "Invalid tool-result name") }
            }
            else -> throw IllegalArgumentException("Unknown conversation field")
        }
    }
    require(messages.isNotEmpty() || toolResults.isNotEmpty()) { "Conversation extension cannot be empty" }
    return ExtensionPackageConversation(messages, toolResults)
}

private fun <T : Any> readViews(reader: JsonReader, selectorField: String, limit: Int, selector: (String) -> T): List<ExtensionPackageView<T>> {
    val views = mutableListOf<ExtensionPackageView<T>>()
    val selectors = mutableSetOf<T>()
    reader.beginArray()
    while (reader.hasNext()) {
        require(views.size < limit) { "Too many conversation views" }
        var match: T? = null
        var title: String? = null
        var lines: List<String>? = null
        reader.readPackageObject("conversation view") { field ->
            when (field) {
                selectorField -> match = selector(reader.readString()).also { require(selectors.add(it)) { "Duplicate conversation selector" } }
                "title" -> title = reader.readPackageLabel(80, "view title")
                "lines" -> {
                    val values = mutableListOf<String>()
                    reader.beginArray()
                    while (reader.hasNext()) {
                        require(values.size < 4) { "Too many conversation view lines" }
                        values += reader.readPackageLabel(160, "view line")
                    }
                    reader.endArray()
                    require(values.isNotEmpty()) { "Conversation view requires at least one line" }
                    lines = Collections.unmodifiableList(values)
                }
                else -> throw IllegalArgumentException("Unknown conversation view field")
            }
        }
        views += ExtensionPackageView(requireNotNull(match), requireNotNull(title), requireNotNull(lines))
    }
    reader.endArray()
    require(views.isNotEmpty()) { "Conversation views must not be empty" }
    return Collections.unmodifiableList(views)
}

private fun readSettingsPage(reader: JsonReader, name: String = "settings page", allowControls: Boolean = false): ExtensionPackageSettingsPage {
    var title: String? = null
    var description: String? = null
    var rows: List<ExtensionPackageSettingsRow> = emptyList()
    var controls: List<ExtensionPackagePanelControl> = emptyList()
    var fields: List<ExtensionPackageSetting> = emptyList()
    reader.readPackageObject(name) { field ->
        when (field) {
            "title" -> title = reader.readPackageLabel(MAX_TITLE_BYTES, "$name title")
            "description" -> description = reader.readPackageLabel(MAX_DESCRIPTION_BYTES, "$name description")
            "rows" -> {
                require(reader.peek() == JsonToken.BEGIN_ARRAY) { "Package settings rows must be an array" }
                reader.beginArray()
                val values = mutableListOf<ExtensionPackageSettingsRow>()
                while (reader.hasNext()) {
                    require(values.size < MAX_SETTINGS_ROWS) { "Too many package settings rows" }
                    values += readSettingsRow(reader)
                }
                reader.endArray()
                rows = Collections.unmodifiableList(values)
            }
            "controls" -> {
                require(allowControls) { "Controls are only available in workbench panels" }
                controls = readPanelControls(reader)
            }
            "fields" -> {
                require(!allowControls) { "Editable fields are only available in settings pages" }
                fields = readSettingsFields(reader)
            }
            else -> throw IllegalArgumentException("Unknown package $name field")
        }
    }
    return ExtensionPackageSettingsPage(
        title = requireNotNull(title) { "Missing package $name title" },
        description = requireNotNull(description) { "Missing package $name description" },
        rows = rows,
        controls = controls,
        fields = fields,
    )
}

private fun readSettingsFields(reader: JsonReader): List<ExtensionPackageSetting> {
    val fields = mutableListOf<ExtensionPackageSetting>()
    val ids = mutableSetOf<String>()
    reader.beginArray()
    while (reader.hasNext()) {
        require(fields.size < MAX_SETTINGS_ROWS) { "Too many settings fields" }
        var id: String? = null
        var label: String? = null
        var type: String? = null
        var toggle: Boolean? = null
        var choice: String? = null
        var options: Set<String>? = null
        reader.readPackageObject("settings field") { field ->
            when (field) {
                "id" -> id = reader.readString().also {
                    validateSlug(it, "Invalid settings field ID")
                    require(ids.add(it)) { "Duplicate settings field ID" }
                }
                "label" -> label = reader.readPackageLabel(MAX_TITLE_BYTES, "field label")
                "type" -> type = reader.readString()
                "default" -> if (reader.peek() == JsonToken.BOOLEAN) toggle = reader.nextBoolean()
                    else choice = reader.readString()
                "options" -> {
                    val values = linkedSetOf<String>()
                    reader.beginArray()
                    while (reader.hasNext()) {
                        val option = reader.readString()
                        validateSlug(option, "Invalid settings option")
                        require(values.size < 8 && values.add(option)) { "Too many or duplicate settings options" }
                    }
                    reader.endArray()
                    options = Collections.unmodifiableSet(values)
                }
                else -> throw IllegalArgumentException("Unknown settings field")
            }
        }
        val key = requireNotNull(id)
        val title = requireNotNull(label)
        fields += when (type) {
            "boolean" -> {
                require(options == null) { "Boolean fields do not take options" }
                ExtensionPackageSetting.Toggle(key, title, requireNotNull(toggle))
            }
            "enum" -> {
                val values = requireNotNull(options)
                val default = requireNotNull(choice)
                require(values.size >= 2 && default in values) { "Invalid enum options or default" }
                ExtensionPackageSetting.Choice(key, title, default, values)
            }
            else -> throw IllegalArgumentException("Unknown settings field type")
        }
    }
    reader.endArray()
    require(fields.isNotEmpty()) { "Declare at least one settings field" }
    return Collections.unmodifiableList(fields)
}

private fun readPanelControls(reader: JsonReader): List<ExtensionPackagePanelControl> {
    require(reader.peek() == JsonToken.BEGIN_ARRAY) { "Workbench controls must be an array" }
    val controls = mutableListOf<ExtensionPackagePanelControl>()
    val ids = mutableSetOf<String>()
    reader.beginArray()
    while (reader.hasNext()) {
        require(controls.size < 4) { "Too many workbench controls" }
        var id: String? = null
        var label: String? = null
        var content: String? = null
        var initiallyExpanded = false
        var action: String? = null
        reader.readPackageObject("workbench control") { field ->
            when (field) {
                "id" -> id = reader.readString().also {
                    validateSlug(it, "Invalid workbench control ID")
                    require(ids.add(it)) { "Duplicate workbench control ID" }
                }
                "label" -> label = reader.readPackageLabel(MAX_TITLE_BYTES, "workbench control label")
                "content" -> content = reader.readString().validatedText(MAX_DESCRIPTION_BYTES, multiline = true,
                    error = "Invalid workbench control content")
                "initiallyExpanded" -> {
                    require(reader.peek() == JsonToken.BOOLEAN) { "Workbench initial expansion must be a boolean" }
                    initiallyExpanded = reader.nextBoolean()
                }
                "action" -> action = reader.readString().also { validateSlug(it, "Invalid workbench action ID") }
                else -> throw IllegalArgumentException("Unknown package workbench control field")
            }
        }
        controls += ExtensionPackagePanelControl(requireNotNull(id), requireNotNull(label), requireNotNull(content), initiallyExpanded, action)
    }
    reader.endArray()
    require(controls.isNotEmpty()) { "Declare at least one workbench control" }
    return Collections.unmodifiableList(controls)
}

private fun readSettingsRow(reader: JsonReader): ExtensionPackageSettingsRow {
    var label: String? = null
    var value: String? = null
    reader.readPackageObject("settings row") { field ->
        when (field) {
            "label" -> label = reader.readPackageLabel(MAX_TITLE_BYTES, "settings row label")
            "value" -> value = reader.readPackageLabel(MAX_DESCRIPTION_BYTES, "settings row value")
            else -> throw IllegalArgumentException("Unknown package settings row field")
        }
    }
    return ExtensionPackageSettingsRow(
        label = requireNotNull(label) { "Missing package settings row label" },
        value = requireNotNull(value) { "Missing package settings row value" },
    )
}

private fun readSessionActions(reader: JsonReader): List<ExtensionPackageSessionAction> {
    require(reader.peek() == JsonToken.BEGIN_ARRAY) { "Package session actions must be an array" }
    reader.beginArray()
    val actions = mutableListOf<ExtensionPackageSessionAction>()
    val ids = mutableSetOf<String>()
    while (reader.hasNext()) {
        require(actions.size < MAX_SESSION_ACTIONS) { "Too many package session actions" }
        val action = readSessionAction(reader)
        require(ids.add(action.id)) { "Duplicate package session action id" }
        actions += action
    }
    reader.endArray()
    require(actions.isNotEmpty()) { "Package session actions must not be empty" }
    return Collections.unmodifiableList(actions)
}

private fun readSessionAction(reader: JsonReader): ExtensionPackageSessionAction {
    var id: String? = null
    var label: String? = null
    var command: String? = null
    reader.readPackageObject("session action") { field ->
        when (field) {
            "id" -> id = reader.readString().also { validateSlug(it, "Invalid session action id") }
            "label" -> label = reader.readPackageLabel(MAX_TITLE_BYTES, "session action label")
            "command" -> command = reader.readString().also { validateSlug(it, "Invalid session action command") }
            else -> throw IllegalArgumentException("Unknown package session action field")
        }
    }
    return ExtensionPackageSessionAction(
        id = requireNotNull(id) { "Missing package session action id" },
        label = requireNotNull(label) { "Missing package session action label" },
        command = requireNotNull(command) { "Missing package session action command" },
    )
}
