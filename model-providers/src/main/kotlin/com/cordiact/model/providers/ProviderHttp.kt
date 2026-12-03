package com.cordiact.model.providers

import com.cordiact.core.context.OverflowClassifier
import com.cordiact.core.conversation.ModelEvent
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

private val publicErrorCodes = setOf(
    "context_length_exceeded", "invalid_request_error", "invalid_api_key", "authentication_error",
    "permission_error", "not_found_error", "rate_limit_error", "rate_limit_exceeded",
    "insufficient_quota", "overloaded_error", "api_error", "unknown_parameter", "unsupported_parameter",
    "INVALID_ARGUMENT", "RESOURCE_EXHAUSTED", "UNAUTHENTICATED", "PERMISSION_DENIED", "NOT_FOUND",
    "UNAVAILABLE", "FAILED_PRECONDITION", "INTERNAL",
)
private val publicErrorField = Regex(
    "(?:tools|functionDeclarations|function_declarations|function|name|parameters|parametersJsonSchema|" +
        "parameters_json_schema|additionalProperties|input_schema|messages|input|contents|content|parts|" +
        "role|model|stream_options|include_usage|max_tokens|max_output_tokens|store|temperature|top_p|generationConfig)" +
        "(?:\\[\\d{1,5}])?(?:\\.(?:function|name|parameters|parametersJsonSchema|parameters_json_schema|" +
        "additionalProperties|functionDeclarations|function_declarations|input_schema|content|parts|role|" +
        "include_usage|maxOutputTokens|temperature|topP)(?:\\[\\d{1,5}])?)*",
)

internal fun ModelProviderConfig.requestUrl(modelId: String): String = when (protocol) {
    ModelProtocol.GEMINI_GENERATE_CONTENT -> endpoint
        .replace("{model}", URLEncoder.encode(modelId, "UTF-8").replace("+", "%20"))
    else -> endpoint
}

internal class StreamLimitException : IllegalStateException()

internal fun JsonObject.string(name: String): String? = get(name)
    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
    ?.asString

internal fun JsonObject.longOrNull(name: String): Long? = get(name)
    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
    ?.asLong

internal fun readHttpFailure(connection: HttpURLConnection, status: Int, credential: String, displayName: String): ModelEvent.Failed {
    val error = runCatching {
        val body = connection.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use {
            readBoundedBody(it, 64 * 1024)
        } ?: return@runCatching null
        JsonParser.parseString(body).asJsonObject.getAsJsonObject("error")
    }.getOrNull()
    val providerCode = sequenceOf("code", "type", "status").mapNotNull { error?.string(it) }
        .firstOrNull { it in publicErrorCodes && (credential.isBlank() || !it.contains(credential)) }
    // Classify raw prose locally, but never display it: providers can echo prompts, files,
    // arguments or credentials in both messages and field violation descriptions.
    val rawMessage = error?.string("message").orEmpty()
    val overflow = status in setOf(400, 413, 422) &&
        OverflowClassifier.classify("http_$status", providerCode.orEmpty() + " " + rawMessage) is
        com.cordiact.core.context.ModelFailure.ContextOverflow
    val param = sequence {
        error?.string("param")?.let { yield(it) }
        error?.get("details")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { detail ->
            detail.takeIf { it.isJsonObject }?.asJsonObject?.get("fieldViolations")
                ?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { violation ->
                    violation.takeIf { it.isJsonObject }?.asJsonObject?.string("field")?.let { yield(it) }
                }
        }
    }.firstOrNull { value ->
        value.length <= 120 && publicErrorField.matches(value) &&
            (credential.isBlank() || !value.contains(credential))
    }
    val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.let { value ->
        value.toLongOrNull() ?: runCatching {
            val deadline = java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
            java.time.Duration.between(java.time.Instant.now(), deadline.toInstant()).seconds
        }.getOrNull()
    }?.coerceAtLeast(0)
    val safeCode = if (overflow) "context_length_exceeded" else providerCode
    val message = buildString {
        append("$displayName returned HTTP $status")
        safeCode?.let { append(" ($it)") }
        param?.let { append("; field: $it") }
    }
    return ModelEvent.Failed("http_$status", message, status == 429 || status >= 500, safeCode, retryAfter)
}

internal fun readBoundedBody(reader: java.io.BufferedReader, maxChars: Int): String {
    val body = StringBuilder()
    val buffer = CharArray(4096)
    while (body.length <= maxChars) {
        val count = reader.read(buffer, 0, minOf(buffer.size, maxChars + 1 - body.length))
        if (count < 0) return body.toString()
        body.append(buffer, 0, count)
    }
    throw StreamLimitException()
}

internal fun readBoundedLine(reader: java.io.BufferedReader, maxChars: Int): String? {
    val line = StringBuilder()
    while (true) {
        val next = reader.read()
        if (next < 0) return if (line.isEmpty()) null else line.toString()
        if (next == '\n'.code) return line.toString().removeSuffix(13.toChar().toString())
        if (line.length >= maxChars) throw StreamLimitException()
        line.append(next.toChar())
    }
}
