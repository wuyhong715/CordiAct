package com.cordiact.core.remote

import com.cordiact.core.composer.WorkbenchCommand

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.SharedFlow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

enum class RemoteBackendKind(val title: String) {
    CODEX("Codex CLI"),
    DEEPSEEK_HARNESS("DeepSeek Harness"),
    CLAUDE_CODE("Claude Code"),
}

class RemoteEndpoint(
    val kind: RemoteBackendKind,
    val url: String,
    val token: String? = null,
    val answerInteractions: Boolean = true,
    val allowLoopbackCleartext: Boolean = false,
) {
    /** Accept the same credential-free endpoint syntax for the transport and persisted settings. */
    fun validatedUrl(): String {
        parse()
        return url
    }

    internal fun parse(): HttpUrl {
        val normalized = when {
            url.startsWith("wss://") -> "https://" + url.removePrefix("wss://")
            url.startsWith("ws://") -> "http://" + url.removePrefix("ws://")
            else -> url
        }
        val endpoint = requireNotNull(normalized.toHttpUrlOrNull()) { "Invalid remote endpoint" }
        require(endpoint.username.isEmpty() && endpoint.password.isEmpty() &&
            endpoint.query == null && endpoint.fragment == null) { "Use the separate credential field" }
        require(endpoint.isHttps || (allowLoopbackCleartext && endpoint.host in LOOPBACK_HOSTS)) {
            "Use a TLS endpoint or a loopback SSH tunnel"
        }
        return endpoint
    }

    private companion object {
        val LOOPBACK_HOSTS = setOf("127.0.0.1", "::1")
    }
}

data class RemoteSession(
    val id: String,
    val title: String,
    val directory: String? = null,
    val transcript: List<RemoteItem> = emptyList(),
    val active: Boolean = false,
    val writable: Boolean = true,
    val pendingInteractions: Int? = null,
)

enum class RemoteItemKind { USER, ASSISTANT, TOOL, DIFF, STATUS }

data class RemoteItem(val id: String, val kind: RemoteItemKind, val text: String)
data class RemoteQuestion(val id: String, val text: String, val options: List<String> = emptyList(), val multiple: Boolean = false)
data class RemoteInteraction(
    val id: String,
    val title: String,
    val details: String,
    val questions: List<RemoteQuestion> = emptyList(),
    val canApprove: Boolean = true,
)

sealed interface RemoteReply {
    data class Approval(val allow: Boolean) : RemoteReply
    data class Answers(val values: Map<String, List<String>>) : RemoteReply
}

sealed interface RemoteEvent {
    data class Snapshot(val session: RemoteSession) : RemoteEvent
    data class Item(val sessionId: String, val item: RemoteItem) : RemoteEvent
    data class ItemRemoved(val sessionId: String, val itemId: String) : RemoteEvent
    data class Interaction(val sessionId: String, val interaction: RemoteInteraction) : RemoteEvent
    data class InteractionClosed(val sessionId: String, val interactionId: String) : RemoteEvent
    data class Status(val sessionId: String, val active: Boolean, val message: String? = null) : RemoteEvent
    data class Disconnected(val message: String) : RemoteEvent
}

interface SessionBackend : AutoCloseable {
    val events: SharedFlow<RemoteEvent>

    /** State and interaction IDs are scoped to the current transport generation. */
    val isConnected: Boolean

    suspend fun connect()
    suspend fun list(): List<RemoteSession>
    suspend fun create(directory: String?): RemoteSession
    suspend fun fork(sessionId: String): RemoteSession =
        throw RemoteProtocolException("此宿主不支持从会话创建分支")
    suspend fun open(sessionId: String): RemoteSession
    /** Read saved history without taking ownership of the remote session or its approvals. */
    suspend fun inspect(sessionId: String): RemoteSession =
        throw RemoteProtocolException("此宿主未提供只读历史")
    suspend fun commands(sessionId: String): Set<WorkbenchCommand> = emptySet()
    suspend fun models(sessionId: String): List<RemoteModel> = emptyList()
    suspend fun diff(sessionId: String): String? = null
    suspend fun execute(sessionId: String, command: WorkbenchCommand, argument: String) {
        throw RemoteProtocolException("此会话不支持 ${command.invocation}")
    }
    suspend fun send(sessionId: String, text: String)
    suspend fun interrupt(sessionId: String)
    suspend fun answer(interactionId: String, reply: RemoteReply)
}

data class RemoteModel(val id: String, val title: String)

class RemoteProtocolException(message: String) : IllegalStateException(message)

/** The host rejected the credential during authentication. */
class RemoteAuthenticationException(message: String) : IllegalStateException(message)

fun openRemoteBackend(endpoint: RemoteEndpoint): SessionBackend = openRemoteBackend(endpoint, remoteHttpClient)

private val remoteHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .pingInterval(15, TimeUnit.SECONDS)
    .build()

internal fun openRemoteBackend(endpoint: RemoteEndpoint, http: OkHttpClient): SessionBackend =
    when (endpoint.kind) {
        RemoteBackendKind.CODEX -> CodexSessionBackend(endpoint, http)
        RemoteBackendKind.DEEPSEEK_HARNESS -> DshSessionBackend(endpoint, http)
        RemoteBackendKind.CLAUDE_CODE -> ClaudeSessionBackend(endpoint, http)
    }

internal fun json(vararg fields: Pair<String, Any?>): JsonObject = JsonObject().apply {
    fields.forEach { (key, value) ->
        when (value) {
            null -> Unit
            is String -> addProperty(key, value)
            is Number -> addProperty(key, value)
            is Boolean -> addProperty(key, value)
            is JsonElement -> add(key, value)
            else -> error("Unsupported JSON field")
        }
    }
}

internal fun Iterable<JsonElement>.jsonArray(): JsonArray = JsonArray().also { array -> forEach(array::add) }
internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject
internal fun JsonElement?.array(): List<JsonElement> = (this as? JsonArray)?.toList().orEmpty()
internal fun JsonElement?.str(): String? = this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
internal fun JsonObject.text(key: String): String? = get(key).str()
internal fun JsonObject.record(key: String): JsonObject? = get(key).obj()
internal fun JsonObject.items(key: String): List<JsonElement> = get(key).array()
internal fun JsonObject.flag(key: String): Boolean? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
internal fun JsonObject.long(key: String): Long? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.toString()?.toLongOrNull()

internal fun parseRemoteJson(text: String): JsonObject =
    JsonParser.parseString(text).obj() ?: throw RemoteProtocolException("Expected a remote object")

internal fun JsonObject.requiredText(key: String): String =
    text(key) ?: throw RemoteProtocolException("Remote response lacks ${key}")
