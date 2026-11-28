package com.cordiact.app.memory

import com.cordiact.core.automation.AutomationPlugins
import com.cordiact.core.mcp.MCP_PLUGIN_ID
import com.cordiact.core.tool.GrantedScopeAccess
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolDefinition
import com.cordiact.core.tool.ToolDefinitionRegistry
import com.cordiact.core.tool.ToolDescriptor
import com.cordiact.core.tool.ToolInputSchema
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolManagerException
import com.cordiact.core.tool.ToolParameter
import com.cordiact.core.tool.ToolResult
import com.cordiact.core.tool.ToolValue
import com.cordiact.core.tool.ToolValueType

internal class MemoryTools(
    private val memory: WorkspaceMemory,
    private val isGeneratedSkill: (String, String) -> Boolean,
    private val owner: (String) -> String?,
) {
    fun register(registry: ToolDefinitionRegistry) {
        tool(registry, SEARCH, "Search this workspace's memory for prior work, preferences and decisions.", listOf("query")) {
                context, arguments ->
            val entries = memory.search(context.workspaceId, requireNotNull(context.sessionId), arguments.text("query"))
            ToolResult(mapOf("entries" to ToolValue.ArrayValue(entries.map(::render))))
        }
        tool(registry, READ, "Read a workspace memory entry and its supporting evidence paths.", listOf("id")) {
                context, arguments ->
            val entry = memory.readEntry(context.workspaceId, requireNotNull(context.sessionId), arguments.text("id"))
            ToolResult(mapOf("entry" to (entry?.let(::render) ?: ToolValue.NullValue)))
        }
        tool(registry, PROPOSE, "Offer a user confirmation to remember, correct or forget a workspace memory. Call only when the user explicitly asks. Use an empty target for remember and empty text for forget.",
            listOf("action", "target", "text")) { context, arguments ->
            memory.propose(context.workspaceId, requireNotNull(context.sessionId), arguments.text("action"),
                arguments.text("target"), arguments.text("text"))
            ToolResult(mapOf("status" to ToolValue.StringValue("Awaiting user confirmation")))
        }
    }

    fun authorize(context: ToolInvocationContext, id: String, arguments: ToolArguments) {
        val path = filePath(id, arguments)
        val target = if (path == null) context.workspaceId else arguments.text("workspace").ifBlank { context.workspaceId }
        val isMemoryPath = path?.substringBefore('/') == "memory"
        val generated = id == "skill.open" && isGeneratedSkill(context.workspaceId, arguments.text("name"))
        if ((isMemoryPath || id == SEARCH || id == READ || generated) &&
            (!memory.canRead(context.workspaceId, context.sessionId) || !memory.state(target).enabled)) denied()
        if (isMemoryPath && target != context.workspaceId &&
            GrantedScopeAccess.check(context, target, requireNotNull(path)) !is GrantedScopeAccess.Decision.Allowed) denied()
        if (id == PROPOSE && (context.sessionId == null || !memory.state(context.workspaceId).enabled)) denied()
    }

    fun observe(context: ToolInvocationContext, id: String, arguments: ToolArguments, result: ToolResult): Boolean {
        val path = filePath(id, arguments)
        val target = if (path == null) context.workspaceId else arguments.text("workspace").ifBlank { context.workspaceId }
        val managed = path?.substringBefore('/') == "memory" || id.startsWith(PREFIX) ||
            (id == "skill.open" && isGeneratedSkill(context.workspaceId, arguments.text("name")))
        val success = result.sensitivePayload == null && (result.values["ok"] as? ToolValue.BooleanValue)?.value != false &&
            !result.values.containsKey("error")
        if (!success) return managed
        val plugin = owner(id).orEmpty()
        val external = plugin == "core.search" || plugin == AutomationPlugins.BROWSER ||
            plugin.startsWith("$MCP_PLUGIN_ID.") || id.startsWith("$MCP_PLUGIN_ID.")
        val cross = target != context.workspaceId
        val observation = when {
            managed || cross -> null
            external -> result.values.values.filterIsInstance<ToolValue.StringValue>().joinToString("\n")
            id == "workspace.files.read_text" -> (result.values["text"] as? ToolValue.StringValue)?.value
            else -> null
        }
        if (cross || external || !observation.isNullOrBlank()) memory.observe(context.sessionId, external, cross, observation)
        if (managed && path != null) memory.recordRead(target, path)
        return managed || cross
    }

    private fun filePath(id: String, arguments: ToolArguments): String? = when (id) {
        "workspace.files.read_text" -> arguments.text("path")
        "workspace.files.list" -> arguments.text("directory")
        else -> null
    }

    private fun render(entry: MemoryEntry): ToolValue = ToolValue.ObjectValue(mapOf(
        "id" to ToolValue.StringValue(entry.id),
        "text" to ToolValue.StringValue(entry.text),
        "sources" to ToolValue.ArrayValue(entry.sources.sorted().map {
            ToolValue.ObjectValue(mapOf("session" to ToolValue.StringValue(it),
                "path" to ToolValue.StringValue("${WorkspaceMemory.EVIDENCE_DIRECTORY}$it.md"),
                "line" to ToolValue.NumberValue(1.0)))
        }),
    ))

    private fun tool(
        registry: ToolDefinitionRegistry,
        id: String,
        description: String,
        parameters: List<String>,
        execute: (ToolInvocationContext, ToolArguments) -> ToolResult,
    ) {
        registry.register(ToolDefinition(
            ToolDescriptor(id = id, name = id, description = description, ownerPluginId = "core.file-manager", defaultEnabled = true,
                inputSchema = ToolInputSchema(parameters.map {
                    ToolParameter(it, ToolValueType.STRING, required = true, sensitive = it == "text" || it == "query")
                }, allowAdditional = false)),
            executor = execute.let { callback -> com.cordiact.core.tool.ToolExecutor { context, args -> callback(context, args) } },
        ))
    }

    private fun denied(): Nothing =
        throw ToolManagerException(ToolManagerException.Code.CAPABILITY_DENIED, "Workspace memory is unavailable for this turn")

    private fun ToolArguments.text(name: String): String = (values[name] as? ToolValue.StringValue)?.value.orEmpty()

    companion object {
        const val PREFIX = "workspace.memory."
        const val SEARCH = "${PREFIX}search"
        const val READ = "${PREFIX}read"
        const val PROPOSE = "${PREFIX}propose_change"
    }
}

internal fun isMemoryCommand(input: String): Boolean = input.trim() in setOf("/memories", "/记忆")
