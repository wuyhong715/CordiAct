package com.cordiact.subagent

import com.cordiact.core.plugin.ContextManagedPlugin
import com.cordiact.core.plugin.ContextPlugin
import com.cordiact.core.plugin.PluginContext
import com.cordiact.core.plugin.PluginKernel
import com.cordiact.core.plugin.PluginToolContributions
import com.cordiact.core.plugin.RuntimeAwarePlugin
import com.cordiact.core.subagent.SUBAGENT_DELEGATE_CAPABILITY
import com.cordiact.core.subagent.SUBAGENT_LIST_TOOL_ID
import com.cordiact.core.subagent.SUBAGENT_PLUGIN_ID
import com.cordiact.core.subagent.SUBAGENT_TOOL_ID
import com.cordiact.core.subagent.ChildSpec
import com.cordiact.core.subagent.SubagentRuntimeService
import com.cordiact.core.subagent.subagentPluginSpec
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
import com.cordiact.core.toolloop.ToolLoopStop

/**
 * Host timeout for one delegation call.
 *
 * Mandatory, not a preference: [com.cordiact.core.tool.ToolManagerService] only leaves the
 * caller's thread when a tool declares a timeout, and the caller is the turn's own thread. An
 * undeclared timeout would freeze the UI for the whole child turn.
 */
private const val DELEGATE_TIMEOUT_MS = 300_000L

class SubagentPlugin(
    kernel: PluginKernel,
    contributions: PluginToolContributions,
    runtime: SubagentRuntime,
) : RuntimeAwarePlugin {
    override val spec = subagentPluginSpec()
    private val registration = ContextManagedPlugin(spec, kernel, object : ContextPlugin {
        override fun start(context: PluginContext) {
            runtime.onEnable()
            context.effect(runtime::onDisable)
            contributions.register(context, ToolDefinition(delegateDescriptor(), ToolExecutor { invocation, arguments ->
                check(context.isContributionActive()) { "Subagent tools were withdrawn" }
                executeDelegate(runtime, invocation, arguments)
            }))
            contributions.register(context, ToolDefinition(listChildrenDescriptor(), ToolExecutor { invocation, _ ->
                check(context.isContributionActive()) { "Subagent tools were withdrawn" }
                executeListChildren(runtime, invocation)
            }))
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

private fun delegateDescriptor() = ToolDescriptor(
    id = SUBAGENT_TOOL_ID,
    name = "delegate_task",
    description = """
        Run one subagent task and wait for its answer. The child has its own conversation, so
        provide a self-contained task. Returns the result and child session ID.
    """.trimIndent(),
    inputSchema = ToolInputSchema(
        parameters = listOf(
            ToolParameter(
                name = "label",
                type = ToolValueType.STRING,
                required = true,
                description = "Short label for the child session.",
                maxLength = 120,
            ),
            ToolParameter(
                name = "prompt",
                type = ToolValueType.STRING,
                required = true,
                description = "Task, relevant context, constraints, and expected result.",
            ),
            ToolParameter(name = "preset", type = ToolValueType.STRING, required = false, maxLength = 49,
                description = "Optional workspace subagent preset ID listed by list_children."),
        ),
    ),
    ownerPluginId = SUBAGENT_PLUGIN_ID,
    defaultEnabled = true,
    requiredCapabilities = setOf(SUBAGENT_DELEGATE_CAPABILITY),
    timeoutMs = DELEGATE_TIMEOUT_MS,
    // Children are separate Sessions with separate transcripts; nothing is shared but the
    // read-only Workspace, whose tools are themselves safe to call concurrently.
    concurrencySafe = true,
)

private fun listChildrenDescriptor() = ToolDescriptor(
    id = SUBAGENT_LIST_TOOL_ID,
    name = "list_children",
    description = "List this session's children, their transcript IDs, and available workspace subagent presets.",
    inputSchema = ToolInputSchema(),
    ownerPluginId = SUBAGENT_PLUGIN_ID,
    defaultEnabled = true,
    requiredCapabilities = setOf(SUBAGENT_DELEGATE_CAPABILITY),
    timeoutMs = 10_000L,
    concurrencySafe = true,
)

private fun executeDelegate(
    runtime: SubagentRuntimeService,
    context: ToolInvocationContext,
    arguments: ToolArguments,
): ToolResult {
    val label = (arguments.values["label"] as? ToolValue.StringValue)?.value?.trim().orEmpty()
    val prompt = (arguments.values["prompt"] as? ToolValue.StringValue)?.value?.trim().orEmpty()
    val preset = (arguments.values["preset"] as? ToolValue.StringValue)?.value
    if (label.isEmpty()) return error("invalid_arguments", "label must not be empty")
    if (prompt.isEmpty()) return error("invalid_arguments", "prompt must not be empty")
    if (preset != null && !Regex("[a-z][a-z0-9-]{1,23}\\.[a-z][a-z0-9-]{1,23}").matches(preset)) {
        return error("invalid_arguments", "preset must be an exact workspace preset ID")
    }

    val sessionId = context.sessionId
        ?: return error("no_session", "delegate_task requires a calling Session")

    // The deadline is computed once, here, from the host timeout. A nested delegation receives
    // its parent's remaining budget rather than a fresh one, so recursion cannot extend it.
    val deadline = System.currentTimeMillis() + DELEGATE_TIMEOUT_MS

    val result = runtime.runChild(
        spec = ChildSpec(
            workspaceId = context.workspaceId,
            parentSessionId = sessionId,
            label = label,
            prompt = prompt,
            presetId = preset,
        ),
        parent = context,
        deadlineAtMillis = deadline,
    )

    return ToolResult(
        values = linkedMapOf(
            "ok" to ToolValue.BooleanValue(result.stop == ToolLoopStop.COMPLETED),
            "childSessionId" to ToolValue.StringValue(result.sessionId),
            "label" to ToolValue.StringValue(result.label),
            "stop" to ToolValue.StringValue(result.stop.name),
            "text" to ToolValue.StringValue(result.text),
            "truncated" to ToolValue.BooleanValue(result.truncated),
            "note" to ToolValue.StringValue(
                if (result.stop == ToolLoopStop.COMPLETED) {
                    "The subagent's full transcript is in Session ${result.sessionId}."
                } else {
                    "The subagent did not finish (${result.stop}). Any text above is partial."
                },
            ),
        ),
    )
}

private fun executeListChildren(
    runtime: SubagentRuntime,
    context: ToolInvocationContext,
): ToolResult {
    val sessionId = context.sessionId
        ?: return error("no_session", "list_children requires a calling Session")
    if (!runtime.ownsActiveSession(context)) return error("no_session", "list_children requires an active session in this workspace")
    val children = runtime.listChildren(sessionId)
    val presets = runtime.listPresets(context)
    return ToolResult(
        values = linkedMapOf(
            "children" to ToolValue.ArrayValue(
                children.map { child ->
                    ToolValue.ObjectValue(
                        linkedMapOf(
                            "sessionId" to ToolValue.StringValue(child.sessionId),
                            "label" to (child.label?.let { ToolValue.StringValue(it) } ?: ToolValue.NullValue),
                            "createdAtMillis" to ToolValue.NumberValue(child.createdAtMillis.toDouble()),
                        ),
                    )
                },
            ),
        ).apply {
            if (presets.isNotEmpty()) put("presets", ToolValue.ArrayValue(presets.map {
                ToolValue.ObjectValue(mapOf("id" to ToolValue.StringValue(it.id), "title" to ToolValue.StringValue(it.title),
                    "source" to ToolValue.StringValue(it.source)))
            }))
        },
    )
}

private fun error(code: String, message: String) = ToolResult(
    values = linkedMapOf(
        "ok" to ToolValue.BooleanValue(false),
        "error" to ToolValue.StringValue(code),
        "message" to ToolValue.StringValue(message),
    ),
)
