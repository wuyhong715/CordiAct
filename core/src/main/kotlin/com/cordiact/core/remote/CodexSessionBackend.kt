package com.cordiact.core.remote

import com.cordiact.core.composer.WorkbenchCommand

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class CodexSessionBackend(
    private val endpoint: RemoteEndpoint,
    private val http: OkHttpClient,
) : SessionBackend {
    private val connectLock = Mutex()
    private val eventStream = MutableSharedFlow<RemoteEvent>(extraBufferCapacity = 256)
    override val events = eventStream.asSharedFlow()
    private val lifecycle = Any()
    @Volatile private var connection: Connection? = null
    @Volatile private var closed = false
    override val isConnected get() = connection?.ready == true

    override suspend fun connect() {
        connectLock.withLock {
            check(!closed) { "Remote backend is closed" }
            if (connection?.ready == true) return
            val active = Connection()
            synchronized(lifecycle) {
                check(!closed) { "Remote backend is closed" }
                connection = active
            }
            try {
                active.start()
                active.call("initialize", json("clientInfo" to json(
                    "name" to "cordiact", "title" to "CordiAct", "version" to "0.1.0",
                ), "capabilities" to json("experimentalApi" to true)))
                active.notify("initialized")
                synchronized(lifecycle) {
                    if (connection !== active) throw RemoteProtocolException("Codex connection changed during initialization")
                    active.ready = true
                }
            } catch (failure: Throwable) {
                active.dispose()
                synchronized(lifecycle) { if (connection === active) connection = null }
                throw failure
            }
        }
    }

    override suspend fun list(): List<RemoteSession> {
        connect()
        val active = requireConnection()
        val threads = linkedMapOf<String, RemoteSession>()
        var cursor: String? = null
        repeat(10) {
            val result = active.call("thread/list", json("cursor" to cursor, "limit" to 50))
            result.items("data").mapNotNull { it.obj()?.let(::decodeCodexThread) }
                .forEach { threads[it.id] = it }
            val next = result.text("nextCursor")
            if (next == null || next == cursor) return threads.values.toList()
            cursor = next
        }
        return threads.values.toList()
    }

    override suspend fun create(directory: String?): RemoteSession {
        connect()
        return requireConnection().session("thread/start", json("cwd" to directory?.takeIf(String::isNotBlank)))
    }

    override suspend fun fork(sessionId: String): RemoteSession {
        connect()
        val active = requireConnection()
        var child: RemoteSession? = null
        active.call("thread/fork", json("threadId" to sessionId)) { result ->
            val thread = result.record("thread") ?: throw RemoteProtocolException("Codex 未返回分支会话")
            child = decodeCodexThread(thread)
        }
        return requireNotNull(child)
    }

    override suspend fun open(sessionId: String): RemoteSession {
        connect()
        return requireConnection().session("thread/resume", json("threadId" to sessionId))
    }

    override suspend fun inspect(sessionId: String): RemoteSession {
        connect()
        val thread = requireConnection().call("thread/read", json("threadId" to sessionId, "includeTurns" to true))
            .record("thread") ?: throw RemoteProtocolException("Codex 未返回会话")
        return decodeCodexThread(thread).also { check(it.id == sessionId) }
    }

    override suspend fun commands(sessionId: String): Set<WorkbenchCommand> {
        val active = requireConnection()
        active.requireThread(sessionId)
        return setOf(
            WorkbenchCommand.MODEL,
            WorkbenchCommand.COMPACT,
            WorkbenchCommand.REVIEW,
            WorkbenchCommand.DIFF,
            WorkbenchCommand.PLAN,
            WorkbenchCommand.FORK,
        )
    }

    override suspend fun models(sessionId: String): List<RemoteModel> =
        requireConnection().call("model/list", json()).items("data").mapNotNull { field ->
            val row = field.obj() ?: return@mapNotNull null
            val id = row.text("model") ?: return@mapNotNull null
            RemoteModel(id, row.text("displayName") ?: id)
        }

    override suspend fun execute(sessionId: String, command: WorkbenchCommand, argument: String) {
        val active = requireConnection()
        active.requireThread(sessionId)
        val params = json("threadId" to sessionId)
        when (command) {
            WorkbenchCommand.COMPACT -> active.call("thread/compact/start", params)
            WorkbenchCommand.REVIEW -> active.call("review/start", params.apply {
                add("target", json("type" to "uncommittedChanges"))
            })
            WorkbenchCommand.MODEL -> {
                require(models(sessionId).any { it.id == argument }) { "请选择宿主提供的模型" }
                active.call("thread/settings/update", params.apply { addProperty("model", argument) })
                active.modelSettings[sessionId]?.addProperty("model", argument)
            }
            WorkbenchCommand.PLAN -> {
                val settings = active.modelSettings[sessionId]?.deepCopy() ?: run {
                    val model = models(sessionId).firstOrNull()?.id
                        ?: throw RemoteProtocolException("Codex 未提供可用模型")
                    json(
                        "model" to model,
                        "reasoning_effort" to com.google.gson.JsonNull.INSTANCE,
                        "developer_instructions" to com.google.gson.JsonNull.INSTANCE,
                    )
                }
                active.call("thread/settings/update", params.apply {
                    add("collaborationMode", json("mode" to if (argument == "off") "default" else "plan", "settings" to settings))
                })
            }
            else -> super.execute(sessionId, command, argument)
        }
    }

    override suspend fun send(sessionId: String, text: String) {
        require(text.isNotBlank()) { "Remote message is empty" }
        val active = requireConnection()
        active.requireThread(sessionId)
        val result = active.call("turn/start", json(
            "threadId" to sessionId,
            "input" to listOf(json("type" to "text", "text" to text)).jsonArray(),
        ))
        result.record("turn")?.text("id")?.let { active.turns[sessionId] = it }
    }

    override suspend fun interrupt(sessionId: String) {
        val active = requireConnection()
        val turn = active.turns[sessionId] ?: active.readActiveTurn(sessionId)
            ?: throw RemoteProtocolException("No active turn is known")
        active.call("turn/interrupt", json("threadId" to sessionId, "turnId" to turn))
    }

    override suspend fun answer(interactionId: String, reply: RemoteReply) {
        require(endpoint.answerInteractions) { "This connection observes interactions" }
        requireConnection().answer(interactionId, reply)
    }

    override fun close() = synchronized(lifecycle) {
        closed = true
        connection?.dispose()
        connection = null
    }

    private fun requireConnection(): Connection =
        connection?.takeIf { it.ready } ?: throw RemoteProtocolException("Reconnect and open the remote session")

    private inner class Connection {
        private lateinit var socket: RemoteSocket
        private val generation = UUID.randomUUID().toString()
        private val requests = ConcurrentHashMap<String, RequestWaiter>()
        private val interactions = ConcurrentHashMap<String, CodexInteraction>()
        private val interactionDetails = ConcurrentHashMap<Pair<String, String>, RemoteItem>()
        private val opened = ConcurrentHashMap.newKeySet<String>()
        private val deltas = mutableMapOf<Pair<String, String>, StringBuilder>()
        val turns = ConcurrentHashMap<String, String>()
        @Volatile var ready = false

        suspend fun start() {
            val request = Request.Builder().url(endpoint.parse()).apply {
                endpoint.token?.takeIf(String::isNotBlank)?.let { header("Authorization", "Bearer $it") }
            }.build()
            synchronized(lifecycle) {
                check(connection === this && !closed) { "Remote backend is closed" }
                socket = RemoteSocket(http, request, ::receive, ::disconnected)
            }
            withTimeout(15_000) { socket.awaitOpen() }
        }

        fun emit(event: RemoteEvent) {
            if (connection === this && !eventStream.tryEmit(event)) {
                throw RemoteProtocolException("Remote event queue overflow")
            }
        }

        val modelSettings = ConcurrentHashMap<String, JsonObject>()

        fun requireThread(sessionId: String) {
            require(sessionId in opened) { "Open the remote session first" }
        }

        suspend fun readActiveTurn(sessionId: String): String? {
            requireThread(sessionId)
            val thread = call("thread/read", json("threadId" to sessionId, "includeTurns" to true))
                .record("thread") ?: return null
            val turn = thread.items("turns").mapNotNull { it.obj() }
                .lastOrNull { it.text("status") == "inProgress" }
                ?.text("id")
            if (turn != null) turns[sessionId] = turn
            return turn
        }

        suspend fun session(method: String, params: JsonObject): RemoteSession {
            var snapshot: RemoteSession? = null
            call(method, params) { result ->
                val thread = result.record("thread") ?: throw RemoteProtocolException("Remote result has no thread")
                val session = decodeCodexThread(thread)
                val requested = params.text("threadId")
                require(requested == null || requested == session.id) { "Codex returned a different thread" }
                snapshot = session
                result.text("model")?.let { model ->
                    modelSettings[session.id] = json("model" to model).apply {
                        add("reasoning_effort", result.get("reasoningEffort") ?: com.google.gson.JsonNull.INSTANCE)
                        add("developer_instructions", com.google.gson.JsonNull.INSTANCE)
                    }
                }
                opened.add(session.id)
                session.transcript.filter { it.kind == RemoteItemKind.TOOL || it.kind == RemoteItemKind.DIFF }
                    .takeLast(256).forEach { interactionDetails[session.id to it.id] = it }
                thread.items("turns").mapNotNull { it.obj() }.lastOrNull { it.text("status") == "inProgress" }
                    ?.text("id")?.let { turns[session.id] = it }
                emit(RemoteEvent.Snapshot(session))
            }
            return checkNotNull(snapshot)
        }

        suspend fun call(method: String, params: JsonObject, beforeResult: (JsonObject) -> Unit = {}): JsonObject {
            val id = UUID.randomUUID().toString()
            val waiter = RequestWaiter(CompletableDeferred(), beforeResult)
            try {
                synchronized(lifecycle) {
                    if (connection !== this) throw RemoteProtocolException("Codex connection changed")
                    requests[id] = waiter
                    socket.send(json("method" to method, "id" to id, "params" to params).toString())
                }
                return withTimeout(30_000) { waiter.result.await() }
            } finally {
                requests.remove(id, waiter)
            }
        }

        fun notify(method: String) = socket.send(json("method" to method).toString())

        private fun receive(raw: String) {
            if (connection !== this) return
            val frame = parseRemoteJson(raw)
            val method = frame.text("method")
            val id = frame.get("id")?.takeIf { it.isJsonPrimitive }
            val params = frame.record("params")
            if (method == null) {
                val waiter = id?.asString?.let(requests::remove) ?: return
                val error = frame.record("error")
                if (error != null) {
                    waiter.result.completeExceptionally(RemoteProtocolException(
                        "Codex rejected the request (${error.long("code") ?: "unknown error"})",
                    ))
                } else {
                    val result = frame.record("result") ?: json()
                    try {
                        waiter.beforeResult(result)
                        waiter.result.complete(result)
                    } catch (failure: RuntimeException) {
                        waiter.result.completeExceptionally(failure)
                    }
                }
                return
            }
            if (id != null) {
                if (params != null) requestInteraction(id, method, params)
                return
            }
            if (params != null) notification(method, params)
        }

        private fun notification(method: String, params: JsonObject) {
            val thread = params.text("threadId") ?: return
            val turn = params.record("turn")?.text("id")
            when (method) {
                "turn/started" -> {
                    if (turn != null) turns[thread] = turn
                    emit(RemoteEvent.Status(thread, true))
                }
                "turn/completed" -> {
                    if (turn != null && !turns.remove(thread, turn) && turns.containsKey(thread)) return
                    interactions.entries.filter { it.value.thread == thread && it.value.turn == turn }.forEach { entry ->
                        closeInteraction(entry.key)
                    }
                    emit(RemoteEvent.Status(thread, false, params.record("turn")?.text("status")))
                }
                "item/started", "item/completed" -> {
                    val raw = params.record("item") ?: return
                    val item = decodeCodexItem(raw) ?: return
                    val key = thread to item.id
                    if (method == "item/completed") deltas.remove(key)
                    if (item.kind == RemoteItemKind.TOOL || item.kind == RemoteItemKind.DIFF) {
                        if (interactionDetails.size >= 512) interactionDetails.clear()
                        interactionDetails[key] = item
                    }
                    emit(RemoteEvent.Item(thread, item))
                }
                "item/agentMessage/delta" -> {
                    val id = params.text("itemId") ?: return
                    val delta = params.text("delta") ?: return
                    val builder = deltas.getOrPut(thread to id) { StringBuilder() }
                    builder.append(delta.take((MAX_ITEM_CHARS - builder.length).coerceAtLeast(0)))
                    emit(RemoteEvent.Item(thread, RemoteItem(id, RemoteItemKind.ASSISTANT, builder.toString())))
                }
                "turn/diff/updated" -> params.text("diff")?.let { diff ->
                    emit(RemoteEvent.Item(thread, RemoteItem("${params.text("turnId")}:diff", RemoteItemKind.DIFF,
                        diff.take(MAX_ITEM_CHARS))))
                }
                "serverRequest/resolved" -> params.get("requestId")?.let { closeInteraction(interactionKey(it)) }
            }
        }

        private fun requestInteraction(id: JsonElement, method: String, params: JsonObject) {
            val thread = params.text("threadId")
            if (method !in SUPPORTED_INTERACTIONS || !endpoint.answerInteractions || thread == null) return
            val key = interactionKey(id)
            val questions = params.items("questions").mapNotNull { raw ->
                val question = raw.obj() ?: return@mapNotNull null
                val questionId = question.text("id") ?: return@mapNotNull null
                val questionText = question.text("question") ?: return@mapNotNull null
                RemoteQuestion(questionId, questionText,
                    question.items("options").mapNotNull { it.obj()?.text("label") })
            }
            val item = params.text("itemId")?.let { interactionDetails[thread to it] }
            val title = when (method) {
                "item/commandExecution/requestApproval" -> "Codex command approval"
                "item/fileChange/requestApproval" -> "Codex file change approval"
                else -> "Codex question"
            }
            val details = listOfNotNull(params.text("reason"), params.text("cwd"), params.text("command"),
                params.text("grantRoot"), item?.text, params.record("networkApprovalContext")?.toString())
                .distinct().joinToString("\n")
            val canApprove = details.length < MAX_ITEM_CHARS && when (method) {
                "item/fileChange/requestApproval" -> item?.text?.isNotBlank() == true && params.text("grantRoot") == null
                "item/commandExecution/requestApproval" -> listOfNotNull(params.text("command"), item?.text)
                    .any(String::isNotBlank) && params.items("availableDecisions").let {
                    it.isEmpty() || it.any { decision -> decision.str() == "accept" }
                }
                else -> false
            }
            interactions[key] = CodexInteraction(thread, params.text("turnId"), id, method, canApprove,
                questions.map { it.id }.toSet())
            emit(RemoteEvent.Interaction(thread,
                RemoteInteraction(key, title, details.take(MAX_ITEM_CHARS), questions, canApprove)))

        }

        fun answer(id: String, reply: RemoteReply) {
            val request = interactions[id] ?: throw RemoteProtocolException("This interaction is no longer pending")
            val result = when (reply) {
                is RemoteReply.Approval -> {
                    require(request.method != "item/tool/requestUserInput") { "This interaction requires an answer" }
                    require(!reply.allow || request.canApprove) { "Detailed approval evidence is unavailable" }
                    json("decision" to if (reply.allow) "accept" else "decline")
                }
                is RemoteReply.Answers -> {
                    require(request.method == "item/tool/requestUserInput") { "This interaction requires approval" }
                    require(reply.values.keys == request.questionIds) { "Answer each question" }
                    val answers = JsonObject()
                    reply.values.forEach { (key, value) ->
                        answers.add(key, json("answers" to value.map(::JsonPrimitive).jsonArray()))
                    }
                    json("answers" to answers)
                }
            }
            synchronized(lifecycle) {
                if (connection !== this || !interactions.remove(id, request)) {
                    throw RemoteProtocolException("This interaction is no longer pending")
                }
                socket.send(json("id" to request.wireId, "result" to result).toString())
            }
            emit(RemoteEvent.InteractionClosed(request.thread, id))
        }

        private fun interactionKey(wireId: JsonElement): String = "$generation:$wireId"

        private fun closeInteraction(id: String) {
            interactions.remove(id)?.let { emit(RemoteEvent.InteractionClosed(it.thread, id)) }
        }

        private fun disconnected(message: String) {
            val wasReady = synchronized(lifecycle) {
                if (connection !== this) return
                connection = null
                ready.also { ready = false }
            }
            requests.values.forEach { it.result.completeExceptionally(RemoteProtocolException(message)) }
            requests.clear()
            interactions.clear()
            synchronized(lifecycle) {
                if (wasReady && !closed && connection == null) eventStream.tryEmit(RemoteEvent.Disconnected(message))
            }
        }

        fun dispose() {
            ready = false
            if (::socket.isInitialized) socket.close()
            requests.values.forEach { it.result.cancel() }
            requests.clear()
            interactions.clear()
        }
    }

    private data class RequestWaiter(
        val result: CompletableDeferred<JsonObject>,
        val beforeResult: (JsonObject) -> Unit,
    )

    private data class CodexInteraction(
        val thread: String,
        val turn: String?,
        val wireId: JsonElement,
        val method: String,
        val canApprove: Boolean,
        val questionIds: Set<String>,
    )

    private companion object {
        val SUPPORTED_INTERACTIONS = setOf(
            "item/commandExecution/requestApproval", "item/fileChange/requestApproval", "item/tool/requestUserInput",
        )
    }
}

internal const val MAX_ITEM_CHARS = 512 * 1024

internal fun decodeCodexThread(thread: JsonObject): RemoteSession {
    val id = thread.requiredText("id")
    val turns = thread.items("turns").mapNotNull { it.obj() }
    val items = turns.flatMap { turn -> turn.items("items").mapNotNull { it.obj()?.let(::decodeCodexItem) } }
    return RemoteSession(
        id = id,
        title = thread.text("name")?.takeIf(String::isNotBlank) ?: thread.text("preview")?.takeIf(String::isNotBlank) ?: id,
        directory = thread.text("cwd"),
        transcript = items,
        active = thread.record("status")?.text("type") == "active" || turns.any { it.text("status") == "inProgress" },
        pendingInteractions = thread.record("status")?.get("activeFlags")?.array()?.count {
            it.str() in setOf("waitingOnApproval", "waitingOnUserInput")
        },
    )
}

internal fun decodeCodexItem(item: JsonObject): RemoteItem? {
    val id = item.text("id") ?: return null
    val (kind, content) = when (item.text("type")) {
        "userMessage" -> RemoteItemKind.USER to item.items("content").mapNotNull { it.obj()?.text("text") }.joinToString("\n")
        "agentMessage" -> RemoteItemKind.ASSISTANT to item.text("text").orEmpty()
        "fileChange" -> RemoteItemKind.DIFF to item.items("changes").mapNotNull { raw ->
            raw.obj()?.let { listOfNotNull(it.text("path"), it.text("diff")).joinToString("\n") }
        }.joinToString("\n\n")
        "commandExecution" -> RemoteItemKind.TOOL to listOfNotNull(item.text("command"), item.text("aggregatedOutput"))
            .joinToString("\n")
        "mcpToolCall", "dynamicToolCall" -> RemoteItemKind.TOOL to item.text("tool").orEmpty()
        "plan" -> RemoteItemKind.STATUS to item.text("text").orEmpty()
        else -> return null
    }
    return RemoteItem(id, kind, content.take(MAX_ITEM_CHARS))
}
