package com.cordiact.model.providers

import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.PersistedReplyFailure
import com.cordiact.core.conversation.ToolHistoryProvenance
import com.cordiact.core.toolloop.ToolLoopOutcome
import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal data class PersistedToolTrace(
    val id: String,
    val name: String,
    val arguments: String,
    val summary: String? = null,
    val success: Boolean? = null,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val durationMillis: Long? = null,
    val provenance: ToolHistoryProvenance? = null,
)

internal data class PersistedTurnTrace(
    val startedAt: Long,
    val finishedAt: Long,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val reasoning: String? = null,
    val tools: List<PersistedToolTrace> = emptyList(),
)

/** Evidence list -> one JSON array, bounded so a chatty tool cannot bloat a message row. */
internal fun completionMetadata(
    evidence: String?,
    outputLimitReached: Boolean,
    toolLimitReached: Boolean = false,
    trace: PersistedTurnTrace? = null,
    replyFailure: PersistedReplyFailure? = null,
    projectReceipt: String? = null,
    appliedReviewMetadata: JsonObject? = null,
): String? {
    if (!outputLimitReached && !toolLimitReached && trace == null && replyFailure == null && projectReceipt == null &&
        appliedReviewMetadata == null) return evidence
    return (appliedReviewMetadata ?: JsonObject()).apply {
        projectReceipt?.let { add("project_context", com.google.gson.JsonParser.parseString(it)) }
        replyFailure?.let { addProperty(PersistedReplyFailure.METADATA_FIELD, it.name) }
        if (outputLimitReached) addProperty("outputLimitReached", true)
        if (toolLimitReached) addProperty("toolLimitReached", true)
        if (evidence != null) add("evidence", com.google.gson.JsonParser.parseString(evidence))
        if (trace != null) {
            add("trace", com.google.gson.JsonObject().apply {
                addProperty("startedAt", trace.startedAt)
                addProperty("finishedAt", trace.finishedAt)
                trace.inputTokens?.let { addProperty("inputTokens", it) }
                trace.outputTokens?.let { addProperty("outputTokens", it) }
                trace.reasoning?.let { addProperty("reasoning", it) }
                if (trace.tools.isNotEmpty()) {
                    add("tools", com.google.gson.JsonArray().apply {
                        trace.tools.take(MAX_TRACE_TOOLS).forEach { tool ->
                            add(com.google.gson.JsonObject().apply {
                                addProperty("id", tool.id)
                                addProperty("name", tool.name)
                                if (tool.arguments.isNotBlank()) addProperty("arguments", tool.arguments)
                                tool.summary?.let { addProperty("summary", it) }
                                tool.success?.let { addProperty("success", it) }
                                addProperty("startedAt", tool.startedAt)
                                tool.finishedAt?.let { addProperty("finishedAt", it) }
                                tool.durationMillis?.let { addProperty("durationMillis", it) }
                                tool.provenance?.let { provenance ->
                                    add("provenance", com.google.gson.JsonObject().apply {
                                        addProperty("ownerPluginId", provenance.ownerPluginId)
                                        addProperty("toolId", provenance.toolId)
                                        addProperty("source", provenance.source.wireValue)
                                        addProperty("format", provenance.format.wireValue)
                                        provenance.packageSha256?.let { addProperty("packageSha256", it) }
                                    })
                                }
                            })
                        }
                    })
                }
            })
        }
    }.toString()
}

private const val MAX_TRACE_TOOLS = 64
private const val MAX_TRACE_PREVIEW_CHARS = 600
private const val MAX_TRACE_REASONING_CHARS = 4_000

internal fun encodeEvidence(evidence: List<com.cordiact.core.toolloop.ToolEvidence>): String? {
    if (evidence.isEmpty()) return null
    val array = com.google.gson.JsonArray()
    var total = 0
    for (item in evidence) {
        if (total + item.metadataJson.length > MAX_EVIDENCE_CHARS) break
        total += item.metadataJson.length
        val data = runCatching { com.google.gson.JsonParser.parseString(item.metadataJson) }.getOrNull()
            ?: continue
        array.add(com.google.gson.JsonObject().apply {
            addProperty("tool", item.toolId)
            add("data", data)
        })
    }
    return if (array.size() == 0) null else array.toString()
}

internal const val MAX_EVIDENCE_CHARS = 32_000


private fun StringBuilder.appendTraceReasoning(text: String) {
    if (length < MAX_TRACE_REASONING_CHARS) append(text.take(MAX_TRACE_REASONING_CHARS - length))
}

/** Records bounded reasoning and tool evidence for the persisted assistant message. */
internal class TurnTraceRecorder {
    private val startedAt = System.currentTimeMillis()
    private val traceLock = Any()
    private val traceTools = mutableListOf<PersistedToolTrace>()
    private val traceReasoning = StringBuilder()

    fun record(event: ModelEvent) {
        when (event) {
            is ModelEvent.Thinking -> synchronized(traceLock) {
                traceReasoning.appendTraceReasoning(event.text)
            }
            is ModelEvent.ToolCallStarted -> synchronized(traceLock) {
                if (traceTools.size < MAX_TRACE_TOOLS && traceTools.none { it.id == event.callId }) {
                    traceTools += PersistedToolTrace(
                        id = event.callId,
                        name = event.toolName,
                        arguments = event.argumentsJson.take(MAX_TRACE_PREVIEW_CHARS),
                        startedAt = System.currentTimeMillis(),
                    )
                }
            }
            is ModelEvent.ToolCallCompleted -> synchronized(traceLock) {
                val now = System.currentTimeMillis()
                val idx = traceTools.indexOfFirst { it.id == event.callId }
                if (idx < 0 && traceTools.size >= MAX_TRACE_TOOLS) return@synchronized
                val dur = event.durationMillis.coerceAtLeast(0)
                val updated = if (idx >= 0) {
                    traceTools[idx].copy(
                        success = event.success,
                        summary = event.summary?.take(MAX_TRACE_PREVIEW_CHARS),
                        finishedAt = now,
                        durationMillis = dur,
                        provenance = event.provenance.takeIf { event.success },
                    )
                } else {
                    PersistedToolTrace(
                        id = event.callId,
                        name = event.toolName,
                        arguments = "",
                        summary = event.summary?.take(MAX_TRACE_PREVIEW_CHARS),
                        success = event.success,
                        startedAt = now - dur,
                        finishedAt = now,
                        durationMillis = dur,
                        provenance = event.provenance.takeIf { event.success },
                    )
                }
                if (idx >= 0) traceTools[idx] = updated else traceTools += updated
            }
            else -> Unit
        }
    }

    fun snapshot(inputTokens: Long?, outputTokens: Long?): PersistedTurnTrace = synchronized(traceLock) {
        PersistedTurnTrace(
            startedAt = startedAt,
            finishedAt = System.currentTimeMillis(),
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            reasoning = traceReasoning.toString().takeIf { it.isNotBlank() },
            tools = traceTools.toList(),
        )
    }
}

internal fun ToolLoopOutcome.replyText(): String = when (this) {
    is ToolLoopOutcome.Completed -> text
    is ToolLoopOutcome.Stopped -> lastText
}

internal fun ToolLoopOutcome.evidenceMetadata(): String? = encodeEvidence(when (this) {
    is ToolLoopOutcome.Completed -> evidence
    is ToolLoopOutcome.Stopped -> evidence
})
