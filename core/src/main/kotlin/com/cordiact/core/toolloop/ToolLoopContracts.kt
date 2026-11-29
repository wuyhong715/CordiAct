package com.cordiact.core.toolloop

import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.ModelMessage
import com.cordiact.core.conversation.ModelToolCall
import com.cordiact.core.plugin.ManagedPlugin
import com.cordiact.core.plugin.PluginSpec
import com.cordiact.core.plugin.PluginTarget
import com.cordiact.core.tool.ToolInvocationContext

const val TOOL_LOOP_PLUGIN_ID = "core.tool-loop"
const val TOOL_LOOP_VERSION = "0.1.0"

fun toolLoopPluginSpec() = PluginSpec(
    id = TOOL_LOOP_PLUGIN_ID,
    version = TOOL_LOOP_VERSION,
    target = PluginTarget.ANDROID_NATIVE,
    // Dispatch goes through the tool manager, which already owns enablement, ownership and
    // capability checks. The loop must not re-implement any of those.
    dependencies = setOf("core.workspace-manager", "core.tool-manager"),
)

/**
 * Bounds one turn's tool usage.
 *
 * Every field exists because a model can otherwise loop indefinitely: it asks for a tool, gets
 * a result, and asks again. Without a cap the only stopping condition would be the user
 * cancelling, which means a runaway turn costs real money before anyone notices.
 */
data class ToolLoopLimits(
    /** Maximum model round trips. One round trip may request several tools. */
    val maxRounds: Int = 8,
    /** Maximum tool executions across the whole turn. */
    val maxToolCalls: Int = 24,
    /** Characters of a single tool result handed back to the model. */
    val maxResultChars: Int = 32_000,
    /**
     * How many of the most recent tool results stay verbatim.
     *
     * Older results are folded to a one-line stub: a turn with two dozen calls otherwise carries
     * every result in full until it ends, and most of that text stopped mattering immediately.
     * Zero disables folding.
     */
    val foldToolResultsAfter: Int = 6,
) {
    init {
        require(maxRounds > 0) { "maxRounds must be positive" }
        require(maxToolCalls > 0) { "maxToolCalls must be positive" }
        require(maxResultChars > 0) { "maxResultChars must be positive" }
        require(foldToolResultsAfter >= 0) { "foldToolResultsAfter must not be negative" }
    }
}

/** Why the loop stopped. Recorded so a truncated turn is explainable rather than mysterious. */
enum class ToolLoopStop {
    /** The model produced a final answer. */
    COMPLETED,

    /** The round budget ran out; the model was not asked again. */
    ROUND_LIMIT,

    /** The tool-call budget ran out. */
    CALL_LIMIT,

    /** The user cancelled. */
    CANCELLED,

    /** The model or the transport failed. */
    FAILED,
}

/**
 * Applies one turn's tool requests and produces the messages to send back.
 *
 * This is the seam the loop drives: it takes what the model asked for, executes it through the
 * manager, and returns role-correct messages. Keeping dispatch behind an interface lets the
 * loop be verified without a tool manager, and keeps the manager unaware of the loop.
 */
fun interface ToolDispatcher {
    /** Executes one call and returns the tool result message for [call]. Never throws. */
    fun dispatch(context: ToolInvocationContext, call: ModelToolCall): ModelMessage
}

/**
 * Result of a single round: either more tools are needed or the answer arrived.
 *
 * [text] accumulates deltas so the caller still sees streaming output while a tool round is in
 * progress; a turn that ends in tool use must not have shown the user nothing.
 */
data class ToolLoopRound(
    val text: String,
    val calls: List<ModelToolCall>,
    val events: List<ModelEvent>,
    val continuation: com.cordiact.core.conversation.ModelContinuation? = null,
)

class ModelRoundFailure(val failure: com.cordiact.core.conversation.ModelEvent.Failed) : Exception(failure.message)

/** The host refused or failed to prepare a round before handing it to the model adapter. */
class ModelRoundNotDispatched(message: String, cause: Exception? = null) : IllegalStateException(message, cause)

sealed interface ToolLoopOutcome {
    /** Final answer reached after [rounds] round trips. */
    data class Completed(val text: String, val rounds: Int, val evidence: List<ToolEvidence> = emptyList()) : ToolLoopOutcome

    /** Stopped without a final answer. [reason] says why, [lastText] is whatever was produced. */
    data class Stopped(
        val reason: ToolLoopStop,
        val rounds: Int,
        val lastText: String,
        val evidence: List<ToolEvidence> = emptyList(),
        val failure: com.cordiact.core.conversation.ModelEvent.Failed? = null,
    ) : ToolLoopOutcome
}

/**
 * Host-only evidence a tool produced during the turn.
 *
 * It travels beside the model-facing messages rather than inside them, so persisting it can
 * never change what a provider is asked to serialise.
 */
data class ToolEvidence(
    val toolId: String,
    val metadataJson: String,
)

interface ToolLoopService {
    /**
     * Runs the loop.
     *
     * [send] performs one model round trip with the accumulated messages and returns what it
     * produced. The loop owns the message list from then on, because appending assistant tool
     * requests and their results in the right shape is the part that must be identical for
     * every provider.
     * A host may throw [ModelRoundNotDispatched] only before attempting adapter dispatch.
     */
    fun run(
        context: ToolInvocationContext,
        initialMessages: List<ModelMessage>,
        dispatcher: ToolDispatcher,
        send: (List<ModelMessage>) -> ToolLoopRound,
    ): ToolLoopOutcome = run(context, initialMessages, dispatcher, null, send)

    /** Optional, single extra round after the tool budget is reached; must not advertise tools. */
    fun run(
        context: ToolInvocationContext,
        initialMessages: List<ModelMessage>,
        dispatcher: ToolDispatcher,
        finalizeWithoutTools: ((List<ModelMessage>) -> ToolLoopRound)?,
        send: (List<ModelMessage>) -> ToolLoopRound,
    ): ToolLoopOutcome
}

/**
 * Runs model/tool rounds until the model answers or a budget is exhausted.
 *
 * The loop is deliberately provider-agnostic and does not touch storage: it appends messages to
 * the list it is given and hands that list to [ToolLoopService.run]'s callback. Persisting the
 * transcript remains the session layer's job, so a failed round cannot leave a half-written
 * conversation behind.
 */
class ToolLoopPlugin(
    private val limits: ToolLoopLimits = ToolLoopLimits(),
    private val gate: com.cordiact.core.context.ToolOutputGate? = null,
    /**
     * Agent messages and background reports, delivered at round boundaries.
     *
     * Null in tests and in compositions without background work. The loop is the only place a
     * turn can be extended mid-flight: the model request itself is never interrupted.
     */
    private val inbox: com.cordiact.core.inbox.AgentInbox? = null,
    private val parentMessages: com.cordiact.core.inbox.ParentAgentInbox? = null,
    private val maxReportsPerRound: Int = 8,
    /**
     * Called once reports have actually been handed to a model request.
     *
     * A corresponding start-of-turn notice can be retired here once the provider returns.
     */
    private val onReportsDelivered: ((List<com.cordiact.core.inbox.InboxItem>) -> Unit)? = null,
    private val limitsForWorkspace: ((String, ToolLoopLimits) -> ToolLoopLimits)? = null,
) : ManagedPlugin, ToolLoopService {

    override val spec: PluginSpec = toolLoopPluginSpec()

    @Volatile
    private var enabled = false

    override fun onEnable() {
        enabled = true
    }

    override fun onDisable() {
        enabled = false
    }

    override fun run(
        context: ToolInvocationContext,
        initialMessages: List<ModelMessage>,
        dispatcher: ToolDispatcher,
        finalizeWithoutTools: ((List<ModelMessage>) -> ToolLoopRound)?,
        send: (List<ModelMessage>) -> ToolLoopRound,
    ): ToolLoopOutcome {
        check(enabled) { "Tool loop plugin is not enabled" }

        val turnLimits = limitsForWorkspace?.invoke(context.workspaceId, limits) ?: limits
        val messages = initialMessages.toMutableList()
        var rounds = 0
        var calls = 0
        var lastText = ""
        val evidence = mutableListOf<ToolEvidence>()
        val lifecycleIds = hashSetOf<String>()

        // Keep the workspace's call and result limits within the turn's context allowance.
        val resultBudget = context.toolOutputContextTokens
        val effectiveCallLimit = when {
            resultBudget == null -> turnLimits.maxToolCalls
            resultBudget < 256 -> 0
            else -> (resultBudget / 2048).coerceIn(1, turnLimits.maxToolCalls)
        }
        val admittedResultChars = resultBudget?.let {
            (it / effectiveCallLimit.coerceAtLeast(1) - 128).coerceIn(1, turnLimits.maxResultChars)
        } ?: turnLimits.maxResultChars

        fun runRound(request: (List<ModelMessage>) -> ToolLoopRound, includeTools: Boolean): ToolLoopRound {
            val childId = context.sessionId
            val inputId = context.delegatedInputMessageId
            var delivered = emptyList<com.cordiact.core.inbox.InboxItem>()
            var guidance: com.cordiact.core.inbox.ParentMessageClaim? = null
            fun render(items: List<com.cordiact.core.inbox.InboxItem>): ModelMessage? =
                com.cordiact.core.inbox.ChildReportRenderer.render(items)?.let {
                    ModelMessage(role = com.cordiact.core.conversation.MessageRole.USER, content = it)
                }
            val prepared = try {
                delivered = childId?.let { inbox?.drain(it, maxReportsPerRound) }.orEmpty()
                render(delivered)?.let(messages::add)
                if (childId != null && inputId != null) {
                    val fitsModelInput = context.fitsModelInput
                    guidance = parentMessages?.claim(childId, inputId, maxReportsPerRound) { items ->
                        fitsModelInput == null || fitsModelInput(messages + requireNotNull(render(items)), includeTools)
                    }
                    guidance?.let { render(it.items)?.let(messages::add) }
                }
                messages.toList()
            } catch (failure: Exception) {
                if (delivered.isNotEmpty()) inbox?.requeue(delivered)
                guidance?.let { parentMessages?.release(it) }
                throw failure
            }
            val response = try {
                request(prepared)
            } catch (failure: Exception) {
                if (delivered.isNotEmpty()) inbox?.requeue(delivered)
                guidance?.let {
                    if (failure is ModelRoundNotDispatched) parentMessages?.release(it)
                    else parentMessages?.settle(it, delivered = false)
                }
                throw failure
            }
            guidance?.let { parentMessages?.settle(it, delivered = true) }
            if (delivered.isNotEmpty()) {
                runCatching { onReportsDelivered?.invoke(delivered) }
            }
            return response
        }

        while (rounds < turnLimits.maxRounds) {
            rounds++

            // Fold results the model has already moved past, so a long turn does not pay for
            // text it stopped reading several calls ago.
            if (turnLimits.foldToolResultsAfter > 0) {
                val folded = com.cordiact.core.context.ToolResultFolder.fold(messages, turnLimits.foldToolResultsAfter)
                if (folded !== messages) {
                    messages.clear()
                    messages.addAll(folded)
                }
            }

            val round = try {
                runRound(send, includeTools = true)
            } catch (e: Exception) {
                // A transport or provider failure ends the turn; retrying inside the loop would
                // duplicate whatever the model already streamed.
                return ToolLoopOutcome.Stopped(ToolLoopStop.FAILED, rounds, lastText, evidence.toList(), (e as? ModelRoundFailure)?.failure)
            }
            lastText = round.text.ifBlank { lastText }

            if (round.calls.isEmpty()) {
                if (lastText.isBlank()) {
                    return ToolLoopOutcome.Stopped(ToolLoopStop.FAILED, rounds, lastText, evidence.toList())
                }
                return ToolLoopOutcome.Completed(lastText, rounds, evidence.toList())
            }

            // Record what the model asked for before the results, or the next request has tool
            // messages with no request to answer.
            messages += ModelMessage(
                role = com.cordiact.core.conversation.MessageRole.ASSISTANT,
                content = round.text,
                toolCalls = round.calls,
                continuation = round.continuation,
            )

            for (call in round.calls) {
                if (calls >= effectiveCallLimit) {
                    messages += ModelMessage(
                        role = com.cordiact.core.conversation.MessageRole.TOOL,
                        content = "Tool call limit reached; no further tools will run this turn.",
                        toolSuccess = false,
                        toolCallId = call.id,
                        toolName = call.name,
                    )
                    continue
                }
                calls++
                val registration = context.toolRegistrations[call.name]
                val invocation = com.cordiact.core.tool.ToolHistoryInvocation()
                // Duplicate provider IDs must not attach a second tool's provenance to the first
                // trace row. Only the host lifecycle ID changes; wire IDs stay verbatim.
                var lifecycleId = call.id
                while (!lifecycleIds.add(lifecycleId)) lifecycleId = java.util.UUID.randomUUID().toString()
                context.onEvent?.invoke(
                    ModelEvent.ToolCallStarted(
                        callId = lifecycleId,
                        toolName = call.name,
                        argumentsJson = if (registration?.hasSensitiveArguments == false) {
                            call.argumentsJson.take(600)
                        } else "",
                    )
                )
                val startMs = System.currentTimeMillis()
                val dispatched = dispatcher.dispatch(context.copy(onEvent = null, historyInvocation = invocation), call)
                val duration = System.currentTimeMillis() - startMs
                val isSuccess = dispatched.toolSuccess ?:
                    (!dispatched.content.startsWith("Error:") && !dispatched.content.startsWith("{\"error\""))
                val receipt = dispatched.toolHistoryReceipt
                val provenance = receipt?.provenance?.takeIf {
                    isSuccess && !dispatched.suppressToolHistorySummary && dispatched.toolCallId == call.id &&
                        receipt.invocation === invocation && receipt.registration === registration
                }
                val suppressSummary = dispatched.suppressToolHistorySummary || registration?.hasSensitiveArguments == true
                val result = if (receipt == null && !dispatched.suppressToolHistorySummary) dispatched else {
                    dispatched.copy(toolHistoryReceipt = null, suppressToolHistorySummary = false)
                }
                context.onEvent?.invoke(
                    ModelEvent.ToolCallCompleted(
                        callId = lifecycleId,
                        toolName = call.name,
                        success = isSuccess,
                        durationMillis = duration,
                        summary = if (suppressSummary) null else result.content.take(120),
                        provenance = provenance,
                    )
                )
                result.metadataJson?.let { evidence += ToolEvidence(call.name, it) }
                val targetSessionId = context.sessionId ?: "ephemeral"
                val resultLimit = if (suppressSummary) turnLimits.maxResultChars else admittedResultChars
                val gatedResult = gate?.takeUnless { suppressSummary }?.gate(targetSessionId, result, resultLimit)
                    ?: if (result.content.length > resultLimit) {
                        result.copy(
                            content = result.content.take(resultLimit).trimEnd { it.isHighSurrogate() } +
                                "\n...[truncated ${result.content.length - resultLimit} chars]"
                        )
                    } else result
                messages += gatedResult
            }

            val limit = when {
                calls >= effectiveCallLimit -> ToolLoopStop.CALL_LIMIT
                rounds >= turnLimits.maxRounds -> ToolLoopStop.ROUND_LIMIT
                else -> continue
            }
            if (finalizeWithoutTools != null) {
                rounds++
                val finalRound = try {
                    runRound(finalizeWithoutTools, includeTools = false)
                } catch (cancelled: java.util.concurrent.CancellationException) {
                    throw cancelled
                } catch (interrupted: InterruptedException) {
                    throw interrupted
                } catch (_: Exception) {
                    return ToolLoopOutcome.Stopped(limit, rounds, lastText, evidence.toList())
                }
                if (finalRound.calls.isEmpty() && finalRound.text.isNotBlank()) {
                    return ToolLoopOutcome.Completed(finalRound.text, rounds, evidence.toList())
                }
                lastText = finalRound.text.ifBlank { lastText }
            }
            return ToolLoopOutcome.Stopped(limit, rounds, lastText, evidence.toList())
        }
        error("Tool loop exited without a terminal outcome")
    }
}
