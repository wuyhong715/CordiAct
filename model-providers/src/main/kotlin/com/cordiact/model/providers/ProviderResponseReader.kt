package com.cordiact.model.providers

import com.cordiact.core.conversation.ModelContinuation
import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.ModelGenerationRequest
import com.cordiact.core.conversation.ModelToolCall
import com.cordiact.core.conversation.ModelToolSpec
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** Accumulates one streamed tool call; the name arrives once, arguments in fragments. */
private class MutableToolCallFragment {
    var id: String = ""
    var name: String = ""
    val arguments = StringBuilder()
    var providerCallId: String? = null
    var thoughtSignature: String? = null
}

private val portableName = Regex("[A-Za-z_][A-Za-z0-9_-]{0,63}")

// Reserve the alias prefix even for legal internal IDs so aliases cannot shadow a tool.
internal fun wireName(id: String): String {
    if (portableName.matches(id) && !id.startsWith("ca_")) return id
    val hash = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(StandardCharsets.UTF_8))
    return "ca_" + hash.take(24).joinToString("") { "%02x".format(it) }
}

/** Validate the whole batch before emitting it; never dispatch a partial or undeclared call. */
private fun emitToolCalls(
    pending: Map<Int, MutableToolCallFragment>,
    tools: List<ModelToolSpec>,
    emit: (ModelEvent) -> Unit,
    continuation: ModelContinuation? = null,
) {
    if (pending.isEmpty()) return
    val names = tools.distinctBy { it.name }.associate { wireName(it.name) to it.name }
    require(names.size == tools.map { it.name }.distinct().size) { "Ambiguous provider tool alias" }
    val calls = pending.entries
        .sortedBy { it.key }
        .map { (index, fragment) ->
            val name = fragment.name.also { require(it.isNotBlank()) { "Provider tool call has no name" } }
            val id = fragment.id.ifBlank { "call_$index" }
            ModelToolCall(id = id, name = requireNotNull(names[name]) { "Undeclared tool in provider response" }, argumentsJson = fragment.arguments.toString().ifBlank { "{}" },
                geminiCallId = fragment.providerCallId, geminiThoughtSignature = fragment.thoughtSignature)
        }
    if (calls.isNotEmpty()) emit(ModelEvent.ToolCallsRequested(calls, continuation))
}

/** Parses one provider response and emits its terminal event unless the call is cancelled. */
internal class ProviderResponseReader(
    private val config: ModelProviderConfig,
    private val isDeepSeek: Boolean,
) {
    fun read(
        connection: HttpURLConnection,
        wireRequest: ModelGenerationRequest,
        isCancelled: () -> Boolean,
        emitEvent: (ModelEvent) -> Unit,
    ): Boolean {
        if (!connection.contentType.orEmpty().contains("text/event-stream", ignoreCase = true)) {
            if (config.protocol == ModelProtocol.GEMINI_GENERATE_CONTENT) {
                val body = connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { readBoundedBody(it, MAX_RESPONSE_CHARS) }
                val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                if (!isCancelled()) {
                    if (json == null) {
                        emitEvent(ModelEvent.Failed("invalid_response", "${config.displayName} returned an invalid response"))
                    } else if (json.has("error") && !json.get("error").isJsonNull) {
                        emitEvent(ModelEvent.Failed("provider_error", "${config.displayName} returned an error"))
                    } else {
                        val calls = linkedMapOf<Int, MutableToolCallFragment>()
                        var hasText = false
                        geminiCandidate(json)?.getAsJsonObject("content")?.getAsJsonArray("parts")?.forEach {
                            collectGeminiPart(it.asJsonObject, calls) { text ->
                                hasText = hasText || text.isNotBlank()
                                emitEvent(ModelEvent.Delta(text))
                            }
                        }
                        if (hasText || calls.isNotEmpty()) {
                            emitToolCalls(calls, wireRequest.tools, emitEvent)
                            val usage = json.getAsJsonObject("usageMetadata")
                            emitEvent(ModelEvent.Completed(
                                inputTokens = usage?.longOrNull("promptTokenCount"),
                                outputTokens = usage?.longOrNull("candidatesTokenCount")?.let {
                                    it + (usage.longOrNull("thoughtsTokenCount") ?: 0L)
                                },
                                cacheReadTokens = usage?.longOrNull("cachedContentTokenCount"),
                                cacheResource = wireRequest.promptCache?.cachedContentName,
                            ))
                        } else {
                            emitEvent(ModelEvent.Failed("empty_completion", "Gemini returned no text or tool calls"))
                        }
                    }
                    return true
                }
            } else {
                connection.inputStream.close()
                if (!isCancelled()) {
                    emitEvent(ModelEvent.Failed("invalid_content_type", "${config.displayName} did not return an event stream"))
                    return true
                }
            }
            return false
        }

        var completed = false
        var finishReason: String? = null
        var hasVisibleText = false
        var failed = false
        var streamedTextChars = 0
        var inputTokens: Long? = null
        var outputTokens: Long? = null
        var cacheReadTokens: Long? = null
        var cacheWriteTokens: Long? = null
        var cacheMissTokens: Long? = null
        var outputLimitReached = false
        var eventName = ""
        var data = StringBuilder()
        // OpenAI streams tool calls as fragments keyed by index: the name arrives on
        // the first fragment and the arguments accumulate across later ones. They are
        // gathered here and emitted once at the end, because a half-parsed argument
        // string is not a callable tool call.
        val pendingCalls = linkedMapOf<Int, MutableToolCallFragment>()
        val nativeThinking = sortedMapOf<Int, JsonObject>()
        val reasoningText = StringBuilder()
        var reasoningChars = 0
        fun boundedReasoning(value: String, visible: Boolean = false) {
            if (value.length > MAX_STREAM_TEXT_CHARS - reasoningChars) throw StreamLimitException()
            reasoningChars += value.length
            if (visible && value.isNotEmpty()) emitEvent(ModelEvent.Thinking(value))
        }
        fun emitDelta(text: String) {
            if (text.length > MAX_STREAM_TEXT_CHARS - streamedTextChars) throw StreamLimitException()
            streamedTextChars += text.length
            hasVisibleText = hasVisibleText || text.isNotBlank()
            emitEvent(ModelEvent.Delta(text))
        }
        connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            fun dispatch() {
                val payload = data.toString().trim()
                val event = eventName
                data = StringBuilder()
                eventName = ""
                if (payload.isEmpty()) return
                if (payload == "[DONE]") {
                    completed = true
                    return
                }
                val json = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull()
                if (json == null) {
                    failed = true
                    emitEvent(ModelEvent.Failed("invalid_stream", "${config.displayName} sent an invalid event"))
                    return
                }
                val type = json.string("type") ?: event
                when (config.protocol) {
                    ModelProtocol.OPENAI_IMAGES -> error("Use generate_image for image models")
                    ModelProtocol.OPENAI_CHAT_COMPLETIONS -> {
                        // DeepSeek and other OpenAI-compatible providers report usage in the
                        // final chunk, with an empty `choices` array.
                        json.getAsJsonObject("usage")?.let { usage ->
                            usage.longOrNull("prompt_tokens")?.let { inputTokens = it }
                            usage.longOrNull("completion_tokens")?.let { outputTokens = it }
                            usage.getAsJsonObject("prompt_tokens_details")?.longOrNull("cached_tokens")?.let { cacheReadTokens = it }
                            usage.getAsJsonObject("prompt_tokens_details")?.longOrNull("cache_creation_input_tokens")?.let { cacheWriteTokens = it }
                            usage.longOrNull("prompt_cache_hit_tokens")?.let { cacheReadTokens = it }
                            usage.longOrNull("prompt_cache_miss_tokens")?.let { cacheMissTokens = it }
                        }
                    }
                    else -> Unit
                }
                when (config.protocol) {
                    ModelProtocol.OPENAI_IMAGES -> error("Use generate_image for image models")
                    ModelProtocol.OPENAI_CHAT_COMPLETIONS -> {
                        val choice = json.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
                        if (choice?.string("finish_reason") == "length") outputLimitReached = true
                        choice?.string("finish_reason")?.let { finishReason = it }
                        val deltaObject = choice?.getAsJsonObject("delta")
                        if (isDeepSeek) deltaObject?.string("reasoning_content")?.let {
                            boundedReasoning(it, visible = true)
                            reasoningText.append(it)
                        }
                        val delta = deltaObject?.get("content")
                        if (delta?.isJsonPrimitive == true && delta.asJsonPrimitive.isString) {
                            delta.asString.takeIf(String::isNotEmpty)?.let(::emitDelta)
                        }
                        deltaObject?.getAsJsonArray("tool_calls")?.forEach { element ->
                            val fragment = element.asJsonObject
                            val index = fragment.get("index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                            val target = pendingCalls.getOrPut(index) { MutableToolCallFragment() }
                            fragment.string("id")?.takeIf(String::isNotBlank)?.let { target.id = it }
                            val function = fragment.getAsJsonObject("function")
                            function?.string("name")?.takeIf(String::isNotBlank)?.let { target.name = it }
                            function?.get("arguments")?.takeIf { it.isJsonPrimitive }?.asString
                                ?.let { target.arguments.append(it) }
                        }
                    }
                    ModelProtocol.ANTHROPIC_MESSAGES -> when (type) {
                        // A tool_use block announces id and name once; the arguments
                        // then arrive as input_json_delta fragments keyed by block
                        // index, the same shape as OpenAI but under different names.
                        "content_block_start" -> {
                            val block = json.getAsJsonObject("content_block")
                            val index = json.get("index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                            when (block?.string("type")) {
                                "thinking", "redacted_thinking" -> {
                                    val native = checkNotNull(block).deepCopy()
                                    boundedReasoning(native.toString())
                                    nativeThinking[index] = native
                                }
                                "text" -> block?.string("text")?.takeIf(String::isNotEmpty)?.let(::emitDelta)
                            }
                            if (block?.string("type") == "tool_use") {
                                val target = pendingCalls.getOrPut(index) { MutableToolCallFragment() }
                                block.string("id")?.takeIf(String::isNotBlank)?.let { target.id = it }
                                block.string("name")?.takeIf(String::isNotBlank)?.let { target.name = it }
                                block.getAsJsonObject("input")?.takeIf { it.size() > 0 }
                                    ?.let { target.arguments.append(it.toString()) }
                            }
                        }
                        "content_block_delta" -> {
                            val delta = json.getAsJsonObject("delta")
                            when (delta?.string("type")) {
                                "text_delta" -> delta.string("text")
                                    ?.takeIf(String::isNotEmpty)?.let(::emitDelta)
                                "thinking_delta", "signature_delta" -> {
                                    val field = if (delta.string("type") == "thinking_delta") "thinking" else "signature"
                                    val index = json.get("index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                    val native = nativeThinking[index]
                                    delta.string(field)?.let { value ->
                                        boundedReasoning(value, visible = field == "thinking")
                                        native?.addProperty(field, native.string(field).orEmpty() + value)
                                    }
                                }
                                "input_json_delta" -> {
                                    val index = json.get("index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                    delta.string("partial_json")?.let {
                                        pendingCalls.getOrPut(index) { MutableToolCallFragment() }
                                            .arguments.append(it)
                                    }
                                }
                            }
                        }
                        "message_start" -> json.getAsJsonObject("message")?.getAsJsonObject("usage")?.let { usage ->
                            usage.longOrNull("output_tokens")?.let { outputTokens = it }
                            // Anthropic splits cached and uncached prompt tokens into separate counts.
                            val input = listOf("input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens")
                                .mapNotNull { usage.longOrNull(it) }
                            if (input.isNotEmpty()) inputTokens = input.sum()
                            usage.longOrNull("cache_creation_input_tokens")?.let { cacheWriteTokens = it }
                            usage.longOrNull("cache_read_input_tokens")?.let { cacheReadTokens = it }
                        }
                        "message_delta" -> {
                            finishReason = json.getAsJsonObject("delta")?.string("stop_reason")
                            if (finishReason == "max_tokens") outputLimitReached = true
                            json.getAsJsonObject("usage")?.longOrNull("output_tokens")?.let { outputTokens = it }
                        }
                        "message_stop" -> completed = true
                        "error" -> {
                            failed = true
                            emitEvent(ModelEvent.Failed("provider_stream_error", "${config.displayName} reported a stream error", true))
                        }
                    }
                    ModelProtocol.GEMINI_GENERATE_CONTENT -> {
                        json.getAsJsonObject("usageMetadata")?.let { usage ->
                            usage.longOrNull("promptTokenCount")?.let { inputTokens = it }
                            usage.longOrNull("cachedContentTokenCount")?.let { cacheReadTokens = it }
                            usage.longOrNull("candidatesTokenCount")?.let { count ->
                                outputTokens = count + (usage.longOrNull("thoughtsTokenCount") ?: 0L)
                            }
                        }
                        json.getAsJsonArray("candidates")?.forEach { candidate ->
                            val candidateObject = candidate.asJsonObject
                            candidateObject.getAsJsonObject("content")?.getAsJsonArray("parts")?.forEach { part ->
                                collectGeminiPart(part.asJsonObject, pendingCalls, ::emitDelta)
                            }
                            candidateObject.string("finishReason")?.let {
                                finishReason = it
                                if (it == "MAX_TOKENS") outputLimitReached = true
                                if (it != "FINISH_REASON_UNSPECIFIED") completed = true
                            }
                        }
                        if (json.has("error") && !json.get("error").isJsonNull) {
                            failed = true
                            emitEvent(ModelEvent.Failed("provider_stream_error", "${config.displayName} reported a stream error", true))
                        }
                    }
                    ModelProtocol.OPENAI_RESPONSES -> when (type) {
                        "response.output_text.delta" -> json.string("delta")?.takeIf(String::isNotEmpty)
                            ?.let(::emitDelta)
                        // A function call is announced as an output item, then its
                        // arguments stream in pieces.
                        "response.output_item.added" -> {
                            val item = json.getAsJsonObject("item")
                            if (item?.string("type") == "function_call") {
                                val index = json.get("output_index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                val target = pendingCalls.getOrPut(index) { MutableToolCallFragment() }
                                item.string("call_id")?.takeIf(String::isNotBlank)?.let { target.id = it }
                                item.string("name")?.takeIf(String::isNotBlank)?.let { target.name = it }
                                item.string("arguments")?.takeIf(String::isNotBlank)
                                    ?.let { target.arguments.append(it) }
                            }
                        }
                        "response.function_call_arguments.delta" -> {
                            val index = json.get("output_index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                            json.string("delta")?.let {
                                pendingCalls.getOrPut(index) { MutableToolCallFragment() }
                                    .arguments.append(it)
                            }
                        }
                        "response.completed", "response.incomplete" -> {
                            val response = json.getAsJsonObject("response")
                            response?.getAsJsonObject("usage")?.let { usage ->
                                inputTokens = usage.longOrNull("input_tokens")
                                outputTokens = usage.longOrNull("output_tokens")
                                usage.getAsJsonObject("input_tokens_details")?.longOrNull("cached_tokens")?.let { cacheReadTokens = it }
                            }
                            when {
                                type == "response.completed" -> completed = true
                                response?.getAsJsonObject("incomplete_details")?.string("reason") == "max_output_tokens" -> {
                                    outputLimitReached = true
                                    completed = true
                                }
                                else -> {
                                    failed = true
                                    emitEvent(ModelEvent.Failed("provider_stream_error", "${config.displayName} reported an incomplete response", true))
                                }
                            }
                        }
                        "response.failed", "error" -> {
                            failed = true
                            emitEvent(ModelEvent.Failed("provider_stream_error", "${config.displayName} reported a stream error", true))
                        }
                    }
                }
            }
            while (!isCancelled() && !failed && (!completed || config.protocol == ModelProtocol.GEMINI_GENERATE_CONTENT)) {
                val line = readBoundedLine(reader, MAX_SSE_EVENT_CHARS + "data: ".length + 1) ?: break
                if (line.isEmpty()) dispatch()
                else if (line.startsWith("data:")) {
                    val payload = line.substring(5).removePrefix(" ")
                    val separator = if (data.isEmpty()) 0 else 1
                    if (data.length + separator + payload.length > MAX_SSE_EVENT_CHARS) throw StreamLimitException()
                    if (separator != 0) data.append('\n')
                    data.append(payload)
                } else if (line.startsWith("event:")) eventName = line.substringAfter(':').trim()
            }
            if (data.isNotEmpty() && !failed && (!completed || config.protocol == ModelProtocol.GEMINI_GENERATE_CONTENT)) dispatch()
        }
        if (!isCancelled()) {
            when {
                failed -> return true
                completed -> {
                    // Emit before Completed: the loop must learn what to run before
                    // the round is considered finished, otherwise it would treat a
                    // tool request as a final answer.
                    if (config.protocol == ModelProtocol.GEMINI_GENERATE_CONTENT && !outputLimitReached && !hasVisibleText && pendingCalls.isEmpty()) {
                        emitEvent(ModelEvent.Failed("empty_completion", "Gemini returned no text or tool calls"))
                    } else {
                        if (!outputLimitReached) {
                            val continuation = when {
                                config.protocol == ModelProtocol.ANTHROPIC_MESSAGES && nativeThinking.isNotEmpty() ->
                                    ModelContinuation(wireRequest.model, config.protocol.name,
                                        JsonArray().apply { nativeThinking.values.forEach(::add) }.toString())
                                config.protocol == ModelProtocol.OPENAI_CHAT_COMPLETIONS && reasoningText.isNotEmpty() ->
                                    ModelContinuation(wireRequest.model, config.protocol.name, reasoningText.toString())
                                else -> null
                            }
                            emitToolCalls(pendingCalls, wireRequest.tools, emitEvent, continuation)
                        }
                        emitEvent(ModelEvent.Completed(inputTokens, outputTokens, outputLimitReached, finishReason = finishReason,
                            cacheReadTokens = cacheReadTokens, cacheWriteTokens = cacheWriteTokens, cacheMissTokens = cacheMissTokens,
                            cacheResource = wireRequest.promptCache?.cachedContentName))
                    }
                    return true
                }
                else -> {
                    val dropped = pendingCalls.size
                    val detail = if (dropped == 0) "stream ended before completion"
                    else "stream ended before completion; $dropped incomplete tool call(s) were not executed"
                    emitEvent(ModelEvent.Failed("incomplete_stream", "${config.displayName} $detail", true))
                    return true
                }
            }
        }
        return false
    }

    private fun geminiCandidate(json: JsonObject): JsonObject? =
        json.getAsJsonArray("candidates")?.firstOrNull()?.asJsonObject

    private fun collectGeminiPart(
        part: JsonObject,
        pending: MutableMap<Int, MutableToolCallFragment>,
        emitText: (String) -> Unit,
    ) {
        if (part.get("thought")?.takeIf { it.isJsonPrimitive }?.asBoolean != true) {
            part.string("text")?.takeIf(String::isNotEmpty)?.let(emitText)
        }
        part.getAsJsonObject("functionCall")?.let { call ->
            val index = pending.size
            pending[index] = MutableToolCallFragment().apply {
                name = requireNotNull(call.string("name")) { "Gemini functionCall has no name" }
                providerCallId = call.string("id")
                id = providerCallId ?: "gemini_${name}_$index"
                thoughtSignature = part.string("thoughtSignature")
                arguments.append(call.get("args")?.toString() ?: "{}")
            }
        }
    }

    private companion object {
        private const val MAX_SSE_EVENT_CHARS = 4 * 1024 * 1024
        private const val MAX_RESPONSE_CHARS = 4 * 1024 * 1024
        private const val MAX_STREAM_TEXT_CHARS = 16 * 1024 * 1024
    }
}
