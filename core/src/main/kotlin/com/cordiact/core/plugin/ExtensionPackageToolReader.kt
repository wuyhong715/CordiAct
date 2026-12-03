package com.cordiact.core.plugin

import com.cordiact.core.plugin.ExtensionPackageSource.MAX_COMMANDS
import com.cordiact.core.plugin.ExtensionPackageSource.MAX_DESCRIPTION_BYTES
import com.cordiact.core.plugin.ExtensionPackageSource.MAX_TEXT_BYTES
import com.cordiact.core.plugin.ExtensionPackageSource.MAX_TOOLS
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.util.Collections

internal fun readTools(reader: JsonReader): List<ExtensionPackageTool> {
    require(reader.peek() == JsonToken.BEGIN_ARRAY) { "Package tools must be an array" }
    reader.beginArray()
    val tools = mutableListOf<ExtensionPackageTool>()
    val names = mutableSetOf<String>()
    while (reader.hasNext()) {
        require(tools.size < MAX_TOOLS) { "Too many package tools" }
        val tool = readTool(reader)
        require(names.add(tool.name)) { "Duplicate package tool name" }
        tools += tool
    }
    reader.endArray()
    return tools
}

private fun readTool(reader: JsonReader): ExtensionPackageTool {
    var name: String? = null
    var description: String? = null
    var text: String? = null
    var kind: String? = null
    var operation: String? = null
    var script: String? = null
    var useSettings = false
    var useState = false
    reader.readPackageObject("tool") { field ->
        when (field) {
            "name" -> name = reader.readString().also { validateSlug(it, "Invalid tool name") }
            "description" -> description = reader.readString()
                .validatedText(MAX_DESCRIPTION_BYTES, multiline = false, error = "Invalid tool description")
            "text" -> text = reader.readString()
                .validatedText(MAX_TEXT_BYTES, multiline = true, error = "Invalid tool text")
            "kind" -> kind = reader.readString()
            "useSettings" -> {
                require(reader.peek() == JsonToken.BOOLEAN && reader.nextBoolean()) { "useSettings must be true" }
                useSettings = true
            }
            "useState" -> {
                require(reader.peek() == JsonToken.BOOLEAN && reader.nextBoolean()) { "useState must be true" }
                useState = true
            }
            "operation" -> operation = reader.readString()
            "source" -> script = reader.readString()
                .validatedText(PACKAGE_SCRIPT_MAX_SOURCE_BYTES, multiline = true, error = "Invalid package script source")
            else -> throw IllegalArgumentException("Unknown package tool field")
        }
    }
    return when (requireNotNull(kind) { "Missing package tool kind" }) {
        "static_text" -> {
            require(operation == null && script == null && !useSettings && !useState) { "static_text accepts only text" }
            ExtensionPackageTool(
                name = requireNotNull(name) { "Missing package tool field" },
                description = requireNotNull(description) { "Missing package tool field" },
                text = requireNotNull(text) { "static_text requires text" },
            )
        }
        "text_transform" -> {
            require(text == null && script == null && !useSettings && !useState) { "text_transform accepts only operation" }
            val action = AuthoredTextOperation.entries.find { it.wireName == operation }
                ?: throw IllegalArgumentException("Unknown text transform operation")
            ExtensionPackageTool(
                name = requireNotNull(name) { "Missing package tool field" },
                description = requireNotNull(description) { "Missing package tool field" },
                text = "",
                operation = action,
            )
        }
        "text_script" -> {
            require(text == null && operation == null) { "text_script accepts only source" }
            ExtensionPackageTool(
                name = requireNotNull(name) { "Missing package tool field" },
                description = requireNotNull(description) { "Missing package tool field" },
                text = "",
                script = requireNotNull(script) { "text_script requires source" },
                useSettings = useSettings,
                useState = useState,
            )
        }
        else -> throw IllegalArgumentException("Unknown package tool kind")
    }
}

internal fun readCommands(reader: JsonReader): List<ExtensionPackageCommand> {
    require(reader.peek() == JsonToken.BEGIN_ARRAY) { "Package commands must be an array" }
    reader.beginArray()
    val commands = mutableListOf<ExtensionPackageCommand>()
    val names = mutableSetOf<String>()
    while (reader.hasNext()) {
        require(commands.size < MAX_COMMANDS) { "Too many package commands" }
        val command = readCommand(reader)
        for (name in command.aliases + command.name) {
            require(names.add(name)) { "Duplicate package command name or alias" }
        }
        commands += command
    }
    reader.endArray()
    return commands
}

private fun readCommand(reader: JsonReader): ExtensionPackageCommand {
    var name: String? = null
    var aliases: Set<String> = emptySet()
    var description: String? = null
    var text: String? = null
    val fieldCount = reader.readPackageObject("command") { field ->
        when (field) {
            "name" -> name = reader.readString().also { validateSlug(it, "Invalid command name") }
            "aliases" -> aliases = readAliases(reader)
            "description" -> description = reader.readString()
                .validatedText(MAX_DESCRIPTION_BYTES, multiline = false, error = "Invalid command description")
            "text" -> text = reader.readString()
                .validatedText(MAX_TEXT_BYTES, multiline = true, error = "Invalid command text")
            else -> throw IllegalArgumentException("Unknown package command field")
        }
    }
    require(fieldCount == 4) { "Missing package command field" }
    val commandName = requireNotNull(name) { "Missing package command field" }
    require(commandName !in aliases) { "Command alias duplicates its name" }
    return ExtensionPackageCommand(
        name = commandName,
        aliases = aliases,
        description = requireNotNull(description) { "Missing package command field" },
        text = requireNotNull(text) { "Missing package command field" },
    )
}

private fun readAliases(reader: JsonReader): Set<String> {
    require(reader.peek() == JsonToken.BEGIN_ARRAY) { "Package command aliases must be an array" }
    reader.beginArray()
    val aliases = linkedSetOf<String>()
    while (reader.hasNext()) {
        require(aliases.size < 4) { "Too many command aliases" }
        val alias = reader.readString().also { validateSlug(it, "Invalid command alias") }
        require(aliases.add(alias)) { "Duplicate command alias" }
    }
    reader.endArray()
    return Collections.unmodifiableSet(aliases)
}
