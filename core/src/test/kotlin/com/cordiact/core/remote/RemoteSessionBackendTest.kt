package com.cordiact.core.remote

import com.cordiact.core.composer.WorkbenchCommand
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RemoteSessionBackendTest {
    @Test
    fun codexResumesStreamsAndResolvesCurrentApprovalAfterReconnect() = runBlocking {
        loopbackServer { server ->
            val first = CodexFixture()
            val second = CodexFixture().apply { replayOnOpen = true }
            server.enqueue(socketResponse(first))
            server.enqueue(socketResponse(second))
            openRemoteBackend(endpoint(server, RemoteBackendKind.CODEX, "secret")).use { backend ->
                val queue = Channel<RemoteEvent>(Channel.UNLIMITED)
                val collector = launch(start = CoroutineStart.UNDISPATCHED) { backend.events.collect { queue.send(it) } }
                try {
                    backend.connect()
                    assertEquals("Bearer secret", assertNotNull(server.takeRequest(2, TimeUnit.SECONDS)).headers["Authorization"])
                    assertEquals("thread-1", backend.list().single().id)
                    val session = backend.open("thread-1")
                    assertEquals("Prior message", session.transcript.single().text)
                    assertEquals(session.id, backend.inspect(session.id).id)
                    assertTrue(WorkbenchCommand.PLAN in backend.commands(session.id))
                    backend.execute(session.id, WorkbenchCommand.PLAN, "on")
                    assertEquals("plan", first.commands.receive().second.record("collaborationMode")?.text("mode"))
                    backend.execute(session.id, WorkbenchCommand.COMPACT, "")
                    assertEquals("thread/compact/start", first.commands.receive().first)
                    backend.execute(session.id, WorkbenchCommand.REVIEW, "")
                    assertEquals("uncommittedChanges", first.commands.receive().second.record("target")?.text("type"))
                    backend.send(session.id, "Update the tests")
                    val streamed = queue.next<RemoteEvent.Item>()
                    assertEquals("Checking", streamed.item.text)
                    val approval = queue.next<RemoteEvent.Interaction>()
                    assertTrue(approval.interaction.canApprove)
                    assertTrue("npm test" in approval.interaction.details)
                    first.remote.close(1000, "disconnected")
                    queue.next<RemoteEvent.Disconnected>()

                    assertFailsWith<RemoteProtocolException> {
                        backend.answer(approval.interaction.id, RemoteReply.Approval(true))
                    }
                    backend.connect()
                    backend.open(session.id)
                    val replay = queue.next<RemoteEvent.Interaction>()
                    assertFailsWith<RemoteProtocolException> {
                        backend.answer(approval.interaction.id, RemoteReply.Approval(true))
                    }
                    backend.answer(replay.interaction.id, RemoteReply.Approval(false))
                    assertEquals("decline", withTimeout(2_000) { second.decision.receive() })
                    backend.interrupt(session.id)
                    assertEquals("turn-1", withTimeout(2_000) { second.interrupted.receive() })
                    assertFailsWith<RemoteProtocolException> {
                        backend.answer(replay.interaction.id, RemoteReply.Approval(true))
                    }
                } finally {
                    collector.cancelAndJoin()
                }
            }
        }
    }

    @Test
    fun codexForkUsesTheCurrentThreadAndReturnsTheChildSnapshot() = runBlocking {
        loopbackServer { server ->
            val fixture = CodexFixture()
            server.enqueue(socketResponse(fixture))
            openRemoteBackend(endpoint(server, RemoteBackendKind.CODEX, "secret")).use { backend ->
                backend.connect()
                backend.open("thread-1")
                val fork = backend.fork("thread-1")
                assertEquals("thread-2", fork.id)
                assertEquals("Fork of Fixture", fork.title)
                assertEquals("thread-1", fixture.forkRequest.receive())
            }
        }
    }

    @Test
    fun harnessUsesAuthenticatedMuxAndNativeRpcEnvelopes() = runBlocking {
        loopbackServer { server ->
            val fixture = DshFixture()
            server.enqueue(socketResponse(fixture))
            val calls = Channel<Pair<String, JsonObject>>(Channel.UNLIMITED)
            val http = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                if (path == "/api/remote.mux") return@addInterceptor chain.proceed(request)
                val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                if (path == "/connect") {
                    assertEquals("secret", request.url.queryParameter("token"))
                    assertEquals("answer", request.url.queryParameter("interactions"))
                    return@addInterceptor response.code(302).message("Found")
                        .header("Set-Cookie", "dsh-auth-fixture=fixture; Path=/; HttpOnly")
                        .body("".toResponseBody()).build()
                }
                assertEquals("dsh-auth-fixture=fixture", request.header("Cookie"))
                val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
                val frame = parseRemoteJson(body)
                val method = frame.requiredText("method")
                assertEquals("/api/$method", path)
                assertEquals("client-request", frame.text("type"))
                val args = assertNotNull(frame.record("payload")?.record("args"))
                if (method == "session/list") assertEquals(json("_request" to json()), args)
                calls.trySend(method to args)
                val value = when (method) {
                    "session/list" -> json("items" to listOf(json(
                        "sessionId" to "session-1",
                        "projections" to json("values" to json("title" to "Existing session")),
                    )).jsonArray())
                    "session/create" -> json("sessionId" to "session-1")
                    "session/modelCatalog" -> json("groups" to listOf(json("id" to "provider",
                        "models" to listOf(json("id" to "model")).jsonArray())).jsonArray())
                    "session/selectModel", "commands/execute" -> json()
                    "commands/list" -> listOf(json("name" to "plan"), json("name" to "compact")).jsonArray()
                    "session/prompt", "session/cancel", "\$events/result" -> json("accepted" to true)
                    else -> error("Unexpected RPC: $method")
                }
                response.code(200).message("OK").body(json(
                    "type" to "server-response", "rpcId" to frame.requiredText("rpcId"),
                    "result" to json("ok" to true, "value" to value),
                ).toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            openRemoteBackend(endpoint(server, RemoteBackendKind.DEEPSEEK_HARNESS, "secret"), http).use { backend ->
                val queue = Channel<RemoteEvent>(Channel.UNLIMITED)
                val collector = launch(start = CoroutineStart.UNDISPATCHED) { backend.events.collect { queue.send(it) } }
                try {
                    backend.connect()
                    assertEquals("dsh-auth-fixture=fixture",
                        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS)).headers["Cookie"])
                    assertEquals("Existing session", backend.list().single().title)
                    assertEquals("session/list", calls.receive().first)
                    val session = backend.open("session-1")
                    assertEquals("Prior message", session.transcript.single().text)
                    assertEquals(setOf(WorkbenchCommand.PLAN, WorkbenchCommand.COMPACT, WorkbenchCommand.MODEL), backend.commands(session.id))
                    assertEquals("session-1", calls.receive().second.text("agentId"))
                    assertEquals("session/modelCatalog", calls.receive().first)
                    backend.execute(session.id, WorkbenchCommand.COMPACT, "")
                    assertEquals("commands/list", calls.receive().first)
                    assertEquals("/compact", calls.receive().second.text("line"))
                    backend.execute(session.id, WorkbenchCommand.MODEL, "provider/model")
                    assertEquals("session/modelCatalog", calls.receive().first)
                    assertEquals("model", calls.receive().second.record("request")?.text("model"))
                    backend.send(session.id, "Update tests")
                    val (method, args) = calls.receive()
                    assertEquals("session/prompt", method)
                    val send = assertNotNull(args.record("request"))
                    assertEquals("queue", send.text("mode"))
                    assertNotNull(send.text("requestId"))
                    assertEquals("Update tests", send.items("content").single().obj()?.text("text"))

                    fixture.requestApproval()
                    val card = queue.next<RemoteEvent.Interaction>()
                    assertTrue(card.interaction.canApprove)
                    backend.answer(card.interaction.id, RemoteReply.Approval(true))
                    val (answer, outcome) = calls.receive()
                    assertEquals("\$events/result", answer)
                    assertEquals("allowed-once", outcome.record("outcome")?.text("value"))
                    backend.interrupt(session.id)
                    assertEquals("session/cancel", calls.receive().first)
                    assertFailsWith<RemoteProtocolException> {
                        backend.answer(card.interaction.id, RemoteReply.Approval(true))
                    }
                } finally {
                    collector.cancelAndJoin()
                }
            }
        }
    }

    @Test
    fun rejectsInsecureOrCredentialBearingEndpoints() {
        for (url in listOf("ws://example.com", "https://u:p@example.com", "https://example.com/?token=secret")) {
            assertFailsWith<IllegalArgumentException> {
                RemoteEndpoint(RemoteBackendKind.CODEX, url, allowLoopbackCleartext = true).parse()
            }
        }
    }

    private class CodexFixture : WebSocketListener() {
        lateinit var remote: WebSocket
        val decision = Channel<String>(Channel.UNLIMITED)
        val interrupted = Channel<String>(Channel.UNLIMITED)
        val commands = Channel<Pair<String, JsonObject>>(Channel.UNLIMITED)
        val forkRequest = Channel<String>(Channel.UNLIMITED)

        override fun onOpen(webSocket: WebSocket, response: Response) {
            remote = webSocket
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = parseRemoteJson(text)
            val id = frame.get("id")
            val thread = json(
                "id" to "thread-1", "name" to "Fixture", "cwd" to "/repo",
                "turns" to listOf(json(
                    "id" to "turn-1", "status" to "inProgress",
                    "items" to listOf(json("id" to "item-1", "type" to "agentMessage",
                        "text" to "Prior message")).jsonArray(),
                )).jsonArray(),
            )
            when (frame.text("method")) {
                "initialize" -> respond(id, json())
                "initialized" -> Unit
                "thread/list" -> respond(id, json("data" to listOf(thread).jsonArray()))
                "thread/read" -> respond(id, json("thread" to thread))
                "thread/fork" -> {
                    forkRequest.trySend(requireNotNull(frame.record("params")).requiredText("threadId"))
                    respond(id, json("thread" to json(
                        "id" to "thread-2", "name" to "Fork of Fixture", "cwd" to "/repo",
                        "turns" to emptyList<JsonObject>().jsonArray(),
                    )))
                }
                "thread/settings/update", "thread/compact/start", "review/start" -> {
                    commands.trySend(frame.requiredText("method") to requireNotNull(frame.record("params")))
                    respond(id, json())
                }
                "thread/resume" -> {
                    respond(id, json("thread" to thread, "model" to "fixture"))
                    if (replayOnOpen) approval()
                }
                "turn/start" -> {
                    respond(id, json("turn" to json("id" to "turn-1")))
                    remote.send(json("method" to "item/agentMessage/delta", "params" to json(
                        "threadId" to "thread-1", "itemId" to "item-2", "delta" to "Checking",
                    )).toString())
                    approval()
                }
                "turn/interrupt" -> {
                    interrupted.trySend(assertNotNull(frame.record("params")?.text("turnId")))
                    respond(id, json())
                }
                null -> decision.trySend(assertNotNull(frame.record("result")?.text("decision")))
                else -> error("Unexpected Codex method")
            }
        }

        var replayOnOpen = false

        private fun respond(id: Any?, result: JsonObject) {
            remote.send(json("id" to id, "result" to result).toString())
        }

        private fun approval() {
            remote.send(json("method" to "item/commandExecution/requestApproval", "id" to 42, "params" to json(
                "threadId" to "thread-1", "turnId" to "turn-1", "itemId" to "cmd",
                "command" to "npm test", "cwd" to "/repo",
            )).toString())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }
    }

    private class DshFixture : WebSocketListener() {
        private lateinit var remote: WebSocket
        private lateinit var eventStream: String

        override fun onOpen(webSocket: WebSocket, response: Response) {
            remote = webSocket
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = parseRemoteJson(text)
            if (frame.text("type") != "open") return
            val id = frame.requiredText("streamId")
            when (frame.text("endpoint")) {
                "\$events" -> {
                    eventStream = id
                    frame(id, json("type" to "ready", "clientId" to "client"))
                }
                "session/follow" -> {
                    val args = frame.record("payload")?.record("args")?.record("request")
                    assertEquals("session-1", args?.record("address")?.text("sessionId"))
                    frame(id, json(
                        "type" to "snapshot", "cursor" to 0,
                        "header" to json("id" to "session-1", "cwd" to "/repo"),
                        "records" to listOf(json("type" to "event", "event" to json(
                            "type" to "assistant/message", "seq" to 0,
                            "data" to json("message" to json("id" to "item",
                                "content" to listOf(json("type" to "text", "text" to "Prior message")).jsonArray())),
                        ))).jsonArray(),
                        "assistantStream" to json("revision" to 0),
                    ))
                    frame(id, json("type" to "event", "event" to json(
                        "type" to "tool/call", "seq" to 1,
                        "data" to json("callId" to "call", "name" to "test", "arguments" to "{}"),
                    )))
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        fun requestApproval() {
            frame(eventStream, json("type" to "waterfall", "event" to "approval/request", "eventId" to "event",
                "agentId" to "session-1", "request" to json("toolName" to "test", "callId" to "call")))
        }

        private fun frame(id: String, value: JsonObject) {
            remote.send(json("type" to "item", "streamId" to id, "value" to value).toString())
        }
    }

    private suspend fun loopbackServer(block: suspend (MockWebServer) -> Unit) {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            block(server)
        }
    }

    private fun endpoint(server: MockWebServer, kind: RemoteBackendKind, token: String): RemoteEndpoint =
        RemoteEndpoint(kind, "http://127.0.0.1:${server.port}", token, allowLoopbackCleartext = true)

    private fun socketResponse(listener: WebSocketListener): MockResponse =
        MockResponse.Builder().webSocketUpgrade(listener).build()

    private suspend inline fun <reified T : RemoteEvent> Channel<RemoteEvent>.next(): T = withTimeout(4_000) {
        var event = receive()
        while (event !is T) event = receive()
        event
    }
}
