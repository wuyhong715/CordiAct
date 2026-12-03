package com.cordiact.model.providers

import com.cordiact.core.context.CompactionReason
import com.cordiact.core.context.ContextBudget
import com.cordiact.core.context.ContextCompactionStore
import com.cordiact.core.context.ContextPolicy
import com.cordiact.core.context.ContextProjector
import com.cordiact.core.context.DefaultContextCompactor
import com.cordiact.core.context.DefaultContextWindows
import com.cordiact.core.context.SummaryCompactor
import com.cordiact.core.context.TokenEstimator
import com.cordiact.core.context.createBudget
import com.cordiact.core.conversation.AGENT_PRESET_ONLY_SYSTEM_METADATA
import com.cordiact.core.conversation.AGENT_PRESET_SYSTEM_METADATA
import com.cordiact.core.conversation.ConversationMessage
import com.cordiact.core.conversation.GenerationParameters
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.ModelAdapterService
import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.ModelId
import com.cordiact.core.conversation.ModelMessage
import com.cordiact.core.conversation.ModelToolSpec
import com.cordiact.core.conversation.PromptCacheContext
import com.cordiact.core.conversation.SessionManagerService
import com.cordiact.core.conversation.TurnNotice
import com.cordiact.core.conversation.WORKSPACE_INSTRUCTIONS_PREFIX
import com.cordiact.core.conversation.WORKSPACE_INSTRUCTIONS_SYSTEM_METADATA
import java.security.MessageDigest

/** Projects the model transcript and owns compaction and request budgets. */
internal class TurnContext(
    private val sessions: SessionManagerService,
    private val models: ModelAdapterService,
    private val compactionStore: ContextCompactionStore?,
    private val contextPolicy: ContextPolicy,
    private val tokenEstimator: TokenEstimator,
    private val contextProjector: ContextProjector,
    private val summaryModelProvider: () -> ModelId?,
    private val summaryModelResolver: ((ModelId) -> ModelId?)?,
    private val workspaceGeneration: (String) -> GenerationParameters?,
) {
    private val activeCompactionModel = ThreadLocal<ModelId>()
    private val compactor = DefaultContextCompactor(
        store = compactionStore,
        estimator = tokenEstimator,
        policy = contextPolicy,
        projector = contextProjector,
        summarizer = { prompt, body ->
            val selected = if (summaryModelResolver != null) {
                summaryModelResolver.invoke(requireNotNull(activeCompactionModel.get()) { "Compaction model context missing" })
            } else summaryModelProvider()
            selected?.let { model ->
                ModelSummarizer(models, contextPolicy.summaryTimeoutMs)
                    .summarize(prompt, body, model, sessionId = "compaction")
            }
        },
    )
    private data class CompactionInput(val model: ModelId, val identity: String, val additionalTokens: Int)
    private val compactionInputs = linkedMapOf<String, CompactionInput>()

    private fun <T> withCompactionModel(model: ModelId, block: () -> T): T {
        val previous = activeCompactionModel.get()
        // Resolve before SummaryCompactor's fallback catch: invalid references must stay visible.
        summaryModelResolver?.invoke(model)
        activeCompactionModel.set(model)
        return try { block() } finally {
            if (previous == null) activeCompactionModel.remove() else activeCompactionModel.set(previous)
        }
    }


    fun compactManually(sessionId: String, model: ModelId, instructions: String): com.cordiact.core.context.CompactionResult? {
        check(compactionStore != null && contextPolicy.enabled) { "上下文压缩未启用" }
        val selected = if (summaryModelResolver != null) summaryModelResolver.invoke(model) else summaryModelProvider()
        check(selected != null) { "请先在设置中启用并配置摘要模型" }
        val manual = DefaultContextCompactor(
            estimator = tokenEstimator, policy = contextPolicy, store = compactionStore,
            projector = contextProjector, requireSummary = true,
            summarizer = { prompt, body ->
                ModelSummarizer(models, contextPolicy.summaryTimeoutMs).summarize(
                    prompt + if (instructions.isBlank()) "" else "\n本次额外保留要求：\n" + instructions,
                    body, selected, sessionId = "compaction",
                )
            },
        )
        val result = manual.compactIfNeeded(sessionId, windowFor(model), rawHistoryOf(sessionId),
            reason = com.cordiact.core.context.CompactionReason.MANUAL, force = true)
        if (result != null) compactor.discardCandidate(sessionId)
        return result
    }

    fun prepareCompactionCandidate(sessionId: String, model: ModelId): com.cordiact.core.context.CompactionCandidate? {
        val input = synchronized(compactionInputs) { compactionInputs[sessionId] }
        return withCompactionModel(input?.model ?: model) {
            compactor.prepareCandidate(sessionId, windowFor(input?.model ?: model), rawHistoryOf(sessionId),
                input?.identity, input?.additionalTokens)
        }
    }

    private fun ConversationMessage.isAgentPresetPrefix(): Boolean =
        role == MessageRole.SYSTEM && (metadataJson == AGENT_PRESET_SYSTEM_METADATA || metadataJson == AGENT_PRESET_ONLY_SYSTEM_METADATA)

    private fun ConversationMessage.isWorkspaceInstructionPrefix(): Boolean =
        role == MessageRole.SYSTEM && metadataJson == WORKSPACE_INSTRUCTIONS_SYSTEM_METADATA

    private fun ConversationMessage.isHistoryMessage(): Boolean =
        !isAgentPresetPrefix() && !isWorkspaceInstructionPrefix() &&
            (role != MessageRole.ASSISTANT || !ConversationTurnService.isAppliedPatchReview(metadataJson)) &&
            (role == MessageRole.SYSTEM || role == MessageRole.USER || role == MessageRole.ASSISTANT)

    private fun rawHistoryOf(sessionId: String): List<ConversationMessage> =
        sessions.messages(sessionId).filter { it.isHistoryMessage() }

    fun generationFor(workspaceId: String, model: ModelId, overrides: GenerationParameters?): GenerationParameters? {
        val defaults = workspaceGeneration(workspaceId) ?: return overrides
        val maxOutput = defaults.maxOutputTokens?.let { minOf(it, budgetFor(model).maxOutputTokens) }
        return defaults.copy(maxOutputTokens = maxOutput).mergedWith(overrides)
    }

    /**
     * Shrinks history after a provider refused it as too long, and returns the rebuilt prompt.
     *
     * Returns null when nothing could be freed, in which case the original failure stands: a
     * second identical request would only fail again.
     */
    fun recoverFromOverflow(
        sessionId: String,
        model: ModelId,
        systemContext: String?,
        pending: List<TurnNotice>,
        projectBound: Boolean,
    ): List<ModelMessage>? {
        val raw = rawHistoryOf(sessionId)
        val result = withCompactionModel(model) { compactor.emergencyCompact(sessionId, windowFor(model), raw) } ?: return null
        // Worth a log line: the turn continued, so nothing else would explain the sudden shrink.
        java.util.logging.Logger.getLogger(ConversationTurnService::class.java.name).warning(
            "Context overflow recovered for $sessionId: ${result.tokensBefore} -> ${result.tokensAfter} tokens " +
                "(level ${result.fallbackLevel})",
        )
        return buildProjectedHistory(sessionId, model, systemContext, pending, autoCompact = false, projectBound = projectBound)
    }

    fun toolOutputAllowance(
        model: ModelId,
        parameters: GenerationParameters?,
        initial: List<ModelMessage>,
        tools: List<ModelToolSpec>,
    ): Int = (modelInputLimit(model, parameters) - tokenEstimator.estimateForModel(initial, model.modelId) -
        toolDefinitionTokens(tools)).coerceAtLeast(0)

    private fun modelInputLimit(model: ModelId, parameters: GenerationParameters?): Int {
        val budget = budgetFor(model)
        val output = parameters?.maxOutputTokens ?: models.models().firstOrNull { it.id == model }?.defaultOutputTokens
            ?: budget.maxOutputTokens
        return budget.contextWindowTokens - budget.safetyMarginTokens - output
    }

    fun toolRoundBudget(
        model: ModelId,
        parameters: GenerationParameters?,
    ): (List<ModelMessage>, List<ModelToolSpec>) -> Boolean {
        val limit = modelInputLimit(model, parameters)
        return { messages, tools ->
            tokenEstimator.estimateForModel(messages, model.modelId).toLong() + toolDefinitionTokens(tools) <= limit
        }
    }

    private fun toolDefinitionTokens(tools: List<ModelToolSpec>): Int = tools.sumOf {
        tokenEstimator.estimate(it.parametersJson) + tokenEstimator.estimate(it.name) + tokenEstimator.estimate(it.description) + 16
    }

    fun budgetFor(model: ModelId): ContextBudget = contextPolicy.createBudget(windowFor(model))

    private fun windowFor(model: ModelId): Int {
        val descriptor = models.models().firstOrNull { it.id == model }
        return descriptor?.let { DefaultContextWindows.resolve(it, contextPolicy.contextWindowOverride) }
            ?: DefaultContextWindows.resolveByModelId(model)
    }

    fun buildProjectedHistory(
        sessionId: String,
        model: ModelId,
        systemContext: String?,
        pending: List<TurnNotice>,
        onEvent: ((ModelEvent) -> Unit)? = null,
        parameters: GenerationParameters? = null,
        tools: List<ModelToolSpec> = emptyList(),
        transientText: String? = null,
        autoCompact: Boolean = true,
        messagesAfter: Map<String, ModelMessage> = emptyMap(),
        projectBound: Boolean = false,
    ): List<ModelMessage> {
        val history = sessions.messages(sessionId)
        val preset = history.firstOrNull { it.isAgentPresetPrefix() }?.let { message ->
            val text = message.content
            if (!projectBound || message.metadataJson == AGENT_PRESET_ONLY_SYSTEM_METADATA) text
            else if (text.startsWith(WORKSPACE_INSTRUCTIONS_PREFIX)) null
            else text.substringBefore("\n\n$WORKSPACE_INSTRUCTIONS_PREFIX")
        }
        val workspaceInstructions = if (projectBound) null else history.firstOrNull { it.isWorkspaceInstructionPrefix() }?.content
        val prefixes = listOfNotNull(systemContext?.takeIf(String::isNotBlank), preset, workspaceInstructions)
        val rawMessages = history.filter { it.isHistoryMessage() }

        val notice = noticeBlock(pending)
        if (autoCompact && compactionStore != null && contextPolicy.enabled) {
            val additional = (prefixes + listOfNotNull(transientText, notice))
                .sumOf { tokenEstimator.estimate(it) + 4 } + messagesAfter.values.sumOf { tokenEstimator.estimate(it.content) + 4 } +
                toolDefinitionTokens(tools)
            val outputReserve = parameters?.maxOutputTokens
                ?: models.models().firstOrNull { it.id == model }?.defaultOutputTokens
            val stableInputs = prefixes.map { ModelMessage(MessageRole.SYSTEM, it) } +
                rawMessages.takeWhile { it.role == MessageRole.SYSTEM }.map { ModelMessage(it.role, it.content) }
            val cache = promptCacheContext(sessionId, stableInputs, tools)
            val identity = "${model.providerId}:${model.modelId}:${cache.prefixDigest}:${outputReserve}"
            synchronized(compactionInputs) {
                compactionInputs.remove(sessionId)
                compactionInputs[sessionId] = CompactionInput(model, identity, additional)
                if (compactionInputs.size > 64) compactionInputs.remove(compactionInputs.keys.first())
            }
            maybeCompact(sessionId, model, rawMessages, additional, outputReserve, identity, onEvent)
        }

        val activeCompactions = compactionStore?.listActive(sessionId).orEmpty()
        val projected = contextProjector.project(sessionId, rawMessages, activeCompactions, messagesAfter)

        val withNotices = if (pending.isEmpty()) {
            projected
        } else {
            val noticeMsg = notice?.let { ModelMessage(MessageRole.USER, it) }
            if (noticeMsg != null) projected + noticeMsg else projected
        }

        return prefixes.map { ModelMessage(MessageRole.SYSTEM, it) } + withNotices
    }

    private fun maybeCompact(
        sessionId: String,
        model: ModelId,
        rawMessages: List<ConversationMessage>,
        additionalTokens: Int,
        outputReserve: Int?,
        identity: String,
        onEvent: ((ModelEvent) -> Unit)?,
    ) {
        val result = withCompactionModel(model) {
            compactor.compactIfNeeded(sessionId, windowFor(model), rawMessages, modelId = model.modelId,
                additionalPromptTokens = additionalTokens, outputReserve = outputReserve, requestIdentity = identity)
        }
        if (result != null && onEvent != null) {
            val saved = (result.tokensBefore - result.tokensAfter).toLong()
            onEvent(ModelEvent.ContextCompacted(saved, result.summary))
        }
    }

    /** Stable prompt-cache identity. The key survives turns and compaction, while the digest changes
     * only when the provider-visible prefix or tool catalog changes. */
    fun promptCacheContext(sessionId: String, messages: List<ModelMessage>, tools: List<ModelToolSpec>): PromptCacheContext {
        val prefix = buildString {
            fun field(value: String) { append(value.length).append(':').append(value) }
            messages.takeWhile { it.role == MessageRole.SYSTEM }.forEach { append('s'); field(it.content) }
            tools.forEach { tool ->
                append('t')
                field(tool.name)
                field(tool.description)
                field(tool.parametersJson)
            }
        }
        fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return PromptCacheContext(
            key = "ca-session-${digest(sessionId).take(32)}",
            prefixDigest = digest(prefix),
        )
    }
}

/**
 * Renders pending notices as one structured system block.
 *
 * Runtime data, never a host instruction. The structured wrapper identifies the source even when
 * a provider can only represent this content in a user-role message.
 */
internal fun noticeBlock(notices: List<TurnNotice>): String? {
    if (notices.isEmpty()) return null
    return com.cordiact.core.inbox.ChildReportRenderer.render(
        notices.mapIndexed { index, notice ->
            com.cordiact.core.inbox.InboxItem(
                seq = index.toLong(),
                kind = notice.kind,
                sessionId = "",
                sourceId = notice.id,
                heading = notice.heading,
                body = notice.body,
            )
        },
    )
}
