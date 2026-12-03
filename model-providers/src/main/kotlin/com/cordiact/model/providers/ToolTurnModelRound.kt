package com.cordiact.model.providers

import com.cordiact.core.context.TokenEstimator
import com.cordiact.core.conversation.GenerationParameters
import com.cordiact.core.conversation.ModelAdapterService
import com.cordiact.core.conversation.ModelCall
import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.ModelGenerationRequest
import com.cordiact.core.conversation.ModelId
import com.cordiact.core.conversation.ModelMessage
import com.cordiact.core.conversation.ModelToolSpec
import com.cordiact.core.conversation.SessionManagerService
import com.cordiact.core.toolloop.ModelRoundNotDispatched
import java.util.concurrent.atomic.AtomicBoolean

/** A stale cancellation handle cannot address a newer turn's provider round by session ID. */
internal class ToolTurnRun(private val authoring: AutoCloseable? = null) {
    val terminal = AtomicBoolean(false)
    val round = java.util.concurrent.atomic.AtomicReference<ModelCall?>(null)
    val controller = ModelCall {
        terminal.set(true)
        closeAuthoring()
        round.getAndSet(null)?.cancel()
    }
    fun closeAuthoring() { authoring?.close() }
}

/** Drives one blocking model round for the tool loop. */
internal class ToolTurnModelRound(
    private val sessions: SessionManagerService,
    private val models: ModelAdapterService,
    private val context: TurnContext,
    private val tokenEstimator: TokenEstimator,
    private val sensitivePayloads: com.cordiact.core.security.SensitivePayloadRegistry?,
) {
    /**
     * Runs one tool round and waits for it to reach a terminal event.
     *
     * [ModelAdapterService.generate] returns a cancel handle as soon as the request is submitted;
     * the events arrive later on the transport's thread. The tool loop, by contrast, is a plain
     * blocking loop that reads the round's text and tool calls the moment [send] returns. Handing
     * back an empty round would make every tool-using turn look like a model that answered with
     * nothing, so this waits for the terminal event — bounded, because a transport that never
     * terminates must not hold the turn forever.
     */
    fun send(
        sessionId: String,
        model: ModelId,
        messages: List<ModelMessage>,
        tools: List<ModelToolSpec>,
        parameters: GenerationParameters?,
        run: ToolTurnRun,
        onEvent: (ModelEvent) -> Unit,
        maySendRound: (() -> Boolean)? = null,
    ): com.cordiact.core.toolloop.ToolLoopRound {
        val terminal = run.terminal
        val roundText = StringBuilder()
        var calls: List<com.cordiact.core.conversation.ModelToolCall> = emptyList()
        var continuation: com.cordiact.core.conversation.ModelContinuation? = null
        val settled = java.util.concurrent.CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val delegate = java.util.concurrent.atomic.AtomicReference<ModelCall?>(null)
        fun cancelProvider() { delegate.getAndSet(null)?.cancel() }
        val roundController = ModelCall {
            terminal.set(true)
            settled.countDown()
            cancelProvider()
        }
        var failure: ModelEvent.Failed? = null
        fun requireActive() = check(!terminal.get() && !Thread.currentThread().isInterrupted) { "Turn cancelled" }
        val request = beforeModelDispatch {
            requireActive()
            ModelGenerationRequest(
                sessionId = sessionId,
                model = model,
                messages = messages,
                outputBudgetTokens = context.budgetFor(model).maxOutputTokens,
                parameters = parameters,
                tools = tools,
                workspaceId = sessions.getSession(sessionId)?.workspaceId,
                promptCache = context.promptCacheContext(sessionId, messages, tools),
            )
        }
        val receive: (ModelEvent) -> Unit = receive@{ event ->
            if (terminal.get() || finished.get() || event.isHostToolLifecycle()) return@receive
            when (event) {
                is ModelEvent.Delta -> roundText.append(event.text)
                is ModelEvent.ToolCallsRequested -> {
                    calls = event.calls
                    continuation = event.continuation
                }
                is ModelEvent.Completed -> {
                    event.inputTokens?.let { actual ->
                        val estimated = tokenEstimator.estimateMessages(messages)
                        tokenEstimator.calibrate(actual, estimated, model.modelId)
                    }
                }
                is ModelEvent.Failed -> failure = event
                else -> Unit
            }
            try {
                onEvent(event)
            } finally {
                if (event is ModelEvent.Completed || event is ModelEvent.Failed) { finished.set(true); settled.countDown() }
            }
        }

        run.round.set(roundController)
        val call = try {
            val wireRequest = beforeModelDispatch {
                check(maySendRound?.invoke() != false) { "Child preset was withdrawn" }
                requireActive()
                val wireMessages = sensitivePayloads?.wireMessages(messages, model.providerId, model.modelId)
                requireActive()
                if (wireMessages == null) request else request.copy(messages = wireMessages)
            }
            try {
                models.generate(wireRequest, receive)
            } catch (reported: ModelRoundNotDispatched) {
                // Only a host check can prove the adapter was never called.
                throw IllegalStateException(reported.message, reported)
            }
        } catch (error: Exception) {
            run.round.compareAndSet(roundController, null)
            throw error
        }
        delegate.set(call)
        if (terminal.get()) cancelProvider()
        try {
            check(settled.await(ROUND_TIMEOUT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)) { "Model round timed out" }
            check(!terminal.get()) { "Turn cancelled" }
            failure?.let { throw com.cordiact.core.toolloop.ModelRoundFailure(it) }
            return com.cordiact.core.toolloop.ToolLoopRound(roundText.toString(), calls, emptyList(), continuation)
        } finally {
            run.round.compareAndSet(roundController, null)
            if (!finished.get() || terminal.get()) cancelProvider()
        }
    }

    private inline fun <T> beforeModelDispatch(prepare: () -> T): T = try {
        prepare()
    } catch (failure: Exception) {
        throw ModelRoundNotDispatched(failure.message ?: "Model request was not dispatched", failure)
    }

}

/** Only the tool loop publishes lifecycle events; a provider may only request calls. */
internal fun ModelEvent.isHostToolLifecycle() =
    this is ModelEvent.ToolCallStarted || this is ModelEvent.ToolCallCompleted

/**
 * Upper bound on one model round trip.
 *
 * A transport that never terminates would otherwise hold the turn (and, on the Android host, the
 * delegation that waits on it) forever. This is a backstop, not a policy: the provider's own read
 * timeout is meant to fire first.
 */
internal const val ROUND_TIMEOUT_MILLIS = 300_000L
