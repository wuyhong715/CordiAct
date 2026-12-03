package com.cordiact.core.plugin

import com.cordiact.core.plugin.ExtensionPackageSource.MAX_TITLE_BYTES
import com.cordiact.core.settings.WorkspaceDeclarations
import com.google.gson.stream.JsonReader
import java.util.Collections

internal fun readWorkflows(reader: JsonReader): List<ExtensionPackageWorkflow> {
    val workflows = mutableListOf<ExtensionPackageWorkflow>()
    val names = mutableSetOf<String>()
    reader.beginArray()
    while (reader.hasNext()) {
        require(workflows.size < 4) { "Too many workflows" }
        var name: String? = null
        var title: String? = null
        var steps: List<ExtensionPackageWorkflowStep>? = null
        reader.readPackageObject("workflow") { field ->
            when (field) {
                "name" -> name = reader.readString().also {
                    validateSlug(it, "Invalid workflow name")
                    require(names.add(it)) { "Duplicate workflow name" }
                }
                "title" -> title = reader.readPackageLabel(MAX_TITLE_BYTES, "workflow title")
                "steps" -> steps = readWorkflowSteps(reader)
                else -> throw IllegalArgumentException("Unknown workflow field")
            }
        }
        workflows += ExtensionPackageWorkflow(requireNotNull(name), requireNotNull(title), requireNotNull(steps))
    }
    reader.endArray()
    require(workflows.isNotEmpty()) { "Workflows must not be empty" }
    return Collections.unmodifiableList(workflows)
}

private fun readWorkflowSteps(reader: JsonReader): List<ExtensionPackageWorkflowStep> {
    val steps = mutableListOf<ExtensionPackageWorkflowStep>()
    reader.beginArray()
    while (reader.hasNext()) {
        require(steps.size < 4) { "Too many workflow steps" }
        var title: String? = null
        var source: String? = null
        reader.readPackageObject("workflow step") { field ->
            when (field) {
                "title" -> title = reader.readPackageLabel(MAX_TITLE_BYTES, "workflow step title")
                "source" -> source = reader.readString().validatedText(PACKAGE_SCRIPT_MAX_SOURCE_BYTES, multiline = true,
                    error = "Invalid workflow step script")
                else -> throw IllegalArgumentException("Unknown workflow step field")
            }
        }
        steps += ExtensionPackageWorkflowStep(requireNotNull(title), requireNotNull(source))
    }
    reader.endArray()
    require(steps.isNotEmpty()) { "Workflow requires at least one step" }
    return Collections.unmodifiableList(steps)
}

internal data class PackageProviders(
    val search: List<ExtensionPackageSearchProvider>,
    val model: List<ExtensionPackageModelProvider>,
)

internal fun readProviders(reader: JsonReader): PackageProviders {
    var search = emptyList<ExtensionPackageSearchProvider>()
    var model = emptyList<ExtensionPackageModelProvider>()
    reader.readPackageObject("providers") { field ->
        when (field) {
            "search" -> search = readSearchProviders(reader)
            "model" -> model = readModelProviders(reader)
            else -> throw IllegalArgumentException("Unknown provider type")
        }
    }
    require(search.isNotEmpty() || model.isNotEmpty()) { "A provider package must declare a provider" }
    return PackageProviders(search, model)
}

private fun readSearchProviders(reader: JsonReader): List<ExtensionPackageSearchProvider> {
    val search = mutableListOf<ExtensionPackageSearchProvider>()
    val names = mutableSetOf<String>()
    reader.beginArray()
    while (reader.hasNext()) {
        require(search.size < 2) { "Too many search providers" }
        var name: String? = null
        var title: String? = null
        var script: String? = null
        reader.readPackageObject("search provider") { property ->
            when (property) {
                "name" -> name = reader.readString().also {
                    validateSlug(it, "Invalid search provider name")
                    require(names.add(it)) { "Duplicate search provider" }
                }
                "title" -> title = reader.readPackageLabel(MAX_TITLE_BYTES, "search provider title")
                "source" -> script = reader.readString().validatedText(PACKAGE_SCRIPT_MAX_SOURCE_BYTES, multiline = true,
                    error = "Invalid search provider script")
                else -> throw IllegalArgumentException("Unknown search provider field")
            }
        }
        search += ExtensionPackageSearchProvider(requireNotNull(name), requireNotNull(title), requireNotNull(script))
    }
    reader.endArray()
    require(search.isNotEmpty()) { "Search provider declarations must not be empty" }
    return Collections.unmodifiableList(search)
}

private fun readModelProviders(reader: JsonReader): List<ExtensionPackageModelProvider> {
    val providers = mutableListOf<ExtensionPackageModelProvider>()
    val names = mutableSetOf<String>()
    reader.beginArray()
    while (reader.hasNext()) {
        require(providers.size < 2) { "Too many model providers" }
        var name: String? = null
        var title: String? = null
        var protocol: String? = null
        var endpoint: String? = null
        var models: List<String>? = null
        reader.readPackageObject("model provider") { property ->
            when (property) {
                "name" -> name = reader.readString().also {
                    validateSlug(it, "Invalid model provider name")
                    require(names.add(it)) { "Duplicate model provider" }
                }
                "title" -> title = reader.readPackageLabel(MAX_TITLE_BYTES, "model provider title")
                "protocol" -> protocol = reader.readString().also {
                    require(it != "OPENAI_IMAGES" && it in WorkspaceDeclarations.protocols(WorkspaceDeclarations.Kind.PROVIDER))
                }
                "endpoint" -> endpoint = reader.readString().also { require(WorkspaceDeclarations.validEndpoint(it)) }
                "models" -> models = readModelIds(reader)
                else -> throw IllegalArgumentException("Unknown model provider field")
            }
        }
        providers += ExtensionPackageModelProvider(requireNotNull(name), requireNotNull(title), requireNotNull(protocol),
            requireNotNull(endpoint), requireNotNull(models))
    }
    reader.endArray()
    require(providers.isNotEmpty()) { "Model provider declarations must not be empty" }
    return Collections.unmodifiableList(providers)
}

private fun readModelIds(reader: JsonReader): List<String> {
    val models = linkedSetOf<String>()
    reader.beginArray()
    while (reader.hasNext()) {
        val id = reader.readPackageLabel(256, "model ID")
        require(id == id.trim() && models.size < 32 && models.add(id)) { "Invalid or duplicate model ID" }
    }
    reader.endArray()
    require(models.isNotEmpty()) { "Model provider requires at least one model" }
    return Collections.unmodifiableList(models.toList())
}
