package com.cordiact.core.remote

import com.cordiact.core.composer.WorkbenchCommand
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal class ClaudeSessionBackend(
    private val endpoint: RemoteEndpoint,
    private val http: OkHttpClient,
) : SessionBackend {
    private val stream = MutableSharedFlow<RemoteEvent>(extraBufferCapacity = 128)
    override val events = stream.asSharedFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = linkedMapOf<String, RemoteInteraction>()
    @Volatile private var connected = false
    @Volatile private var closed = false
    @Volatile private var selected: String? = null
    private var observer: Job? = null
    override val isConnected get() = connected

    override suspend fun connect() {
        check(!closed)
        if (connected) return
        check(rpc("health").long("version") == 1L) { "不支持此 Claude 宿主协议版本" }
        connected = true
    }

    override suspend fun list(): List<RemoteSession> {
        connect()
        return rpc("sessions").items("sessions").map { decode(requireNotNull(it.obj())) }
    }

    override suspend fun create(directory: String?): RemoteSession =
        decode(rpc("sessions", json("directory" to directory)))

    override suspend fun fork(sessionId: String): RemoteSession =
        decode(rpc("sessions/$sessionId/fork"))

    override suspend fun inspect(sessionId: String): RemoteSession = snapshot(sessionId).session

    override suspend fun open(sessionId: String): RemoteSession {
        connect()
        selected = null
        observer?.cancel()
        synchronized(pending) { pending.clear() }
        val initial = snapshot(sessionId)
        selected = sessionId
        observer = scope.launch {
            try {
                var last: RemoteSession? = initial.session
                var current = initial
                while (selected == sessionId) {
                    if (last != current.session) stream.emit(RemoteEvent.Snapshot(current.session))
                    val previous = synchronized(pending) {
                        pending.toMap().also {
                            pending.clear()
                            pending.putAll(current.interactions.associateBy(RemoteInteraction::id))
                        }
                    }
                    for (id in previous.keys - current.interactions.map { it.id }.toSet()) {
                        stream.emit(RemoteEvent.InteractionClosed(sessionId, id))
                    }
                    for (interaction in current.interactions) {
                        if (previous[interaction.id] != interaction) stream.emit(RemoteEvent.Interaction(sessionId, interaction))
                    }
                    last = current.session
                    delay(650)
                    current = snapshot(sessionId)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!closed && selected == sessionId) {
                    connected = false
                    selected = null
                    synchronized(pending) { pending.clear() }
                    stream.emit(RemoteEvent.Disconnected(failure.message ?: "Claude 连接中断"))
                }
            }
        }
        return initial.session
    }

    override suspend fun send(sessionId: String, text: String) {
        requireSelected(sessionId)
        rpc("sessions/$sessionId/send", json("text" to text))
    }

    override suspend fun interrupt(sessionId: String) {
        requireSelected(sessionId)
        rpc("sessions/$sessionId/stop", json())
    }

    override suspend fun answer(interactionId: String, reply: RemoteReply) {
        val sessionId = requireNotNull(selected)
        require(endpoint.answerInteractions && synchronized(pending) { pending.containsKey(interactionId) }) { "此请求已失效" }
        val fields = when (reply) {
            is RemoteReply.Approval -> json("allow" to reply.allow)
            is RemoteReply.Answers -> json("answers" to JsonObject().apply {
                reply.values.forEach { (key, values) -> add(key, values.map(::JsonPrimitive).jsonArray()) }
            })
        }
        fields.addProperty("id", interactionId)
        rpc("sessions/$sessionId/reply", fields)
    }

    override suspend fun commands(sessionId: String): Set<WorkbenchCommand> {
        val capabilities = linkedSetOf(WorkbenchCommand.DIFF)
        if (inspect(sessionId).writable) {
            capabilities.add(WorkbenchCommand.FORK)
            capabilities.add(WorkbenchCommand.PLAN)
            if (models(sessionId).isNotEmpty()) capabilities.add(WorkbenchCommand.MODEL)
        }
        return capabilities
    }

    override suspend fun models(sessionId: String): List<RemoteModel> =
        rpc("sessions/$sessionId/models").items("models").map {
            val model = requireNotNull(it.obj())
            RemoteModel(model.requiredText("id"), model.requiredText("title"))
        }

    override suspend fun execute(sessionId: String, command: WorkbenchCommand, argument: String) {
        requireSelected(sessionId)
        when (command) {
            WorkbenchCommand.MODEL -> rpc("sessions/$sessionId/model", json("model" to argument))
            WorkbenchCommand.PLAN -> rpc("sessions/$sessionId/plan", json("enabled" to (argument != "off")))
            else -> super.execute(sessionId, command, argument)
        }
    }

    override suspend fun diff(sessionId: String): String {
        requireSelected(sessionId)
        return rpc("sessions/$sessionId/diff").requiredText("diff")
    }

    override fun close() {
        closed = true
        connected = false
        selected = null
        scope.cancel()
        synchronized(pending) { pending.clear() }
    }

    private fun requireSelected(id: String) {
        check(connected && selected == id) { "请重新连接并打开目标会话" }
    }

    private data class Snapshot(val session: RemoteSession, val interactions: List<RemoteInteraction>)

    private suspend fun snapshot(id: String): Snapshot {
        val response = rpc("sessions/$id")
        val decoded = decode(requireNotNull(response.record("session")))
        check(decoded.id == id) { "宿主返回了不同的会话" }
        return Snapshot(decoded, response.items("prompts").mapNotNull { item ->
            val prompt = item.obj() ?: return@mapNotNull null
            RemoteInteraction(prompt.requiredText("id"), prompt.requiredText("title"), prompt.requiredText("details"),
                prompt.items("questions").map { field ->
                    val question = requireNotNull(field.obj())
                    RemoteQuestion(question.requiredText("id"), question.requiredText("text"), question.items("options").mapNotNull { it.str() },
                        question.flag("multiple") == true)
                }, endpoint.answerInteractions && prompt.flag("canApprove") == true)
        }.takeIf { endpoint.answerInteractions }.orEmpty())
    }

    private fun decode(row: JsonObject) = RemoteSession(
        row.requiredText("id"), row.requiredText("title"), row.text("directory"),
        row.items("transcript").map { field ->
            val item = requireNotNull(field.obj())
            RemoteItem(item.requiredText("id"), RemoteItemKind.valueOf(item.requiredText("kind")), item.requiredText("text"))
        },
        row.flag("active") == true, row.flag("writable") == true, row.long("pendingInteractions")?.toInt(),
    )

    private suspend fun rpc(path: String, payload: JsonObject? = null): JsonObject = withContext(Dispatchers.IO) {
        check(!closed)
        val url = endpoint.parse().newBuilder().addPathSegments(path).build()
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer " + requireNotNull(endpoint.token) { "请输入宿主连接令牌" })
        if (payload != null) request.post(payload.toString().toRequestBody("application/json".toMediaType()))
        http.newCall(request.build()).execute().use { response ->
            if (response.code == 401) throw RemoteAuthenticationException("Claude 宿主拒绝了连接令牌")
            val source = requireNotNull(response.body).source()
            if (source.request(8L * 1024 * 1024 + 1)) throw RemoteProtocolException("Claude 宿主响应超出限制")
            val decoded = parseRemoteJson(source.readUtf8())
            if (!response.isSuccessful) throw RemoteProtocolException(decoded.text("error") ?: "Claude 宿主请求失败")
            decoded
        }
    }
}
