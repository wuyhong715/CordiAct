package com.cordiact.core.remote

import kotlinx.coroutines.CompletableDeferred
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.atomic.AtomicBoolean

internal class RemoteSocket(
    http: OkHttpClient,
    request: Request,
    private val receive: (String) -> Unit,
    private val disconnected: (String) -> Unit,
) : AutoCloseable {
    private val finished = AtomicBoolean()
    private val opened = CompletableDeferred<Unit>()
    private val socket = http.newWebSocket(request, Listener())

    suspend fun awaitOpen() = opened.await()

    fun send(message: String) {
        if (finished.get() || !socket.send(message)) {
            throw RemoteProtocolException("Remote socket cannot accept this request")
        }
    }

    override fun close() {
        if (finished.compareAndSet(false, true)) {
            opened.cancel()
            // A remote stream can still have server-side producers after the client has
            // retired its local generation. Cancel the transport immediately so a close
            // cannot leave an event stream holding the host connection open.
            socket.close(1000, null)
            socket.cancel()
        }
    }

    private fun fail(socket: WebSocket, message: String, failure: Exception = RemoteProtocolException(message)) {
        if (finished.compareAndSet(false, true)) {
            opened.completeExceptionally(failure)
            socket.cancel()
            disconnected(message)
        }
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (finished.get()) return
            if (text.length > MAX_FRAME_CHARS) {
                fail(webSocket, "Remote message exceeds the client limit")
                return
            }
            try {
                receive(text)
            } catch (_: RuntimeException) {
                fail(webSocket, "Remote protocol returned an invalid frame")
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) =
            fail(webSocket, "Unexpected binary remote frame")

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) =
            fail(webSocket, "Remote socket closed ($code)")

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val message = response?.let { "Remote connection failed (HTTP ${it.code})" } ?: "Remote connection lost"
            if (response?.code == 401 || response?.code == 403) fail(webSocket, message, RemoteAuthenticationException(message))
            else fail(webSocket, message)
        }
    }

    private companion object {
        const val MAX_FRAME_CHARS = 8 * 1024 * 1024
    }
}
