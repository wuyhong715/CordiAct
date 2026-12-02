package com.cordiact.core.remote

import com.cordiact.core.composer.WorkbenchCommand

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class DshSessionBackend(
    private val endpoint: RemoteEndpoint,
    private val http: OkHttpClient,
) : SessionBackend {
    private val connectLock = Mutex()
    private val eventStream = MutableSharedFlow<RemoteEvent>(extraBufferCapacity = 256)
    override val events = eventStream.asSharedFlow()
    private val lifecycle = Any()
    @Volatile private var connection: Connection? = null
    @Volatile private var closed = false
    override val isConnected get() = connection?.isReady == true

    override suspend fun connect() {
        connectLock.withLock {
            check(!closed) { "Remote backend is closed" }
            if (connection?.isReady == true) return
            val base = endpoint.parse()
            val token = endpoint.token?.takeIf(String::isNotBlank)
                ?: throw RemoteProtocolException("A Harness launch token is required")
            val active = Connection(base)
            synchronized(lifecycle) {
                check(!closed) { "Remote backend is closed" }
                connection = active
            }
            try {
                active.start(token)
            } catch (failure: Throwable) {
                synchronized(lifecycle) { if (connection === active) connection = null }
                active.dispose()
                throw failure
            }
        }
    }

    override suspend fun list(): List<RemoteSession> {
        connect()
        val active = requireConnection()
        return active.call("session/list", json("_request" to json())).items("items").mapNotNull { row ->
            val item = row.obj() ?: return@mapNotNull null
            val id = item.text("sessionId") ?: return@mapNotNull null
            RemoteSession(id, projectionTitle(item) ?: id, item.text("cwd"), active = item.flag("running") == true)
        }.also { sessions -> sessions.forEach { active.summaries[it.id] = it } }
    }

    override suspend fun create(directory: String?): RemoteSession {
        connect()
        val active = requireConnection()
        val result = active.call("session/create", requestArgs(json("cwd" to directory?.takeIf(String::isNotBlank))))
        return active.open(result.requiredText("sessionId"))
    }

    override suspend fun open(sessionId: String): RemoteSession {
        connect()
        return requireConnection().open(sessionId)
    }

    override suspend fun inspect(sessionId: String): RemoteSession {
        require(!endpoint.answerInteractions) { "只读查询须使用观察连接" }
        return open(sessionId)
    }

    override suspend fun commands(sessionId: String): Set<WorkbenchCommand> = buildSet {
        val client = requireConnection()
        client.requireSession(sessionId)
        val names = optionalRemoteRequest { client.commandNames(sessionId) }.orEmpty()
        if ("plan" in names) add(WorkbenchCommand.PLAN)
        if ("compact" in names) add(WorkbenchCommand.COMPACT)
        if (!optionalRemoteRequest { models(sessionId) }.isNullOrEmpty()) add(WorkbenchCommand.MODEL)
        if (optionalRemoteRequest { client.changesSummary(sessionId) } != null) add(WorkbenchCommand.DIFF)
    }

    override suspend fun diff(sessionId: String): String? = requireConnection().readDiff(sessionId)

    override suspend fun models(sessionId: String): List<RemoteModel> =
        requireConnection().call("session/modelCatalog", json()).items("groups").flatMap { value ->
            val group = value.obj() ?: return@flatMap emptyList()
            val provider = group.text("id") ?: return@flatMap emptyList()
            group.items("models").mapNotNull { field ->
                val model = field.obj() ?: return@mapNotNull null
                val id = model.text("id") ?: return@mapNotNull null
                RemoteModel("$provider/$id", model.text("name") ?: "$provider/$id")
            }
        }

    override suspend fun execute(sessionId: String, command: WorkbenchCommand, argument: String) {
        val client = requireConnection()
        client.requireSession(sessionId)
        when (command) {
            WorkbenchCommand.MODEL -> {
                require(models(sessionId).any { it.id == argument }) { "请选择宿主提供的模型" }
                client.call("session/selectModel", requestArgs(json("sessionId" to sessionId,
                    "provider" to argument.substringBefore('/'), "model" to argument.substringAfter('/'))))
            }
            WorkbenchCommand.PLAN, WorkbenchCommand.COMPACT -> {
                require(command.verb in client.commandNames(sessionId)) { "此宿主未注册该指令" }
                val line = if (argument == "off") command.invocation + " off" else command.invocation
                val result = client.call("commands/execute", json("agentId" to sessionId, "line" to line,
                    "submittedAttachments" to com.google.gson.JsonArray()))
                val value = result.record("result") ?: result
                if (value.text("kind") == "error") throw RemoteProtocolException(value.text("text") ?: "Harness 指令执行失败")
                value.text("text")?.let {
                    eventStream.tryEmit(RemoteEvent.Item(sessionId, RemoteItem(UUID.randomUUID().toString(), RemoteItemKind.STATUS, it)))
                }
            }
            else -> super.execute(sessionId, command, argument)
        }
    }

    private suspend fun <T> optionalRemoteRequest(call: suspend () -> T): T? = try {
        call()
    } catch (_: RemoteProtocolException) {
        null
    }

    override suspend fun send(sessionId: String, text: String) {
        require(text.isNotBlank()) { "Remote message is empty" }
        val active = requireConnection()
        active.requireSession(sessionId)
        active.call("session/prompt", requestArgs(json(
            "requestId" to UUID.randomUUID().toString(),
            "sessionId" to sessionId,
            "mode" to "queue",
            "content" to listOf(json("type" to "text", "text" to text)).jsonArray(),
        )))
    }

    override suspend fun interrupt(sessionId: String) {
        val active = requireConnection()
        active.requireSession(sessionId)
        active.call("session/cancel", requestArgs(json("sessionId" to sessionId)))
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

    private fun requireConnection(): Connection = connection?.takeIf { it.isReady }
        ?: throw RemoteProtocolException("Reconnect and open the remote session")

    private inner class Connection(private val base: HttpUrl) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val generation = UUID.randomUUID().toString()
        private lateinit var socket: RemoteSocket
        private lateinit var credential: Cookie
        private val eventConnection = Mutex()
        private val eventIdentity = CompletableDeferred<String?>()
        private var eventStreamId: String? = null
        @Volatile private var socketReady = false
        val isReady get() = socketReady && connection === this
        private val streams = ConcurrentHashMap<String, Stream>()
        private val httpCalls = ConcurrentHashMap.newKeySet<Call>()
        private val interests = ConcurrentHashMap<String, Follow>()
        private val pending = ConcurrentHashMap<String, Interaction>()
        val summaries = ConcurrentHashMap<String, RemoteSession>()

        suspend fun start(token: String) {
            val request = Request.Builder().url(route("connect").newBuilder()
                .addQueryParameter("token", token)
                .addQueryParameter("interactions", if (endpoint.answerInteractions) "answer" else "none")
                .build()).build()
            val response = execute(request, MAX_RPC_BYTES)
            if (response.code == 401 || response.code == 403) {
                throw RemoteAuthenticationException("Harness authentication failed (HTTP ${response.code})")
            }
            require(response.code == 302) { "Harness authentication failed (HTTP ${response.code})" }
            credential = response.cookies.mapNotNull { Cookie.parse(request.url, it) }
                .singleOrNull { it.name.startsWith("dsh-auth-") && it.matches(route("api/remote.mux")) }
                ?: throw RemoteProtocolException("Harness did not issue an API session credential")
            val upgrade = request("api/remote.mux").build()
            synchronized(lifecycle) {
                check(connection === this && !closed) { "Remote backend is closed" }
                socket = RemoteSocket(http, upgrade, ::receive, ::disconnected)
            }
            withTimeout(TIMEOUT_MS) { socket.awaitOpen() }
            synchronized(lifecycle) {
                check(connection === this && !closed) { "Remote backend is closed" }
                socketReady = true
            }
        }

        private suspend fun ensureEvents() {
            if (!endpoint.answerInteractions) return
            eventConnection.withLock {
                if (eventStreamId == null) {
                    eventStreamId = stream("\$events", json(), ::remoteEvent) { message ->
                        eventIdentity.complete(null)
                        pending.keys.forEach(::closeInteraction)
                        interests.keys.forEach { publishInteractionFailure(it, message) }
                    }
                }
                withTimeoutOrNull(TIMEOUT_MS) { eventIdentity.await() }
            }
        }

        private fun publishInteractionFailure(sessionId: String, message: String) {
            emit(RemoteEvent.Item(sessionId, RemoteItem("interaction-status", RemoteItemKind.STATUS, message)))
        }

        suspend fun call(method: String, args: JsonObject): JsonObject = callValue(method, args).obj() ?: json()

        suspend fun callValue(method: String, args: JsonObject): com.google.gson.JsonElement {
            if (connection !== this) throw RemoteProtocolException("Harness connection changed")
            val id = UUID.randomUUID().toString()
            val payload = json(
                "type" to "client-request", "rpcId" to id, "method" to method,
                "payload" to json("args" to args),
            )
            val response = execute(request("api/$method").post(payload.toString().toRequestBody(JSON_TYPE)).build(),
                MAX_RPC_BYTES)
            if (response.code == 401 || response.code == 403) {
                throw RemoteAuthenticationException("Harness credential was rejected (HTTP ${response.code})")
            }
            val result = parseDshRpcValue(response, id)
            if (connection !== this) throw RemoteProtocolException("Harness connection changed during the request")
            return result
        }

        suspend fun open(sessionId: String): RemoteSession {
            require(sessionId.isNotBlank()) { "Missing remote session ID" }
            val follow = Follow(sessionId)
            val existing = interests.putIfAbsent(sessionId, follow)
            if (existing != null) {
                withTimeout(TIMEOUT_MS) { existing.opening.await() }
                ensureEvents()
                return existing.currentSnapshot()
            }
            try {
                follow.streamId = stream("session/follow", requestArgs(json(
                    "address" to json("kind" to "session", "sessionId" to sessionId),
                    "activate" to endpoint.answerInteractions,
                    "assistantStream" to true,
                    "maxMessages" to 100,
                )), follow::receive, follow::failed)
                // Return the opening baseline. Events can arrive immediately after the
                // snapshot, and must be delivered through the event flow instead of
                // changing the value returned by this cold open operation.
                val baseline = withTimeout(TIMEOUT_MS) { follow.opening.await() }
                ensureEvents()
                return baseline
            } catch (failure: Throwable) {
                interests.remove(sessionId, follow)
                follow.streamId?.let(::cancelStream)
                throw failure
            }
        }

        suspend fun commandNames(sessionId: String): List<String> =
            callValue("commands/list", json("agentId" to sessionId)).array().mapNotNull { it.obj()?.text("name") }

        fun requireSession(sessionId: String) {
            require(interests[sessionId]?.opening?.isCompleted == true) { "Open the remote session first" }
        }

        suspend fun changesSummary(sessionId: String): JsonObject? {
            val coordinate = interests[sessionId]?.latestChange ?: return null
            return changeRequest("api/changes.summary", sessionId, coordinate)?.apply { addProperty("seq", coordinate) }
        }

        suspend fun readDiff(sessionId: String): String? {
            val summary = changesSummary(sessionId) ?: return null
            val sequence = requireNotNull(summary.long("seq"))
            val files = summary.items("files")
            val text = StringBuilder().appendLine("DeepSeek Harness · 第 ${summary.long("turn")} 回合 · ${summary.text("cwd").orEmpty()}")
            for ((index, entry) in files.take(20).withIndex()) {
                val file = entry.obj() ?: continue
                text.appendLine(file.text("display") ?: file.text("path").orEmpty())
                val diff = changeRequest("api/changes.diff", sessionId, sequence, index)
                when (diff?.text("kind")) {
                    "text" -> for (entryHunk in diff.items("hunks")) {
                        val hunk = entryHunk.obj() ?: continue
                        text.appendLine("@@ -${hunk.long("oldStart")},${hunk.long("oldLines")} +${hunk.long("newStart")},${hunk.long("newLines")} @@")
                        hunk.items("lines").mapNotNull { it.str() }.forEach { text.appendLine(it) }
                    }
                    "binary" -> text.appendLine("二进制文件")
                    "oversized" -> text.appendLine("文件超过宿主比较上限")
                    else -> text.appendLine("宿主比较已不可用")
                }
                if (text.length >= MAX_ITEM_CHARS) break
            }
            val total = summary.long("total") ?: files.size.toLong()
            if (total > 20 || text.length >= MAX_ITEM_CHARS) {
                return text.take(MAX_ITEM_CHARS - 40).toString() + "\n宿主报告 $total 个改动文件，当前显示部分内容。"
            }
            return text.toString()
        }

        private suspend fun changeRequest(path: String, sessionId: String, sequence: Long, index: Int? = null): JsonObject? {
            val target = route(path).newBuilder()
                .addQueryParameter("sessionId", sessionId)
                .addQueryParameter("seq", sequence.toString())
                .apply { if (index != null) addQueryParameter("index", index.toString()) }
                .build()
            val response = execute(request(path).url(target).build(), 2L * 1024 * 1024)
            return if (response.code == 200) parseRemoteJson(response.body) else null
        }

        private fun route(path: String): HttpUrl =
            base.newBuilder().encodedPath(base.encodedPath.trimEnd('/') + "/" + path).build()

        private fun request(path: String): Request.Builder {
            val url = route(path)
            check(credential.matches(url)) { "Harness credential does not cover this endpoint" }
            return Request.Builder().url(url).header("Cookie", "${credential.name}=${credential.value}")
        }

        private fun stream(
            method: String,
            args: JsonObject,
            receive: (JsonObject) -> Unit,
            failed: (String) -> Unit,
        ): String {
            val id = UUID.randomUUID().toString()
            streams[id] = Stream(receive, failed)
            try {
                socket.send(json("type" to "open", "streamId" to id, "endpoint" to method,
                    "payload" to json("args" to args)).toString())
                socket.send(json("type" to "end", "streamId" to id).toString())
            } catch (failure: Throwable) {
                streams.remove(id)
                throw failure
            }
            return id
        }

        private fun cancelStream(id: String) {
            if (streams.remove(id) != null) {
                runCatching { socket.send(json("type" to "cancel", "streamId" to id).toString()) }
            }
        }

        private fun receive(raw: String) {
            if (connection !== this) return
            val frame = parseRemoteJson(raw)
            val id = frame.requiredText("streamId")
            when (frame.text("type")) {
                "item" -> frame.record("value")?.let { streams[id]?.receive?.invoke(it) }
                "error" -> {
                    val code = frame.record("error")?.text("code") ?: "unknown"
                    streams.remove(id)?.failed?.invoke("Harness stream rejected ($code)")
                }
                "end" -> streams.remove(id)?.failed?.invoke("Harness stream ended")
                else -> throw RemoteProtocolException("Unknown Harness mux frame")
            }
        }

        private fun emit(event: RemoteEvent) {
            if (connection === this && !eventStream.tryEmit(event)) {
                throw RemoteProtocolException("Remote event queue overflow")
            }
        }

        private fun remoteEvent(frame: JsonObject) {
            when (frame.text("type")) {
                "ready" -> eventIdentity.complete(frame.requiredText("clientId"))
                "emit" -> {
                    val id = frame.items("args").firstOrNull().str() ?: return
                    if (id in interests.keys && frame.text("event") == "api-session/error") {
                        emit(RemoteEvent.Item(id, RemoteItem("agent-error", RemoteItemKind.STATUS,
                            "Harness agent reported an error")))
                    }
                }
                "waterfall" -> interaction(frame)
                "cancel" -> closeInteraction(interactionKey(frame.requiredText("eventId")))
            }
        }

        private fun interaction(frame: JsonObject) {
            val eventId = frame.requiredText("eventId")
            val id = interactionKey(eventId)
            val session = frame.requiredText("agentId")
            val event = frame.requiredText("event")
            val req = frame.record("request") ?: throw RemoteProtocolException("Missing Harness interaction")
            if (!endpoint.answerInteractions || !interests.containsKey(session) || event !in INTERACTIVE_EVENTS) {
                scope.launch {
                    try {
                        result(eventId, json("kind" to "next"))
                    } catch (_: Exception) {
                        disconnected("Harness could not delegate an interaction")
                    }
                }
                return
            }
            val isQuestion = event == "user-questions/request"
            val toolDetails = req.text("callId")?.let { interests[session]?.toolDetails?.get(it) }
            val details = listOfNotNull(req.text("reason"), req.text("toolName"), toolDetails)
                .distinct().joinToString("\n")
            val canApprove = !isQuestion && toolDetails?.isNotBlank() == true && details.length < MAX_ITEM_CHARS
            val rawQuestions = req.items("questions").mapNotNull { it.obj() }
            val questions = rawQuestions.mapNotNull { question ->
                val questionId = question.text("id") ?: return@mapNotNull null
                val questionText = question.text("question") ?: return@mapNotNull null
                RemoteQuestion(questionId, questionText,
                    question.items("options").mapNotNull { it.obj()?.text("label") })
            }
            val interaction = Interaction(eventId, session, isQuestion, questions, canApprove)
            pending[id] = interaction
            val card = RemoteInteraction(id, if (isQuestion) "Harness question" else "Harness approval",
                details.take(MAX_ITEM_CHARS), questions, canApprove)
            val wait = req.record("wait")
            val claimCall = wait?.text("callId")
            if (isQuestion && wait?.flag("timed") == true && claimCall != null) {
                interaction.claimStream = stream("userQuestions/attachWait", json("agentId" to session, "callId" to claimCall),
                    { emit(RemoteEvent.Interaction(session, card)) }, { closeInteraction(id) })
            } else {
                emit(RemoteEvent.Interaction(session, card))
            }
        }

        suspend fun answer(id: String, reply: RemoteReply) {
            val interaction = pending[id] ?: throw RemoteProtocolException("This interaction is no longer pending")
            val value = when (reply) {
                is RemoteReply.Approval -> {
                    require(!interaction.question) { "This interaction requires an answer" }
                    require(!reply.allow || interaction.canApprove) { "Detailed approval evidence is unavailable" }
                    JsonPrimitive(if (reply.allow) "allowed-once" else "rejected")
                }
                is RemoteReply.Answers -> {
                    require(interaction.question) { "This interaction requires approval" }
                    require(reply.values.keys == interaction.questions.map { it.id }.toSet()) { "Answer each question" }
                    val answers = interaction.questions.map { question ->
                        val provided = reply.values.getValue(question.id)
                        val selected = provided.filter { it in question.options }
                        json("id" to question.id, "selected" to selected.map(::JsonPrimitive).jsonArray(),
                            "custom" to (provided - selected.toSet()).joinToString(", ").takeIf(String::isNotBlank))
                    }
                    json("answers" to answers.jsonArray())
                }
            }
            if (!pending.remove(id, interaction)) throw RemoteProtocolException("This interaction is no longer pending")
            try {
                result(interaction.eventId, json("kind" to "result", "value" to value))
            } finally {
                interaction.claimStream?.let(::cancelStream)
                emit(RemoteEvent.InteractionClosed(interaction.session, id))
            }
        }

        private suspend fun result(id: String, outcome: JsonObject) {
            val client = requireNotNull(eventIdentity.await()) { "Harness interaction stream is unavailable" }
            call("\$events/result", json("clientId" to client, "eventId" to id, "outcome" to outcome))
        }

        private fun interactionKey(eventId: String): String = "$generation:$eventId"

        private fun closeInteraction(id: String) {
            pending.remove(id)?.let {
                it.claimStream?.let(::cancelStream)
                emit(RemoteEvent.InteractionClosed(it.session, id))
            }
        }

        private fun disconnected(message: String) {
            val wasReady = synchronized(lifecycle) {
                if (connection !== this) return
                connection = null
                socketReady.also { socketReady = false }
            }
            eventIdentity.completeExceptionally(RemoteProtocolException(message))
            interests.values.forEach { it.opening.completeExceptionally(RemoteProtocolException(message)) }
            dispose()
            synchronized(lifecycle) {
                if (wasReady && !closed && connection == null) eventStream.tryEmit(RemoteEvent.Disconnected(message))
            }
        }

        fun dispose() {
            socketReady = false
            scope.cancel()
            httpCalls.forEach(Call::cancel)
            if (::socket.isInitialized) socket.close()
            pending.clear()
            streams.clear()
            interests.values.forEach { it.opening.cancel() }
            interests.clear()
            eventIdentity.cancel()
        }

        private suspend fun execute(request: Request, limit: Long): HttpResult =
            withTimeout(TIMEOUT_MS) {
                suspendCancellableCoroutine { continuation ->
                    val call = http.newCall(request)
                    synchronized(lifecycle) {
                        if (connection !== this@Connection) {
                            continuation.resumeWithException(RemoteProtocolException("Harness connection changed"))
                            return@suspendCancellableCoroutine
                        }
                        httpCalls.add(call)
                    }
                    continuation.invokeOnCancellation { call.cancel() }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            httpCalls.remove(call)
                            continuation.resumeWithException(RemoteProtocolException("Harness HTTP request failed"))
                        }

                        override fun onResponse(call: Call, response: Response) {
                            try {
                                val result = response.use {
                                    val source = it.body.source()
                                    if (source.request(limit + 1)) {
                                        throw RemoteProtocolException("Harness response exceeds the client limit")
                                    }
                                    HttpResult(it.code, it.headers.values("Set-Cookie"), source.readUtf8())
                                }
                                continuation.resume(result)
                            } catch (_: IOException) {
                                continuation.resumeWithException(RemoteProtocolException("Harness response was interrupted"))
                            } catch (failure: RuntimeException) {
                                continuation.resumeWithException(failure)
                            } finally {
                                httpCalls.remove(call)
                            }
                        }
                    })
                }
            }

        private inner class Follow(private val id: String) {
            val opening = CompletableDeferred<RemoteSession>()
            var streamId: String? = null
            val toolDetails = ConcurrentHashMap<String, String>()
            private var cursor = -1L
            private val history = LinkedHashMap<String, RemoteItem>()
            private lateinit var initial: RemoteSession
            @Volatile var latestChange: Long? = null
                private set
            private var running = false
            private var attempt: String? = null
            private var assistantText = StringBuilder()
            private var streamRevision = 0L

            @Synchronized
            fun currentSnapshot(): RemoteSession =
                initial.copy(transcript = history.values.toList(), active = running)

            @Synchronized
            fun receive(frame: JsonObject) {
                when (frame.text("type")) {
                    "snapshot" -> snapshot(frame)
                    "event" -> {
                        val event = frame.record("event") ?: throw RemoteProtocolException("Missing Harness event")
                        val next = event.long("seq") ?: throw RemoteProtocolException("Missing Harness sequence")
                        if (next <= cursor) return
                        if (next != cursor + 1) {
                            failed("Harness event history has a gap. Reopen this session.")
                            return
                        }
                        cursor = next
                        durable(event)
                    }
                    "assistant-stream" -> frame.record("frame")?.let(::assistant)
                }
            }

            private fun snapshot(frame: JsonObject) {
                check(!opening.isCompleted) { "Unexpected repeated Harness snapshot" }
                cursor = frame.long("cursor") ?: throw RemoteProtocolException("Missing Harness cursor")
                val header = frame.record("header") ?: throw RemoteProtocolException("Missing Harness session header")
                require(header.text("id") == id) { "Harness session ID changed in the opening snapshot" }
                val summary = summaries[id]
                val history = frame.items("records").mapNotNull { it.obj()?.record("event") }
                latestChange = history.lastOrNull { it.text("type") == "workspace/changes" }?.long("seq")
                history.forEach(::rememberTool)
                val lastTurn = history.lastOrNull { it.text("type") in TURN_EVENTS }?.text("type")
                history.mapNotNull(::decodeDshItem).forEach { item -> this.history[item.id] = item }
                val stream = frame.record("assistantStream")
                streamRevision = stream?.long("revision") ?: 0L
                stream?.record("activeAttempt")?.let { current ->
                    attempt = current.text("attemptId")
                    val blocks = current.items("stream").mapNotNull { it.obj() }
                    blocks.forEach { block ->
                        when (block.text("type")) {
                            "text-chunks" -> block.items("texts").mapNotNull { it.str() }.forEach(::appendAssistant)
                            "chunk" -> block.record("chunk")?.takeIf { it.text("type") == "text-delta" }
                                ?.text("text")?.let(::appendAssistant)
                        }
                    }
                    draft()?.let { item -> this.history[item.id] = item }
                }
                running = lastTurn == "turn/start" || lastTurn == null && summary?.active == true
                initial = RemoteSession(id, projectionTitle(frame) ?: summary?.title ?: id,
                    header.text("cwd") ?: summary?.directory)
                val snapshot = currentSnapshot()
                emit(RemoteEvent.Snapshot(snapshot))
                opening.complete(snapshot)
            }

            private fun durable(event: JsonObject) {
                rememberTool(event)
                decodeDshItem(event)?.let(::publishItem)
                when (event.text("type")) {
                    "workspace/changes" -> latestChange = event.long("seq")
                    "turn/start" -> {
                        running = true
                        emit(RemoteEvent.Status(id, true))
                    }
                    "turn/end" -> {
                        running = false
                        emit(RemoteEvent.Status(id, false, event.record("data")?.record("reason")?.text("kind")))
                    }
                }
            }

            private fun publishItem(item: RemoteItem) {
                history[item.id] = item
                emit(RemoteEvent.Item(id, item))
            }

            private fun rememberTool(event: JsonObject) {
                if (event.text("type") != "tool/call") return
                val data = event.record("data") ?: return
                val call = data.text("callId") ?: return
                if (toolDetails.size >= 512) toolDetails.clear()
                toolDetails[call] = listOfNotNull(data.text("name"), data.text("arguments")).joinToString("\n")
                    .take(MAX_ITEM_CHARS)
            }

            private fun assistant(frame: JsonObject) {
                val revision = frame.long("revision") ?: return
                if (revision <= streamRevision) return
                if (revision != streamRevision + 1) {
                    failed("Harness assistant stream has a gap. Reopen this session.")
                    return
                }
                streamRevision = revision
                val nextAttempt = frame.text("attemptId")
                when (frame.text("type")) {
                    "start" -> {
                        clearDraft()
                        attempt = nextAttempt
                    }
                    "chunk" -> {
                        if (nextAttempt != attempt) return
                        val chunk = frame.record("chunk") ?: return
                        if (chunk.text("type") != "text-delta") return
                        chunk.text("text")?.let(::appendAssistant)
                        draft()?.let(::publishItem)
                    }
                    "end" -> if (nextAttempt == attempt) clearDraft()
                }
            }

            private fun appendAssistant(text: String) {
                assistantText.append(text.take((MAX_ITEM_CHARS - assistantText.length).coerceAtLeast(0)))
            }

            private fun draft(): RemoteItem? = attempt?.takeIf { assistantText.isNotEmpty() }?.let {
                RemoteItem("draft:$it", RemoteItemKind.ASSISTANT, assistantText.toString())
            }

            private fun clearDraft() {
                draft()?.let {
                    history.remove(it.id)
                    emit(RemoteEvent.ItemRemoved(id, it.id))
                }
                attempt = null
                assistantText = StringBuilder()
            }

            fun failed(message: String) {
                interests.remove(id, this)
                streamId?.let(::cancelStream)
                opening.completeExceptionally(RemoteProtocolException(message))
                pending.entries.filter { it.value.session == id }.forEach { closeInteraction(it.key) }
                emit(RemoteEvent.Status(id, false, message))
            }
        }
    }

    private data class Interaction(
        val eventId: String,
        val session: String,
        val question: Boolean,
        val questions: List<RemoteQuestion>,
        val canApprove: Boolean,
        @Volatile var claimStream: String? = null,
    )
    private data class Stream(val receive: (JsonObject) -> Unit, val failed: (String) -> Unit)

    private companion object {
        const val TIMEOUT_MS = 20_000L
        const val MAX_RPC_BYTES = 8L * 1024 * 1024
        val INTERACTIVE_EVENTS = setOf("approval/request", "user-questions/request")
        val TURN_EVENTS = setOf("turn/start", "turn/end")
        val JSON_TYPE = "application/json".toMediaType()
    }
}

internal data class HttpResult(val code: Int, val cookies: List<String>, val body: String)

internal fun parseDshRpc(response: HttpResult, id: String): JsonObject = parseDshRpcValue(response, id).obj() ?: json()

private fun parseDshRpcValue(response: HttpResult, id: String): com.google.gson.JsonElement {
    if (response.code !in 200..299) throw RemoteProtocolException("Harness request failed (HTTP ${response.code})")
    val raw = parseRemoteJson(response.body)
    require(raw.text("type") == "server-response" && raw.text("rpcId") == id) {
        "Unexpected Harness response identity"
    }
    val result = raw.record("result") ?: throw RemoteProtocolException("Missing Harness result")
    if (result.flag("ok") != true) {
        val error = result.record("error")
        throw RemoteProtocolException("Harness rejected the request (${error?.text("code") ?: "unknown"}: ${error?.text("message") ?: "no message"})")
    }
    return result.get("value") ?: json()
}

internal fun requestArgs(req: JsonObject): JsonObject = json("request" to req)

internal fun projectionTitle(value: JsonObject): String? =
    value.record("projections")?.record("values")?.text("title")

internal fun decodeDshItem(event: JsonObject): RemoteItem? {
    val data = event.record("data") ?: return null
    val kind = when (event.text("type")) {
        "user/message" -> RemoteItemKind.USER
        "assistant/message" -> RemoteItemKind.ASSISTANT
        "tool/result", "tool/call" -> RemoteItemKind.TOOL
        else -> return null
    }
    if (event.text("type") == "tool/call") {
        val call = data.text("callId") ?: return null
        return RemoteItem("tool:$call", kind, listOfNotNull(data.text("name"), data.text("arguments"))
            .joinToString("\n").take(MAX_ITEM_CHARS))
    }
    val message = if (kind == RemoteItemKind.USER) data else data.record("message") ?: return null
    val blocks: List<JsonElement> = message.items("content")
    val text = blocks.mapNotNull { it.obj()?.text("text") }.joinToString("\n")
    val id = message.text("id") ?: return null
    return RemoteItem(id, kind, text.take(MAX_ITEM_CHARS))
}
