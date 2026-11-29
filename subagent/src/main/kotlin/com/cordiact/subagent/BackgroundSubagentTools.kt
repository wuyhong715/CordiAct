package com.cordiact.subagent

import com.cordiact.core.plugin.ContextManagedPlugin
import com.cordiact.core.plugin.ContextPlugin
import com.cordiact.core.plugin.PluginContext
import com.cordiact.core.plugin.PluginKernel
import com.cordiact.core.plugin.PluginToolContributions
import com.cordiact.core.plugin.RuntimeAwarePlugin
import com.cordiact.core.subagent.BACKGROUND_CAPABILITY
import com.cordiact.core.subagent.BACKGROUND_PLUGIN_ID
import com.cordiact.core.subagent.BackgroundLimits
import com.cordiact.core.subagent.BackgroundSubagentService
import com.cordiact.core.subagent.CHILD_MESSAGE_STATUS_TOOL_ID
import com.cordiact.core.subagent.CLOSE_CHILD_TOOL_ID
import com.cordiact.core.subagent.ChildRun
import com.cordiact.core.subagent.ChildRunState
import com.cordiact.core.subagent.ChildSpec
import com.cordiact.core.subagent.QUEUE_CHILD_MESSAGE_TOOL_ID
import com.cordiact.core.subagent.SEND_CHILD_TOOL_ID
import com.cordiact.core.subagent.SPAWN_CHILD_TOOL_ID
import com.cordiact.core.subagent.WAIT_CHILDREN_TOOL_ID
import com.cordiact.core.subagent.backgroundSubagentPluginSpec
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolDefinition
import com.cordiact.core.tool.ToolDescriptor
import com.cordiact.core.tool.ToolExecutor
import com.cordiact.core.tool.ToolInputSchema
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolParameter
import com.cordiact.core.tool.ToolResult
import com.cordiact.core.tool.ToolValue
import com.cordiact.core.tool.ToolValueType

/** Publish the runtime's tool set for the lifetime of its plugin activation. */
class BackgroundSubagentPlugin(
    kernel: PluginKernel,
    contributions: PluginToolContributions,
    runtime: BackgroundSubagentRuntime,
) : RuntimeAwarePlugin {
    override val spec = backgroundSubagentPluginSpec()
    private val registration = ContextManagedPlugin(spec, kernel, object : ContextPlugin {
        override fun start(context: PluginContext) {
            runtime.onEnable()
            context.effect(runtime::onDisable)
            backgroundToolDefinitions(runtime, runtime.limits).forEach { contributions.register(context, it) }
        }
    })

    override fun onRegister() = registration.onRegister()
    override fun onEnable() {
        registration.onRegister()
        registration.onEnable()
    }
    override fun onDisable() = registration.onDisable()
    override fun onUninstall() = registration.onUninstall()
    override fun runtimeStatus() = registration.runtimeStatus()
}

private fun backgroundToolDefinitions(
    service: BackgroundSubagentService,
    limits: BackgroundLimits,
): List<ToolDefinition> = listOf(
    ToolDefinition(spawnDescriptor(limits), ToolExecutor { context, arguments ->
        executeSpawn(service, context, arguments)
    }),
    ToolDefinition(waitDescriptor(limits), ToolExecutor { context, arguments ->
        executeWait(service, context, arguments, limits)
    }),
    ToolDefinition(closeDescriptor(), ToolExecutor { context, arguments ->
        executeClose(service, context, arguments)
    }),
    ToolDefinition(followUpDescriptor(limits), ToolExecutor { context, arguments ->
        executeMessage(arguments, "child_not_idle") { childId, message ->
            ToolResult(values = renderRun(service.send(context, childId, message)))
        }
    }),
    ToolDefinition(queueMessageDescriptor(limits), ToolExecutor { context, arguments ->
        executeMessage(arguments, "message_queue_unavailable") { childId, message ->
            val sequence = service.queueMessage(context, childId, message)
            ToolResult(values = mapOf(
                "ok" to ToolValue.BooleanValue(true),
                "childId" to ToolValue.StringValue(childId),
                "status" to ToolValue.StringValue("queued"),
                "messageId" to ToolValue.StringValue(sequence.toString()),
            ))
        }
    }),
    ToolDefinition(messageStatusDescriptor(), ToolExecutor { context, arguments ->
        executeMessageStatus(service, context, arguments)
    }),
)

private fun spawnDescriptor(limits: BackgroundLimits) = ToolDescriptor(
    id = SPAWN_CHILD_TOOL_ID,
    name = "spawn_child",
    description = """
        Start a background subagent and return its ID. Give it a self-contained task because it
        has its own conversation. Up to ${limits.maxRunningChildren} children can run at once.
    """.trimIndent(),
    inputSchema = ToolInputSchema(
        parameters = listOf(
            ToolParameter(
                name = "label",
                type = ToolValueType.STRING,
                required = true,
                description = "3-5 word display name, used to identify the child later.",
                maxLength = 120,
            ),
            ToolParameter(
                name = "prompt",
                type = ToolValueType.STRING,
                required = true,
                description = "Self-contained task.",
            ),
        ),
    ),
    ownerPluginId = BACKGROUND_PLUGIN_ID,
    defaultEnabled = true,
    requiredCapabilities = setOf(BACKGROUND_CAPABILITY),
    // Fast by construction: admission is synchronous and the turn runs elsewhere.
    timeoutMs = 30_000,
    concurrencySafe = true,
)

private fun waitDescriptor(limits: BackgroundLimits) = ToolDescriptor(
    id = WAIT_CHILDREN_TOOL_ID,
    name = "wait_children",
    description = """
        Wait for any selected child to finish and return all child states. Omit child_ids to wait
        on all running children. Timeout: ${limits.minWaitMillis}–${limits.maxWaitMillis} ms.
    """.trimIndent(),
    inputSchema = ToolInputSchema(
        parameters = listOf(
            ToolParameter(
                name = "child_ids",
                type = ToolValueType.ARRAY,
                description = "Session ids to wait on. Omit to wait on all running children.",
                itemType = ToolValueType.STRING,
                maxItems = 64,
            ),
            ToolParameter(
                name = "timeout_ms",
                type = ToolValueType.INTEGER,
                description = "How long to wait. Defaults to ${limits.defaultWaitMillis}.",
                minimum = 1.0,
                maximum = limits.maxWaitMillis.toDouble(),
            ),
        ),
    ),
    ownerPluginId = BACKGROUND_PLUGIN_ID,
    defaultEnabled = true,
    requiredCapabilities = setOf(BACKGROUND_CAPABILITY),
    // The host timeout must exceed the longest wait the schema allows, or the tool is killed
    // while it is still legitimately waiting.
    timeoutMs = limits.maxWaitMillis + 30_000,
    concurrencySafe = true,
)

private fun closeDescriptor() = ToolDescriptor(
    id = CLOSE_CHILD_TOOL_ID,
    name = "close_child",
    description = "Close a child, cancelling active work and discarding queued messages. Its transcript stays available.",
    inputSchema = ToolInputSchema(
        parameters = listOf(
            ToolParameter(
                name = "child_id",
                type = ToolValueType.STRING,
                required = true,
                description = "Session id returned by spawn_child.",
            ),
        ),
    ),
    ownerPluginId = BACKGROUND_PLUGIN_ID,
    defaultEnabled = true,
    requiredCapabilities = setOf(BACKGROUND_CAPABILITY),
    timeoutMs = 15_000,
    concurrencySafe = true,
)

private fun followUpDescriptor(limits: BackgroundLimits) = ToolDescriptor(
    id = SEND_CHILD_TOOL_ID,
    name = "follow_up_child",
    description = "Start a new turn in an idle child, retaining its transcript. For a running child, queue a message instead.",
    inputSchema = messageSchema(limits, "Self-contained follow-up task."),
    ownerPluginId = BACKGROUND_PLUGIN_ID,
    defaultEnabled = true,
    requiredCapabilities = setOf(BACKGROUND_CAPABILITY),
    timeoutMs = 30_000,
    concurrencySafe = true,
)

private fun queueMessageDescriptor(limits: BackgroundLimits) = ToolDescriptor(
    id = QUEUE_CHILD_MESSAGE_TOOL_ID,
    name = "queue_child_message",
    description = "Queue task guidance for the child's next model round without starting a turn. The receipt confirms queueing.",
    inputSchema = messageSchema(limits, "Message for the child."),
    ownerPluginId = BACKGROUND_PLUGIN_ID,
    defaultEnabled = true,
    requiredCapabilities = setOf(BACKGROUND_CAPABILITY),
    timeoutMs = 15_000,
    concurrencySafe = true,
)

private fun messageStatusDescriptor() = ToolDescriptor(
    id = CHILD_MESSAGE_STATUS_TOOL_ID,
    name = "child_message_status",
    description = "Check a queued child message receipt: queued, delivering, delivered, outcome_unknown, or cancelled. Older receipts expire.",
    inputSchema = ToolInputSchema(parameters = listOf(
        ToolParameter("child_id", ToolValueType.STRING, required = true, description = "Child ID from the queue receipt."),
        ToolParameter("message_id", ToolValueType.STRING, required = true, description = "Message ID from the queue receipt.", maxLength = 19),
    )),
    ownerPluginId = BACKGROUND_PLUGIN_ID,
    defaultEnabled = true,
    requiredCapabilities = setOf(BACKGROUND_CAPABILITY),
    timeoutMs = 15_000,
    concurrencySafe = true,
)

private fun messageSchema(limits: BackgroundLimits, description: String) = ToolInputSchema(
    parameters = listOf(
        ToolParameter("child_id", ToolValueType.STRING, required = true, description = "Child ID from spawn_child."),
        ToolParameter("message", ToolValueType.STRING, required = true, description = description, maxLength = limits.maxMessageChars),
    ),
)

private fun executeSpawn(
    service: BackgroundSubagentService,
    context: ToolInvocationContext,
    arguments: ToolArguments,
): ToolResult {
    val label = (arguments.values["label"] as? ToolValue.StringValue)?.value?.trim().orEmpty()
    val prompt = (arguments.values["prompt"] as? ToolValue.StringValue)?.value?.trim().orEmpty()
    if (label.isEmpty()) return error("invalid_arguments", "label must not be empty")
    if (prompt.isEmpty()) return error("invalid_arguments", "prompt must not be empty")
    val sessionId = context.sessionId
        ?: return error("no_session", "spawn_child requires a calling Session")

    val run = service.spawn(
        ChildSpec(
            workspaceId = context.workspaceId,
            parentSessionId = sessionId,
            label = label,
            prompt = prompt,
        ),
        context,
    )
    if (run.state == ChildRunState.FAILED && run.sessionId.isBlank()) {
        return error("spawn_refused", run.diagnostic ?: "The delegated task was refused")
    }
    return ToolResult(values = renderRun(run))
}

private fun executeWait(
    service: BackgroundSubagentService,
    context: ToolInvocationContext,
    arguments: ToolArguments,
    limits: BackgroundLimits,
): ToolResult {
    val ids = (arguments.values["child_ids"] as? ToolValue.ArrayValue)
        ?.values
        ?.mapNotNull { (it as? ToolValue.StringValue)?.value }
        .orEmpty()
    val timeout = (arguments.values["timeout_ms"] as? ToolValue.NumberValue)?.value
        ?.toLong()
        ?: limits.defaultWaitMillis

    val runs = try {
        service.waitFor(context, ids, timeout)
    } catch (failure: IllegalArgumentException) {
        return error("invalid_wait_target", failure.message ?: "Invalid child")
    }
    return ToolResult(
        values = linkedMapOf(
            "children" to ToolValue.ArrayValue(runs.map(::renderRunObject)),
            "running" to ToolValue.NumberValue(runs.count { it.state == ChildRunState.RUNNING }.toDouble()),
        ),
    )
}

private fun executeClose(
    service: BackgroundSubagentService,
    context: ToolInvocationContext,
    arguments: ToolArguments,
): ToolResult {
    val childId = (arguments.values["child_id"] as? ToolValue.StringValue)?.value?.trim().orEmpty()
    if (childId.isEmpty()) return error("invalid_arguments", "child_id must not be empty")
    return try {
        ToolResult(values = renderRun(service.close(context, childId)))
    } catch (failure: IllegalArgumentException) {
        error("unknown_child", failure.message ?: "Unknown child")
    }
}

private fun executeMessage(
    arguments: ToolArguments,
    unavailableError: String,
    send: (childId: String, message: String) -> ToolResult,
): ToolResult {
    val childId = (arguments.values["child_id"] as? ToolValue.StringValue)?.value?.trim().orEmpty()
    val message = (arguments.values["message"] as? ToolValue.StringValue)?.value?.trim().orEmpty()
    if (childId.isEmpty()) return error("invalid_arguments", "child_id must not be empty")
    if (message.isEmpty()) return error("invalid_arguments", "message must not be empty")
    return try {
        send(childId, message)
    } catch (failure: IllegalStateException) {
        error(unavailableError, failure.message ?: "The child cannot accept a message")
    } catch (failure: IllegalArgumentException) {
        error("unknown_child", failure.message ?: "Unknown child")
    }
}

private fun executeMessageStatus(
    service: BackgroundSubagentService,
    context: ToolInvocationContext,
    arguments: ToolArguments,
): ToolResult {
    val childId = (arguments.values["child_id"] as? ToolValue.StringValue)?.value?.trim().orEmpty()
    val messageId = (arguments.values["message_id"] as? ToolValue.StringValue)?.value.orEmpty()
    val sequence = messageId.toLongOrNull()?.takeIf { it > 0 && it.toString() == messageId }
    if (childId.isEmpty() || sequence == null) return error("invalid_arguments", "Provide the child ID and message ID from the queue receipt")
    val status = service.messageStatus(context, childId, sequence)
        ?: return error("message_unavailable", "No retained receipt for that child and message")
    return ToolResult(values = mapOf(
        "ok" to ToolValue.BooleanValue(true),
        "childId" to ToolValue.StringValue(childId),
        "messageId" to ToolValue.StringValue(messageId),
        "status" to ToolValue.StringValue(status.name.lowercase()),
    ))
}

private fun renderRun(run: ChildRun): Map<String, ToolValue> = linkedMapOf(
    "ok" to ToolValue.BooleanValue(run.state != ChildRunState.FAILED || run.sessionId.isNotBlank()),
    "childId" to ToolValue.StringValue(run.sessionId),
    "label" to ToolValue.StringValue(run.label),
    "state" to ToolValue.StringValue(run.state.name),
    "text" to (run.result?.text?.let { ToolValue.StringValue(it) } ?: ToolValue.NullValue),
    "diagnostic" to (run.diagnostic?.let { ToolValue.StringValue(it) } ?: ToolValue.NullValue),
)

private fun renderRunObject(run: ChildRun): ToolValue = ToolValue.ObjectValue(
    linkedMapOf(
        "childId" to ToolValue.StringValue(run.sessionId),
        "label" to ToolValue.StringValue(run.label),
        "state" to ToolValue.StringValue(run.state.name),
        "text" to (run.result?.text?.let { ToolValue.StringValue(it) } ?: ToolValue.NullValue),
        "diagnostic" to (run.diagnostic?.let { ToolValue.StringValue(it) } ?: ToolValue.NullValue),
    ),
)

private fun error(code: String, message: String) = ToolResult(
    values = linkedMapOf(
        "ok" to ToolValue.BooleanValue(false),
        "error" to ToolValue.StringValue(code),
        "message" to ToolValue.StringValue(message),
    ),
)
