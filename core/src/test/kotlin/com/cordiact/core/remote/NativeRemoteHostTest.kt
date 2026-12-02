package com.cordiact.core.remote

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A disposable upstream Host and deterministic loopback model are provided by the integration workflow. */
class NativeRemoteHostTest {
    @Test
    fun exercisesHostedTurnAndReconnect() = runBlocking {
        val kind = System.getenv("CORDIACT_NATIVE_REMOTE_KIND")?.let(RemoteBackendKind::valueOf) ?: return@runBlocking
        val endpoint = RemoteEndpoint(kind, requiredEnv("CORDIACT_NATIVE_REMOTE_ENDPOINT"),
            requiredEnv("CORDIACT_NATIVE_REMOTE_TOKEN"), allowLoopbackCleartext = true)
        val directory = requiredEnv("CORDIACT_NATIVE_REMOTE_DIRECTORY")
        val id = openRemoteBackend(endpoint).use { backend -> exercise(backend, kind, directory) }
        val observing = RemoteEndpoint(kind, endpoint.url, endpoint.token,
            answerInteractions = false, allowLoopbackCleartext = true)
        openRemoteBackend(observing).use { backend ->
            backend.connect()
            assertTrue(backend.list().any { it.id == id }, "The completed thread must appear in Host history")
            val resumed = backend.open(id)
            assertEquals(id, resumed.id)
            assertTrue(resumed.transcript.any {
                it.kind == RemoteItemKind.ASSISTANT && "fixture completed" in it.text
            }, "Reconnect must reconstruct the completed assistant message")
        }
    }

    private suspend fun exercise(backend: SessionBackend, kind: RemoteBackendKind, directory: String): String =
        coroutineScope {
            val events = Channel<RemoteEvent>(Channel.UNLIMITED)
            val observer = launch(start = CoroutineStart.UNDISPATCHED) { backend.events.collect { events.send(it) } }
            try {
                try { backend.connect() } catch (failure: Exception) { throw RemoteProtocolException("connect: ${failure.message}") }
                try { backend.list() } catch (failure: Exception) { throw RemoteProtocolException("list: ${failure.message}") }
                val created = try { backend.create(directory) } catch (failure: Exception) {
                    throw RemoteProtocolException("create: ${failure.message}")
                }
                try { backend.send(created.id, "CordiAct protocol fixture") } catch (failure: Exception) {
                    throw RemoteProtocolException("send: ${failure.message}")
                }
                withTimeout(75_000) {
                    var answered = false
                    var completed = false
                    var finalText = false
                    while (!completed || !finalText) {
                        when (val event = events.receive()) {
                            is RemoteEvent.Interaction -> if (event.sessionId == created.id) {
                                if (kind == RemoteBackendKind.CODEX) {
                                    assertTrue(event.interaction.canApprove, "Codex must supply the command for review")
                                    backend.answer(event.interaction.id, RemoteReply.Approval(false))
                                } else {
                                    val question = event.interaction.questions.single()
                                    backend.answer(event.interaction.id,
                                        RemoteReply.Answers(mapOf(question.id to listOf("CSV"))))
                                }
                                answered = true
                            }
                            is RemoteEvent.Item -> if (event.sessionId == created.id) {
                                finalText = finalText || event.item.kind == RemoteItemKind.ASSISTANT &&
                                    "fixture completed" in event.item.text
                            }
                            is RemoteEvent.Status -> if (event.sessionId == created.id && !event.active) {
                                completed = true
                            }
                            is RemoteEvent.Disconnected -> error(event.message)
                            else -> Unit
                        }
                    }
                    assertTrue(answered, "The fixture must expose and settle a live Host interaction")
                }
                created.id
            } finally {
                observer.cancelAndJoin()
            }
        }

    private fun requiredEnv(name: String): String = requireNotNull(System.getenv(name)) { "Missing $name" }
}
