package com.cordiact.model.providers

import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.ModelMessage
import com.cordiact.core.conversation.ModelToolCall
import com.cordiact.core.conversation.ModelToolSpec
import com.cordiact.core.tool.MAX_TOOL_SEARCH_QUERY_CHARS
import com.cordiact.core.tool.TOOL_SEARCH_TOOL_ID
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.toolloop.ToolDispatcher
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Model exposure for one turn. The dispatcher still owns execution authorization. */
internal class ToolRoundCatalog(
    tools: List<ModelToolSpec>,
    private val search: ((ToolInvocationContext, String, Set<String>) -> List<String>)?,
    private val restrictToAdvertised: Boolean = false,
) {
    private val deferred = tools.filter { search != null && it.deferred }.associateBy { it.name }
    private val active = tools.filter { it.name !in deferred }.sortedBy { it.name }.map(::wireTool).toMutableList().apply {
        if (deferred.isNotEmpty()) add(SEARCH_TOOL)
    }
    private val pending = linkedSetOf<String>()
    private val activated = hashSetOf<String>()

    @Synchronized fun currentTools(): List<ModelToolSpec> = active.toList()

    /** Append only at the model boundary, so parallel calls cannot use newly found tools. */
    @Synchronized fun beginRound(
        messages: List<ModelMessage>,
        fitsInput: (List<ModelMessage>, List<ModelToolSpec>) -> Boolean,
    ): List<ModelToolSpec> {
        for (candidate in planAdditions(messages, fitsInput)) {
            active += candidate
            activated += candidate.name
        }
        pending.clear()
        return currentTools()
    }

    @Synchronized fun toolsForBudget(
        messages: List<ModelMessage>,
        fitsInput: (List<ModelMessage>, List<ModelToolSpec>) -> Boolean,
    ): List<ModelToolSpec> = active + planAdditions(messages, fitsInput)

    private fun planAdditions(
        messages: List<ModelMessage>,
        fitsInput: (List<ModelMessage>, List<ModelToolSpec>) -> Boolean,
    ): List<ModelToolSpec> {
        val additions = mutableListOf<ModelToolSpec>()
        for (name in pending) {
            val candidate = wireTool(deferred.getValue(name))
            if (fitsInput(messages, active + additions + candidate)) additions += candidate
        }
        return additions
    }

    fun dispatch(context: ToolInvocationContext, call: ModelToolCall, dispatcher: ToolDispatcher): ModelMessage {
        if (call.name == TOOL_SEARCH_TOOL_ID) return discover(context, call)
        if ((deferred.isNotEmpty() || restrictToAdvertised) && synchronized(this) { active.none { it.name == call.name } }) {
            val message = if (call.name in deferred) "Discover this tool before calling it." else "Tool unavailable for this turn."
            return result(call, message, false)
        }
        return dispatcher.dispatch(context, call)
    }

    @Synchronized private fun discover(context: ToolInvocationContext, call: ModelToolCall): ModelMessage {
        if (search == null || deferred.isEmpty()) return result(call, "Tool search unavailable.", false)
        val query = parseQuery(call.argumentsJson)
            ?: return result(call, "Provide a nonempty tool search query.", false)
        val eligible = deferred.keys.filterTo(linkedSetOf()) {
            it !in activated && it !in pending && context.delegatedToolAdmission?.invoke(it) != false
        }
        val found = try {
            search(context, query, eligible).filter(eligible::contains).distinct()
        } catch (_: Exception) {
            return result(call, "Tool catalog unavailable.", false)
        }
        pending.addAll(found)
        val body = JsonObject().apply {
            add("matches", JsonArray().apply { found.forEach { add(wireName(it)) } })
        }.toString()
        return result(call, body)
    }

    private fun result(call: ModelToolCall, text: String, success: Boolean = true) = ModelMessage(
        MessageRole.TOOL, text, toolCallId = call.id, toolName = call.name, toolSuccess = success,
    )

    private fun wireTool(tool: ModelToolSpec) = tool.copy(registration = null, deferred = false)

    private fun parseQuery(raw: String): String? = runCatching {
        require(raw.length <= MAX_TOOL_SEARCH_QUERY_CHARS * 6 + 64)
        val arguments = JsonParser.parseString(raw).asJsonObject
        require(arguments.keySet() == setOf("query"))
        val value = arguments.getAsJsonPrimitive("query")
        require(value.isString)
        value.asString.trim().takeIf { it.length in 1..MAX_TOOL_SEARCH_QUERY_CHARS }
    }.getOrNull()

    private companion object {
        val SEARCH_TOOL = ModelToolSpec(
            TOOL_SEARCH_TOOL_ID,
            "Find tools by capability. Use matching tools only once they appear in the tool list.",
            """{"type":"object","properties":{"query":{"type":"string","minLength":1,"maxLength":$MAX_TOOL_SEARCH_QUERY_CHARS}},"required":["query"],"additionalProperties":false}""",
        )
    }
}
