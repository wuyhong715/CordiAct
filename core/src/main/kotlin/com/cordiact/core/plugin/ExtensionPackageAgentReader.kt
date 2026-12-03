package com.cordiact.core.plugin

import com.cordiact.core.plugin.ExtensionPackageSource.MAX_DESCRIPTION_BYTES
import com.cordiact.core.plugin.ExtensionPackageSource.MAX_TEXT_BYTES
import com.cordiact.core.plugin.ExtensionPackageSource.MAX_TITLE_BYTES
import com.google.gson.stream.JsonReader
import java.util.Collections

private const val MAX_SKILLS = 4
private const val MAX_CONTEXT_BYTES = 1024
private val policyToolId = Regex("[a-z][a-z0-9._-]{1,127}")

internal fun readAgent(reader: JsonReader): ExtensionPackageAgent {
    var skills: List<ExtensionPackageSkill> = emptyList()
    var context: String? = null
    var beforeTool: List<ExtensionPackageToolPolicy> = emptyList()
    var subagents: List<ExtensionPackageSubagent> = emptyList()
    var beforeTurn: ExtensionPackageTurnPolicy? = null
    var presets: List<ExtensionPackageSubagent> = emptyList()
    reader.readPackageObject("agent") { field ->
        when (field) {
            "skills" -> skills = readSkills(reader)
            "context" -> context = reader.readString().validatedText(MAX_CONTEXT_BYTES, multiline = true, error = "Invalid agent context")
            "beforeTool" -> beforeTool = readToolPolicies(reader)
            "subagents" -> subagents = readPresets(reader, "subagent")
            "presets" -> presets = readPresets(reader, "session")
            "beforeTurn" -> beforeTurn = readTurnPolicy(reader)
            else -> throw IllegalArgumentException("Unknown package agent field")
        }
    }
    require(skills.isNotEmpty() || context != null || beforeTool.isNotEmpty() || subagents.isNotEmpty() || beforeTurn != null || presets.isNotEmpty()) {
        "Package agent must declare a contribution"
    }
    return ExtensionPackageAgent(skills, context, beforeTool, subagents, beforeTurn, presets)
}

private fun readTurnPolicy(reader: JsonReader): ExtensionPackageTurnPolicy {
    var name: String? = null
    var script: String? = null
    reader.readPackageObject("before-turn policy") { field ->
        when (field) {
            "name" -> name = reader.readString().also { validateSlug(it, "Invalid turn policy name") }
            "source" -> script = reader.readString().validatedText(
                PACKAGE_SCRIPT_MAX_SOURCE_BYTES, multiline = true, error = "Invalid turn policy script",
            )
            else -> throw IllegalArgumentException("Unknown before-turn policy field")
        }
    }
    return ExtensionPackageTurnPolicy(requireNotNull(name), requireNotNull(script))
}

private fun readPresets(reader: JsonReader, kind: String): List<ExtensionPackageSubagent> {
    val presets = mutableListOf<ExtensionPackageSubagent>()
    val names = mutableSetOf<String>()
    reader.beginArray()
    while (reader.hasNext()) {
        require(presets.size < 4) { "Too many $kind presets" }
        var name: String? = null
        var title: String? = null
        var instructions: String? = null
        var tools: Set<String>? = null
        reader.readPackageObject("$kind preset") { field ->
            when (field) {
                "name" -> name = reader.readString().also {
                    validateSlug(it, "Invalid $kind preset name")
                    require(names.add(it)) { "Duplicate $kind preset name" }
                }
                "title" -> title = reader.readPackageLabel(MAX_TITLE_BYTES, "$kind preset title")
                "instructions" -> instructions = reader.readString().validatedText(MAX_TEXT_BYTES, multiline = true, error = "Invalid subagent instructions")
                "tools" -> tools = readExactToolIds(reader)
                else -> throw IllegalArgumentException("Unknown $kind preset field")
            }
        }
        presets += ExtensionPackageSubagent(requireNotNull(name), requireNotNull(title), requireNotNull(instructions), requireNotNull(tools))
    }
    reader.endArray()
    require(presets.isNotEmpty()) { "Declare at least one $kind preset" }
    return Collections.unmodifiableList(presets)
}

private fun readExactToolIds(reader: JsonReader): Set<String> {
    val ids = linkedSetOf<String>()
    reader.beginArray()
    while (reader.hasNext()) {
        val id = reader.readString()
        require(policyToolId.matches(id) && ids.size < 16 && ids.add(id)) { "Invalid or duplicate tool ID" }
    }
    reader.endArray()
    return Collections.unmodifiableSet(ids)
}

private fun readToolPolicies(reader: JsonReader): List<ExtensionPackageToolPolicy> {
    val policies = mutableListOf<ExtensionPackageToolPolicy>()
    val names = mutableSetOf<String>()
    reader.beginArray()
    while (reader.hasNext()) {
        require(policies.size < 4) { "Too many before-tool policies" }
        var name: String? = null
        var tools: Set<String>? = null
        var script: String? = null
        reader.readPackageObject("before-tool policy") { property ->
            when (property) {
                "name" -> name = reader.readString().also {
                    validateSlug(it, "Invalid tool policy name")
                    require(names.add(it)) { "Duplicate tool policy name" }
                }
                "tools" -> tools = readExactToolIds(reader).also { require(it.isNotEmpty()) { "Before-tool policy requires a tool ID" } }
                "source" -> script = reader.readString().validatedText(PACKAGE_SCRIPT_MAX_SOURCE_BYTES, multiline = true,
                    error = "Invalid tool policy script")
                else -> throw IllegalArgumentException("Unknown before-tool policy field")
            }
        }
        policies += ExtensionPackageToolPolicy(requireNotNull(name), requireNotNull(tools), requireNotNull(script))
    }
    reader.endArray()
    require(policies.isNotEmpty()) { "Before-tool policies must not be empty" }
    return Collections.unmodifiableList(policies)
}

private fun readSkills(reader: JsonReader): List<ExtensionPackageSkill> {
    val skills = mutableListOf<ExtensionPackageSkill>()
    val names = mutableSetOf<String>()
    reader.beginArray()
    while (reader.hasNext()) {
        require(skills.size < MAX_SKILLS) { "Too many package skills" }
        var name: String? = null
        var description: String? = null
        var body: String? = null
        reader.readPackageObject("skill") { field ->
            when (field) {
                "name" -> name = reader.readString().also {
                    validateSlug(it, "Invalid skill name")
                    require(names.add(it)) { "Duplicate skill name" }
                }
                "description" -> description = reader.readPackageLabel(MAX_DESCRIPTION_BYTES, "skill description")
                "body" -> body = reader.readString().validatedText(MAX_TEXT_BYTES, multiline = true, error = "Invalid skill body")
                else -> throw IllegalArgumentException("Unknown package skill field")
            }
        }
        skills += ExtensionPackageSkill(requireNotNull(name), requireNotNull(description), requireNotNull(body))
    }
    reader.endArray()
    require(skills.isNotEmpty()) { "Package skills must not be empty" }
    return Collections.unmodifiableList(skills)
}
