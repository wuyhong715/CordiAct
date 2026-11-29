package com.cordiact.core.context

import com.cordiact.core.conversation.ConversationMessage
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.ModelId

/**
 * Owns the "should I compact, and how" decision, separate from the turn service.
 *
 * Two entry points with different aggression:
 *  - [compactIfNeeded] runs before a request when the projected prompt is near the budget;
 *  - [emergencyCompact] runs after a provider rejected the prompt as too long, so it compacts
 *    regardless of the threshold and keeps a much smaller tail.
 *
 * Both write a durable record and supersede the previous one, so the projection always sees
 * exactly one active summary and the original messages stay untouched.
 */
class DefaultContextCompactor(
    private val store: ContextCompactionStore?,
    private val estimator: TokenEstimator,
    private val policy: ContextPolicy = ContextPolicy(),
    private val projector: ContextProjector = DefaultContextProjector(),
    private val clockMillis: () -> Long = System::currentTimeMillis,
    /**
     * Optional L0 summariser: prompt plus body messages in, summary text out.
     *
     * Null means "rules only". Returning null or throwing falls back to the deterministic levels,
     * because a failed summary must never fail the turn.
     */
    private val summarizer: ((String, List<ConversationMessage>) -> String?)? = null,
    private val candidates: CompactionCandidateStore = CompactionCandidateStore(),
    private val requireSummary: Boolean = false,
) {

    /** Discard a prepared automatic summary after another compaction was installed. */
    fun discardCandidate(sessionId: String) { candidates.remove(sessionId) }

    fun compactIfNeeded(
        sessionId: String,
        windowTokens: Int,
        rawMessages: List<ConversationMessage>,
        reason: CompactionReason = CompactionReason.AUTO,
        force: Boolean = false,
        modelId: String? = null,
        additionalPromptTokens: Int = 0,
        outputReserve: Int? = null,
        requestIdentity: String? = null,
    ): CompactionResult? {
        val compactionStore = store ?: return null
        if (!policy.enabled) return null

        val defaultBudget = policy.createBudget(windowTokens)
        val budget = outputReserve?.let {
            defaultBudget.copy(maxOutputTokens = it.coerceIn(1, defaultBudget.contextWindowTokens - 1))
        } ?: defaultBudget
        val active = compactionStore.listActive(sessionId)
        val projected = projector.project(sessionId, rawMessages, active)
        val projectedTokens = if (modelId == null) estimator.estimateMessages(projected)
            else estimator.estimateForModel(projected, modelId)

        val carried = projected.takeWhile { it.role == MessageRole.SYSTEM }
        val prefixTokens = estimator.estimateMessages(carried)
        val total = projectedTokens.toLong() + additionalPromptTokens
        val growth = (projectedTokens - prefixTokens).coerceAtLeast(0)
        val growthCapacity = (budget.usableInputTokens - prefixTokens - additionalPromptTokens).coerceAtLeast(1)
        val growthThreshold = (growthCapacity * budget.thresholdRatio).toInt().coerceAtLeast(1)
        if (!force && total < budget.usableInputTokens && growth < growthThreshold) return null

        // Prefer a candidate prepared off the turn's critical path. It is only used when the range
        // it describes is still the range that needs compressing.
        val minimumGrowth = if (force || total >= budget.usableInputTokens) 0 else
            (budget.usableInputTokens / 20).coerceAtLeast(256)
        if (!requireSummary) installCandidate(sessionId, windowTokens, rawMessages, requestIdentity, minimumGrowth)?.let { return it }

        return compactWith(sessionId, rawMessages, budget, reason, force, minimumGrowth)
    }

    /**
     * Prepares a summary now, for a later turn to install.
     *
     * Called off the critical path (a worker, not the turn). Returns null when there is nothing
     * worth compressing yet, and drops any older candidate for the Session: two proposals for
     * different ranges would force a choice the request is better placed to make.
     */
    fun prepareCandidate(
        sessionId: String,
        windowTokens: Int,
        rawMessages: List<ConversationMessage>,
        requestIdentity: String? = null,
        additionalTokens: Int? = null,
    ): CompactionCandidate? {
        if (store == null || !policy.enabled) return null

        val budget = policy.createBudget(windowTokens)
        val active = store.listActive(sessionId)
        if (additionalTokens != null) {
            val projected = projector.project(sessionId, rawMessages, active)
            val total = estimator.estimateMessages(projected).toLong() + additionalTokens
            if (total < budget.compactAtTokens * 0.8) return null
        }
        val plan = CompactionPlanner.plan(
            messages = rawMessages,
            estimator = estimator,
            budget = budget,
            minRetainTurns = policy.minRetainTurns,
            reason = CompactionReason.BACKGROUND,
        )
        if (plan == null || plan.bodyTokens < MIN_CANDIDATE_BODY_TOKENS) {
            candidates.remove(sessionId)
            return null
        }

        if (active.any { it.startMessageId == plan.startMessageId && it.endMessageId == plan.endMessageId }) return null
        val revision = active.mapTo(hashSetOf()) { it.id }
        val existing = candidates.get(sessionId)
        if (existing != null && existing.startMessageId == plan.startMessageId && existing.endMessageId == plan.endMessageId &&
            existing.activeRecordIds == revision && existing.windowTokens == windowTokens &&
            existing.requestIdentity == requestIdentity) return existing
        val result = SummaryCompactor.compact(plan, estimator, summarizer)
        if (result.tokensAfter >= result.tokensBefore) return null
        val candidate = CompactionCandidate(
            sessionId = sessionId,
            startMessageId = result.startMessageId,
            endMessageId = result.endMessageId,
            summary = result.summary,
            tokensBefore = result.tokensBefore,
            tokensAfter = result.tokensAfter,
            fallbackLevel = result.fallbackLevel,
            generatedAtMillis = clockMillis(),
            activeRecordIds = revision,
            windowTokens = windowTokens,
            requestIdentity = requestIdentity,
        )
        candidates.put(candidate)
        return candidate
    }

    /** Installs the pending candidate when it still applies; null means "do the work now". */
    fun installCandidate(
        sessionId: String,
        windowTokens: Int,
        rawMessages: List<ConversationMessage>,
        requestIdentity: String? = null,
        minimumGrowth: Int = 0,
    ): CompactionResult? {
        val compactionStore = store ?: return null
        val candidate = candidates.get(sessionId) ?: return null
        val active = compactionStore.listActive(sessionId)
        if (candidate.activeRecordIds != active.mapTo(hashSetOf()) { it.id } || candidate.windowTokens != windowTokens ||
            candidate.requestIdentity != requestIdentity ||
            active.any { it.startMessageId == candidate.startMessageId && it.endMessageId == candidate.endMessageId }) {
            candidates.remove(sessionId)
            return null
        }

        val plan = CompactionPlanner.plan(
            messages = rawMessages,
            estimator = estimator,
            budget = policy.createBudget(windowTokens),
            minRetainTurns = policy.minRetainTurns,
            reason = CompactionReason.AUTO,
        )
        val verdict = CandidateValidator.validate(candidate, rawMessages, plan)
        if (verdict != CandidateVerdict.USABLE) {
            candidates.remove(sessionId)
            return null
        }
        if (newlyCoveredTokens(rawMessages, active, candidate.endMessageId) < minimumGrowth) return null

        candidates.remove(sessionId)
        return record(
            sessionId = sessionId,
            result = CompactionResult(
                recordId = newRecordId(),
                startMessageId = candidate.startMessageId,
                endMessageId = candidate.endMessageId,
                tokensBefore = candidate.tokensBefore,
                tokensAfter = candidate.tokensAfter,
                fallbackLevel = candidate.fallbackLevel,
                summary = candidate.summary,
            ),
            compactionStore = compactionStore,
            expected = active,
        )
    }

    /**
     * Compacts hard, for the case where the provider has already refused the prompt.
     *
     * A smaller tail and a lower threshold than the proactive path: the point is to fit, not to be
     * polite about how much history survives.
     */
    /**
     * Compacts hard, for the case where the provider has already refused the prompt.
     *
     * A smaller tail and a lower threshold than the proactive path: the point is to fit, not to be
     * polite about how much history survives.
     *
     * The budget plan can legitimately find nothing to cut — our estimate may disagree with the
     * provider, and then every message looks "recent". That is exactly when a fallback cut is
     * needed: an emergency that can make no progress leaves the user stuck on the same error, so
     * this keeps only the anchors and the last exchange and summarises everything between.
     */
    fun emergencyCompact(
        sessionId: String,
        windowTokens: Int,
        rawMessages: List<ConversationMessage>,
    ): CompactionResult? {
        val compactionStore = store ?: return null
        val budget = policy.createBudget(windowTokens)
        val aggressive = budget.copy(
            retainRatio = (budget.retainRatio / 2).coerceAtLeast(0.05),
        )

        val planned = CompactionPlanner.plan(
            messages = rawMessages,
            estimator = estimator,
            budget = aggressive,
            minRetainTurns = 1,
            reason = CompactionReason.OVERFLOW,
        )

        val plan = planned ?: forcedPlan(rawMessages) ?: return null
        val active = compactionStore.listActive(sessionId)
        val result = SummaryCompactor.compact(plan, estimator, summarizer).let { summary ->
            if (requireSummary || summary.tokensAfter + 20 < summary.tokensBefore) summary
            else {
                val marker = "较早的对话原文保留在会话记录中。"
                summary.copy(summary = marker, tokensAfter = estimator.estimate(marker), fallbackLevel = 2)
            }
        }
        if (requireSummary) {
            check(result.fallbackLevel == 0 && result.tokensBefore > result.tokensAfter) { "摘要生成失败或未节省上下文，原上下文未改变" }
        }
        return record(sessionId, result, compactionStore, active)
    }

    /**
     * Last-resort split: anchors, then the final exchange, everything between is summarised.
     *
     * Ignores the token budget entirely, because the budget is the thing that just proved wrong.
     */
    private fun forcedPlan(messages: List<ConversationMessage>): CompactionPlan? {
        if (messages.size < 4) return null

        var headEnd = 0
        while (headEnd < messages.size && messages[headEnd].role == MessageRole.SYSTEM) headEnd++
        if (headEnd < messages.size && messages[headEnd].role == MessageRole.USER) headEnd++

        var tailStart = (messages.size - 2).coerceAtLeast(headEnd)
        // Never begin the tail on a tool result: its call would be left behind in the summary.
        while (tailStart < messages.size && messages[tailStart].role == MessageRole.TOOL) tailStart++

        val head = messages.subList(0, headEnd)
        val body = messages.subList(headEnd, tailStart)
        val tail = messages.subList(tailStart, messages.size)
        if (body.isEmpty()) return null

        return CompactionPlan(
            startMessageId = body.first().id,
            endMessageId = body.last().id,
            head = head,
            body = body,
            tail = tail,
            bodyTokens = body.sumOf { estimator.estimateMessages(listOf(com.cordiact.core.conversation.ModelMessage(it.role, it.content, parts = it.parts))) },
            tailTokens = tail.sumOf { estimator.estimateMessages(listOf(com.cordiact.core.conversation.ModelMessage(it.role, it.content, parts = it.parts))) },
            reason = CompactionReason.OVERFLOW,
        )
    }

    private fun compactWith(
        sessionId: String,
        rawMessages: List<ConversationMessage>,
        budget: ContextBudget,
        reason: CompactionReason,
        force: Boolean,
        minimumGrowth: Int,
    ): CompactionResult? {
        val compactionStore = store ?: return null
        val plan = CompactionPlanner.plan(
            messages = rawMessages,
            estimator = estimator,
            budget = budget,
            minRetainTurns = policy.minRetainTurns,
            reason = reason,
        ) ?: return null

        val active = compactionStore.listActive(sessionId)
        if (!force && active.any { it.startMessageId == plan.startMessageId && it.endMessageId == plan.endMessageId }) return null
        if (newlyCoveredTokens(rawMessages, active, plan.endMessageId) < minimumGrowth) return null
        val result = SummaryCompactor.compact(plan, estimator, summarizer)
        if (requireSummary) {
            check(result.fallbackLevel == 0 && result.tokensBefore > result.tokensAfter) { "摘要生成失败或未节省上下文，原上下文未改变" }
        }
        return record(sessionId, result, compactionStore, active)
    }

    /** Below the hard cap, wait until a replacement will cover enough additional history. */
    private fun newlyCoveredTokens(
        history: List<ConversationMessage>,
        active: List<CompactionRecord>,
        endMessageId: String,
    ): Int {
        if (active.isEmpty()) return Int.MAX_VALUE
        val oldEndIds = active.mapTo(hashSetOf()) { it.endMessageId }
        val previousEnd = history.indexOfLast { it.id in oldEndIds }
        if (previousEnd < 0) return Int.MAX_VALUE
        val nextEnd = history.indexOfFirst { it.id == endMessageId }
        if (nextEnd <= previousEnd) return 0
        return history.subList(previousEnd + 1, nextEnd + 1).sumOf { estimator.estimate(it.content) + 4 }
    }

    private fun newRecordId(): String = "cmp-${java.util.UUID.randomUUID().toString().take(8)}"

    private fun record(
        sessionId: String,
        result: CompactionResult,
        compactionStore: ContextCompactionStore,
        expected: List<CompactionRecord>,
    ): CompactionResult? {
        val record = CompactionRecord(
            id = result.recordId,
            sessionId = sessionId,
            startMessageId = result.startMessageId,
            endMessageId = result.endMessageId,
            summary = result.summary,
            tokensBefore = result.tokensBefore,
            tokensAfter = result.tokensAfter,
            fallbackLevel = result.fallbackLevel,
            createdAt = clockMillis(),
            supersededBy = null,
            active = true,
        )
        if (result.tokensAfter >= result.tokensBefore) return null
        return result.takeIf { compactionStore.replaceActive(record, expected.mapTo(hashSetOf()) { it.id }) }
    }

    private companion object {
        /**
         * Below this, a background summary would cost more to install than it saves.
         *
         * A candidate covering a couple of short messages is not worth a record, a projection
         * change and a card in the transcript.
         */
        const val MIN_CANDIDATE_BODY_TOKENS = 400
    }
}
