package com.cordiact.model.providers

import com.cordiact.core.attachment.TransmissionPlan
import com.cordiact.core.conversation.GenerationParameters
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.ModelGenerationRequest
import com.cordiact.core.conversation.ModelMessage
import com.cordiact.core.conversation.ModelToolCall
import com.cordiact.core.conversation.ModelToolSpec
import com.cordiact.core.conversation.PromptCacheMode
import com.cordiact.core.conversation.ProviderGenerationOptions
import com.cordiact.core.conversation.ReasoningEffort
import com.cordiact.core.conversation.ResponseSpeed
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI

internal class ProviderRequestBody(
    private val config: ModelProviderConfig,
    private val attachments: ProviderAttachmentTransmission,
    private val endpointHost: String,
    private val isDeepSeek: Boolean,
) {
    private val isPublicOpenAi = endpointHost == "api.openai.com" || config.allowInsecureLoopbackForTests

    private fun usesMaxCompletionTokens(modelId: String): Boolean {
        val id = modelId.lowercase()
        val family = id.substringBefore('-')
        return family in setOf("o1", "o3", "o4") || id == "gpt-5" || id.startsWith("gpt-5-") ||
            id.startsWith("gpt-5.")
    }

    private fun mappedValue(value: ReasoningEffort?, mappings: Map<ReasoningEffort, String>?, label: String): String? {
        if (value == null || value == ReasoningEffort.AUTO) return null
        return mappings?.get(value) ?: throw IllegalArgumentException(
            "${config.providerId}/${label}: ${value.name.lowercase()} is not declared for this model",
        )
    }

    private fun mappedValue(value: ResponseSpeed?, mappings: Map<ResponseSpeed, String>?, label: String): String? {
        if (value == null || value == ResponseSpeed.AUTO) return null
        return mappings?.get(value) ?: throw IllegalArgumentException(
            "${config.providerId}/${label}: ${value.name.lowercase()} is not declared for this model",
        )
    }

    fun validateProviderOptions(request: ModelGenerationRequest) {
        val options = request.providerOptions
        val valid = when (config.protocol) {
            ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES ->
                options is ProviderGenerationOptions.None || options is ProviderGenerationOptions.OpenAi ||
                    (config.protocol == ModelProtocol.OPENAI_CHAT_COMPLETIONS && isDeepSeek && options is ProviderGenerationOptions.DeepSeek)
            ModelProtocol.ANTHROPIC_MESSAGES ->
                options is ProviderGenerationOptions.None || options is ProviderGenerationOptions.Anthropic ||
                    (options is ProviderGenerationOptions.DeepSeek && isDeepSeek)
            ModelProtocol.GEMINI_GENERATE_CONTENT -> options is ProviderGenerationOptions.None || options is ProviderGenerationOptions.Gemini
            ModelProtocol.OPENAI_IMAGES -> options is ProviderGenerationOptions.None
        }
        require(valid) { "Unsupported provider options" }
        when (options) {
            is ProviderGenerationOptions.OpenAi -> {
                require(options.verbosity == null || (config.protocol == ModelProtocol.OPENAI_RESPONSES &&
                    options.verbosity in setOf("low", "medium", "high")))
                require(options.promptCacheRetention == null || (isPublicOpenAi && !isDeepSeek &&
                    options.promptCacheRetention in setOf("in_memory", "24h")))
            }
            is ProviderGenerationOptions.DeepSeek -> {
                require(options.outputEffort == null || (options.thinking != false &&
                    options.outputEffort in setOf("low", "high", "max")))
            }
            else -> Unit
        }
    }

    fun encode(
        request: ModelGenerationRequest,
        attachmentPlans: Map<ModelMessage, TransmissionPlan> = emptyMap(),
    ): JsonObject {
        validateProviderOptions(request)
        val parameters = config.defaults.mergedWith(config.modelDefaults[request.model.modelId] ?: GenerationParameters.NONE).mergedWith(request.parameters)
        val capabilities = config.effectiveParameterCapabilities(request.model.modelId)
        val effort = mappedValue(parameters.reasoningEffort, capabilities?.reasoningEffortValues, "reasoning effort")
        if (config.protocol !in setOf(ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES)) {
            require(parameters.responseSpeed == null || parameters.responseSpeed == ResponseSpeed.AUTO) {
                "${config.providerId} does not support response speed parameters"
            }
        }
        return when (config.protocol) {
            ModelProtocol.OPENAI_IMAGES -> error("Use generate_image for image models")
            ModelProtocol.OPENAI_CHAT_COMPLETIONS -> chatCompletionsBody(request, parameters, attachmentPlans, effort, capabilities)
            ModelProtocol.ANTHROPIC_MESSAGES -> messagesBody(request, parameters, attachmentPlans, effort)
            ModelProtocol.GEMINI_GENERATE_CONTENT -> geminiBody(request, parameters, attachmentPlans, effort)
            ModelProtocol.OPENAI_RESPONSES -> responsesBody(request, parameters, attachmentPlans, effort, capabilities)
        }
    }

    private fun chatCompletionsBody(
        request: ModelGenerationRequest,
        parameters: GenerationParameters,
        attachmentPlans: Map<ModelMessage, TransmissionPlan>,
        effort: String?,
        capabilities: ModelParameterCapabilities?,
    ): JsonObject = JsonObject().apply {
        if (URI(config.endpoint).host.equals("api.openai.com", ignoreCase = true)) {
            add("stream_options", JsonObject().apply { addProperty("include_usage", true) })
        }
        addProperty("model", request.model.modelId)
        addProperty("stream", true)
        parameters.temperature?.let { addProperty("temperature", it) }
        val outputField = if (endpointHost == "api.openai.com" && usesMaxCompletionTokens(request.model.modelId)) {
            "max_completion_tokens"
        } else "max_tokens"
        (parameters.maxOutputTokens ?: request.outputBudgetTokens)?.let { addProperty(outputField, it) }
        parameters.topP?.let { addProperty("top_p", it) }
        parameters.stopSequences.takeIf { it.isNotEmpty() }?.let { add("stop", JsonArray().apply { it.forEach(::add) }) }
        val options = request.providerOptions as? ProviderGenerationOptions.OpenAi
        val deepSeekOptions = request.providerOptions as? ProviderGenerationOptions.DeepSeek
        val deepSeekThinking = deepSeekOptions?.thinking ?: effort?.let { it != "off" }.takeIf { isDeepSeek }
        deepSeekThinking?.let { enabled ->
            add("thinking", JsonObject().apply { addProperty("type", if (enabled) "enabled" else "disabled") })
        }
        (deepSeekOptions?.outputEffort ?: effort?.takeIf { isDeepSeek && it != "off" })
            ?.let { addProperty("reasoning_effort", it) }
        (options?.toolChoice ?: deepSeekOptions?.toolChoice)?.let { add("tool_choice", JsonParser.parseString(it)) }
        options?.parallelToolCalls?.let { addProperty("parallel_tool_calls", it) }
        options?.promptCacheRetention?.let { addProperty("prompt_cache_retention", it) }
        if (isPublicOpenAi && !isDeepSeek) request.promptCache?.takeUnless { it.mode == PromptCacheMode.DISABLED }
            ?.key?.let { addProperty("prompt_cache_key", it) }
        options?.responseFormat?.let { format -> add("response_format", JsonObject().apply {
            addProperty("type", "json_schema")
            add("json_schema", JsonObject().apply {
                addProperty("name", format.name)
                addProperty("strict", format.strict)
                add("schema", JsonParser.parseString(format.schemaJson))
            })
        }) }
        if (!isDeepSeek) effort?.let { addProperty("reasoning_effort", it) }
        mappedValue(parameters.responseSpeed, capabilities?.responseSpeedValues, "response speed")
            ?.let { addProperty("service_tier", it) }
        if (request.tools.isNotEmpty()) {
            add("tools", JsonArray().apply {
                request.tools.forEach { tool -> add(JsonObject().apply {
                    addProperty("type", "function")
                    add("function", JsonObject().apply {
                        addProperty("name", wireName(tool.name))
                        addProperty("description", tool.description)
                        add("parameters", JsonParser.parseString(tool.parametersJson))
                    })
                }) }
            })
        }
        add("messages", JsonArray().apply {
            request.messages.forEach { message -> add(JsonObject().apply {
                addProperty("role", openAiRole(message.role))
                when (message.role) {
                    MessageRole.TOOL -> {
                        // A tool result carries no prose, only the id it answers.
                        addProperty("content", message.content)
                        addProperty("tool_call_id", message.toolCallId)
                    }
                    else -> {
                        val plan = attachments.planFor(attachmentPlans, message)
                        if (plan != null) {
                            add("content", attachments.attachmentBlocks(request, plan))
                        } else {
                            addProperty("content", message.content)
                        }
                        if (isDeepSeek) message.continuation?.takeIf {
                            it.model == request.model && it.format == config.protocol.name
                        }?.let { addProperty("reasoning_content", it.payload) }
                        if (message.toolCalls.isNotEmpty()) {
                            add("tool_calls", JsonArray().apply {
                                message.toolCalls.forEach { call -> add(JsonObject().apply {
                                    addProperty("id", call.id)
                                    addProperty("type", "function")
                                    add("function", JsonObject().apply {
                                        addProperty("name", wireName(call.name))
                                        addProperty("arguments", call.argumentsJson)
                                    })
                                }) }
                            })
                        }
                    }
                }
            }) }
        })
    }

    private fun messagesBody(
        request: ModelGenerationRequest,
        parameters: GenerationParameters,
        attachmentPlans: Map<ModelMessage, TransmissionPlan>,
        effort: String?,
    ): JsonObject = JsonObject().apply {
        addProperty("model", request.model.modelId)
        val maxTokens = parameters.maxOutputTokens ?: request.outputBudgetTokens ?: DEFAULT_MAX_OUTPUT_TOKENS
        addProperty("max_tokens", maxTokens)
        addProperty("stream", true)
        val system = request.messages.filter { it.role == MessageRole.SYSTEM }.joinToString("\n") { it.content }
        val anthropicOptions = request.providerOptions as? ProviderGenerationOptions.Anthropic
        val deepSeekOptions = request.providerOptions as? ProviderGenerationOptions.DeepSeek
        val cacheStablePrefix = !isDeepSeek && (endpointHost == "api.anthropic.com" || config.allowInsecureLoopbackForTests) &&
            request.promptCache?.mode != PromptCacheMode.DISABLED &&
            (anthropicOptions?.cacheStablePrefix ?: (request.promptCache != null))
        if (system.isNotEmpty()) {
            if (cacheStablePrefix) add("system", JsonArray().apply { add(JsonObject().apply {
                addProperty("type", "text")
                addProperty("text", system)
                add("cache_control", JsonObject().apply {
                    addProperty("type", "ephemeral")
                    if (request.promptCache?.retention == com.cordiact.core.conversation.PromptCacheRetention.ONE_HOUR) {
                        addProperty("ttl", "1h")
                    }
                })
            }) }) else addProperty("system", system)
        }
        parameters.temperature?.let { addProperty("temperature", it) }
        parameters.topP?.let { addProperty("top_p", it) }
        parameters.stopSequences.takeIf { it.isNotEmpty() }?.let { add("stop_sequences", JsonArray().apply { it.forEach(::add) }) }
        (anthropicOptions?.toolChoice ?: deepSeekOptions?.toolChoice)?.let { add("tool_choice", JsonParser.parseString(it)) }
        if (isDeepSeek) {
            val enabled = deepSeekOptions?.thinking ?: effort?.let { it != "off" }
            enabled?.let { add("thinking", JsonObject().apply { addProperty("type", if (it) "enabled" else "disabled") }) }
            (deepSeekOptions?.outputEffort ?: effort?.takeUnless { it == "off" })?.let { value ->
                add("output_config", JsonObject().apply { addProperty("effort", value) })
            }
        } else {
            val budget = anthropicOptions?.thinkingBudgetTokens ?: effort?.toIntOrNull()
            if (budget != null) {
                require(budget in 1024 until maxTokens) { "Claude thinking budget must be at least 1024 and less than max_tokens" }
                add("thinking", JsonObject().apply {
                    addProperty("type", "enabled")
                    addProperty("budget_tokens", budget)
                })
            } else if (effort == "off") {
                add("thinking", JsonObject().apply { addProperty("type", "disabled") })
            }
        }
        if (request.tools.isNotEmpty()) {
            add("tools", JsonArray().apply {
                request.tools.forEach { tool -> add(JsonObject().apply {
                    addProperty("name", wireName(tool.name))
                    addProperty("description", tool.description)
                    // Anthropic calls the schema input_schema, not parameters.
                    add("input_schema", JsonParser.parseString(tool.parametersJson))
                }) }
            })
        }
        add("messages", JsonArray().apply {
            request.messages.filter { it.role != MessageRole.SYSTEM }.forEach { message ->
                val previous = if (size() > 0) get(size() - 1).asJsonObject else null
                val previousBlocks = previous?.get("content")?.takeIf { it.isJsonArray }?.asJsonArray
                val turn = JsonObject().apply {
                    // A tool result is a *user* turn in this protocol, and its content is an array
                    // of blocks rather than a string.
                    addProperty("role", if (message.role == MessageRole.ASSISTANT) "assistant" else "user")
                    when (message.role) {
                        MessageRole.TOOL -> add("content", JsonArray().apply {
                            add(JsonObject().apply {
                                addProperty("type", "tool_result")
                                addProperty("tool_use_id", message.toolCallId)
                                addProperty("content", message.content)
                                if (message.toolSuccess == false) addProperty("is_error", true)
                            })
                        })
                        else -> if (message.toolCalls.isEmpty() && !attachments.hasAttachmentParts(message)) {
                            addProperty("content", message.content)
                        } else {
                            add("content", JsonArray().apply {
                                message.continuation?.takeIf {
                                    it.model == request.model && it.format == config.protocol.name
                                }?.let { replay ->
                                    JsonParser.parseString(replay.payload).asJsonArray.forEach(::add)
                                }
                                val plan = attachments.planFor(attachmentPlans, message)
                                if (plan != null) {
                                    attachments.attachmentBlocks(request, plan).forEach(::add)
                                } else if (message.content.isNotBlank()) {
                                    add(JsonObject().apply {
                                        addProperty("type", "text")
                                        addProperty("text", message.content)
                                    })
                                }
                                message.toolCalls.forEach { call -> add(JsonObject().apply {
                                    addProperty("type", "tool_use")
                                    addProperty("id", call.id)
                                    addProperty("name", wireName(call.name))
                                    add("input", JsonParser.parseString(call.argumentsJson.ifBlank { "{}" }))
                                }) }
                            })
                        }
                    }
                }
                if (message.role == MessageRole.TOOL && previous?.string("role") == "user" &&
                    previousBlocks?.firstOrNull()?.asJsonObject?.string("type") == "tool_result") {
                    checkNotNull(previousBlocks).addAll(turn.getAsJsonArray("content"))
                } else add(turn)
            }
        })
    }

    private fun geminiBody(
        request: ModelGenerationRequest,
        parameters: GenerationParameters,
        attachmentPlans: Map<ModelMessage, TransmissionPlan>,
        effort: String?,
    ): JsonObject = JsonObject().apply {
        val cached = request.promptCache?.cachedContentName
        val system = request.messages.filter { it.role == MessageRole.SYSTEM }
        if (cached == null && system.isNotEmpty()) add("systemInstruction", JsonObject().apply {
            add("parts", JsonArray().apply { system.forEach { add(JsonObject().apply { addProperty("text", it.content) }) } })
        })
        if (cached == null && request.tools.isNotEmpty()) add("tools", geminiToolDeclarations(request.tools))
        cached?.let { addProperty("cachedContent", it) }
        val historicalCalls = mutableMapOf<String, ModelToolCall>()
        add("contents", JsonArray().apply {
            request.messages.filter { it.role != MessageRole.SYSTEM }.forEach { message ->
                val turn = JsonObject().apply {
                    message.toolCalls.forEach { historicalCalls[it.id] = it }
                    // A function result is a user turn here as well, as a functionResponse part.
                    addProperty("role", if (message.role == MessageRole.ASSISTANT) "model" else "user")
                    when (message.role) {
                        MessageRole.TOOL -> add("parts", JsonArray().apply {
                            add(JsonObject().apply {
                                add("functionResponse", JsonObject().apply {
                                    val call = historicalCalls[message.toolCallId]
                                    addProperty("name", wireName(requireNotNull(message.toolName ?: call?.name)))
                                    call?.geminiCallId?.let { addProperty("id", it) }
                                    add("response", JsonObject().apply {
                                        addProperty("content", message.content)
                                    })
                                })
                            })
                        })
                        else -> add("parts", JsonArray().apply {
                            val plan = attachments.planFor(attachmentPlans, message)
                            if (plan != null) {
                                attachments.attachmentBlocks(request, plan).forEach(::add)
                            } else if (message.content.isNotBlank() || message.toolCalls.isEmpty()) {
                                add(JsonObject().apply { addProperty("text", message.content) })
                            }
                            message.toolCalls.forEach { call -> add(JsonObject().apply {
                                call.geminiThoughtSignature?.let { addProperty("thoughtSignature", it) }
                                add("functionCall", JsonObject().apply {
                                    addProperty("name", wireName(call.name))
                                    call.geminiCallId?.let { addProperty("id", it) }
                                    add("args", JsonParser.parseString(call.argumentsJson.ifBlank { "{}" }))
                                })
                            }) }
                        })
                    }
                }
                val previous = if (size() > 0) get(size() - 1).asJsonObject else null
                if (previous != null && previous.get("role") == turn.get("role")) {
                    previous.getAsJsonArray("parts").addAll(turn.getAsJsonArray("parts"))
                } else add(turn)
            }
        })
        val options = request.providerOptions as? ProviderGenerationOptions.Gemini
        val thinkingBudget = options?.thinkingBudgetTokens ?: effort?.toIntOrNull()
        if (parameters.temperature != null || parameters.maxOutputTokens != null || request.outputBudgetTokens != null ||
            parameters.topP != null || parameters.topK != null || parameters.stopSequences.isNotEmpty() ||
            options != null || thinkingBudget != null) {
            add("generationConfig", JsonObject().apply {
                parameters.temperature?.let { addProperty("temperature", it) }
                (parameters.maxOutputTokens ?: request.outputBudgetTokens)?.let { addProperty("maxOutputTokens", it) }
                parameters.topP?.let { addProperty("topP", it) }
                parameters.topK?.let { addProperty("topK", it) }
                parameters.stopSequences.takeIf { it.isNotEmpty() }?.let { add("stopSequences", JsonArray().apply { it.forEach(::add) }) }
                if (thinkingBudget != null || options?.includeThoughts != null) add("thinkingConfig", JsonObject().apply {
                    thinkingBudget?.let { addProperty("thinkingBudget", it) }
                    options?.includeThoughts?.let { addProperty("includeThoughts", it) }
                })
                options?.responseMimeType?.let { addProperty("responseMimeType", it) }
                options?.responseSchemaJson?.let { add("responseSchema", JsonParser.parseString(it)) }
            })
        }
    }

    private fun responsesBody(
        request: ModelGenerationRequest,
        parameters: GenerationParameters,
        attachmentPlans: Map<ModelMessage, TransmissionPlan>,
        effort: String?,
        capabilities: ModelParameterCapabilities?,
    ): JsonObject = JsonObject().apply {
        addProperty("store", false)
        addProperty("model", request.model.modelId)
        addProperty("stream", true)
        val instructionPrefix = request.messages.takeWhile { it.role == MessageRole.SYSTEM }
        val instructions = instructionPrefix.joinToString("\n") { it.content }
        if (instructions.isNotBlank()) addProperty("instructions", instructions)
        (parameters.maxOutputTokens ?: request.outputBudgetTokens)?.let { addProperty("max_output_tokens", it) }
        parameters.temperature?.let { addProperty("temperature", it) }
        parameters.topP?.let { addProperty("top_p", it) }
        val options = request.providerOptions as? ProviderGenerationOptions.OpenAi
        options?.parallelToolCalls?.let { addProperty("parallel_tool_calls", it) }
        options?.toolChoice?.let { add("tool_choice", JsonParser.parseString(it)) }
        options?.promptCacheRetention?.let { addProperty("prompt_cache_retention", it) }
        if (isPublicOpenAi) request.promptCache?.takeUnless { it.mode == PromptCacheMode.DISABLED }
            ?.key?.let { addProperty("prompt_cache_key", it) }
        effort?.let { add("reasoning", JsonObject().apply { addProperty("effort", it) }) }
        mappedValue(parameters.responseSpeed, capabilities?.responseSpeedValues, "response speed")
            ?.let { addProperty("service_tier", it) }
        if (options?.verbosity != null || options?.responseFormat != null) add("text", JsonObject().apply {
            options?.verbosity?.let { addProperty("verbosity", it) }
            options?.responseFormat?.let { format -> add("format", JsonObject().apply {
                addProperty("type", "json_schema")
                addProperty("name", format.name)
                addProperty("strict", format.strict)
                add("schema", JsonParser.parseString(format.schemaJson))
            }) }
        })
        if (request.tools.isNotEmpty()) {
            add("tools", JsonArray().apply {
                request.tools.forEach { tool -> add(JsonObject().apply {
                    // Flat here: type, name and parameters sit at the top level rather than
                    // nested under "function" as in chat completions.
                    addProperty("type", "function")
                    addProperty("name", wireName(tool.name))
                    addProperty("description", tool.description)
                    add("parameters", JsonParser.parseString(tool.parametersJson))
                }) }
            })
        }
        add("input", JsonArray().apply {
            request.messages.drop(instructionPrefix.size).forEach { message -> when (message.role) {
                // A tool result is its own top-level item, not a message with a role.
                MessageRole.TOOL -> add(JsonObject().apply {
                    addProperty("type", "function_call_output")
                    addProperty("call_id", message.toolCallId)
                    addProperty("output", message.content)
                })
                else -> {
                    add(JsonObject().apply {
                        addProperty("role", when (message.role) {
                            MessageRole.SYSTEM -> "system"
                            MessageRole.USER -> "user"
                            MessageRole.ASSISTANT -> "assistant"
                            MessageRole.TOOL -> "user"
                        })
                        val plan = attachments.planFor(attachmentPlans, message)
                        if (plan != null) {
                            add("content", attachments.attachmentBlocks(request, plan))
                        } else {
                            addProperty("content", message.content)
                        }
                    })
                    // An assistant tool request is also a top-level item, keyed by call_id.
                    message.toolCalls.forEach { call -> add(JsonObject().apply {
                        addProperty("type", "function_call")
                        addProperty("call_id", call.id)
                        addProperty("name", wireName(call.name))
                        addProperty("arguments", call.argumentsJson.ifBlank { "{}" })
                    }) }
                }
            } }
        })
    }

    private fun openAiRole(role: MessageRole): String = when (role) {
        MessageRole.SYSTEM -> "system"
        MessageRole.USER -> "user"
        MessageRole.ASSISTANT -> "assistant"
        MessageRole.TOOL -> "tool"
    }

    private companion object {
        private const val DEFAULT_MAX_OUTPUT_TOKENS = 8192
    }
}

internal fun geminiToolDeclarations(tools: List<ModelToolSpec>): JsonArray = JsonArray().apply {
    add(JsonObject().apply {
        add("functionDeclarations", JsonArray().apply {
            for (tool in tools) add(JsonObject().apply {
                addProperty("name", wireName(tool.name))
                addProperty("description", tool.description)
                add("parametersJsonSchema", JsonParser.parseString(tool.parametersJson))
            })
        })
    })
}
