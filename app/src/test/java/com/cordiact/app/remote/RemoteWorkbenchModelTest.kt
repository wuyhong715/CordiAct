package com.cordiact.app.remote

import com.cordiact.core.remote.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteWorkbenchModelTest {
    @Test
    fun disablingAConnectorClosesOnlyThatWorkspacesClients() = runBlocking {
        val disabled = mutableSetOf<Pair<String, String>>()
        val clients = mutableListOf<FakeBackend>()
        val definitions = builtinRemoteConnectors.map { connector ->
            connector.copy(open = { FakeBackend().also(clients::add) })
        }
        val registry = RemoteConnectorRegistry({ workspace, capability -> (workspace to capability) !in disabled }, definitions)
        val codex = RemoteEndpoint(RemoteBackendKind.CODEX, "https://codex.example")
        val harness = RemoteEndpoint(RemoteBackendKind.DEEPSEEK_HARNESS, "https://harness.example")

        val first = registry.open("one", codex).also { it.connect() }
        val second = registry.open("two", codex).also { it.connect() }
        val other = registry.open("one", harness).also { it.connect() }
        try {
            disabled += "one" to "remote-codex"
            registry.capabilityChanged("one", "remote-codex")
            assertFalse(first.isConnected)
            assertTrue(second.isConnected)
            assertTrue(other.isConnected)
            assertEquals(listOf(RemoteBackendKind.DEEPSEEK_HARNESS, RemoteBackendKind.CLAUDE_CODE), registry.available("one").map { it.kind })
            assertTrue(runCatching { registry.open("one", codex) }.isFailure)

            disabled.clear()
            registry.capabilityChanged("one", "remote-codex")
            registry.open("one", codex).use { reopened ->
                reopened.connect()
                assertTrue(reopened.isConnected)
                assertFalse(first.isConnected)
                assertEquals(4, clients.size)
            }
        } finally {
            first.close()
            second.close()
            other.close()
        }
    }

    @Test
    fun reauthenticationRestoresAmbiguousDraftWithoutResending() = runBlocking {
        val address = RemoteAddress("workspace", RemoteBackendKind.CODEX, "https://host.example")
        val store = MemoryStore()
        val first = FakeBackend(failSend = true)
        val bad = FakeBackend(failList = true)
        val replacement = FakeBackend()
        val backends = ArrayDeque(listOf(first, bad, replacement))
        RemoteWorkbenchModel(this, store) { backends.removeFirst() }.use { model ->
            model.connect(address, null, true, false)
            model.awaitIdle()
            model.open("thread")
            model.awaitIdle()
            model.edit("use my patch")
            model.send()
            model.awaitIdle()
            assertTrue(model.state.value.uncertain)
            assertEquals(listOf("thread" to "use my patch"), first.sent)
            model.acknowledgeUncertain()
            model.awaitIdle()
            assertTrue(model.state.value.uncertain)

            model.connect(address, "bad", true, false)
            model.awaitIdle()
            assertEquals("old", store.token(address))
            assertFalse(model.state.value.connected)
            model.connect(address, "fresh", true, false)
            model.awaitIdle()
            assertEquals("fresh", store.token(address))
            assertEquals("thread", model.state.value.session?.id)
            assertEquals("use my patch", model.state.value.draft)
            assertTrue(model.state.value.uncertain)
            assertTrue(replacement.sent.isEmpty())

            model.acknowledgeUncertain()
            model.awaitIdle()
            assertFalse(model.state.value.uncertain)
            assertEquals("use my patch", model.state.value.draft)
            assertTrue(replacement.sent.isEmpty())
        }
    }

    @Test
    fun onlyARejectedSavedTokenIsRemoved() = runBlocking {
        val address = RemoteAddress("workspace", RemoteBackendKind.CODEX, "https://host.example")
        val store = MemoryStore()
        val failures = ArrayDeque(listOf(
            RemoteAuthenticationException("Unauthorized"),
            RemoteProtocolException("Connection lost"),
            RemoteAuthenticationException("Unauthorized"),
        ))
        RemoteWorkbenchModel(this, store) { FakeBackend(connectFailure = failures.removeFirst()) }.use { model ->
            model.connect(address, "replacement", true, false)
            model.awaitIdle()
            assertEquals("old", store.token(address))
            model.connect(address, null, true, false)
            model.awaitIdle()
            assertEquals("old", store.token(address))
            model.connect(address, null, true, false)
            model.awaitIdle()
            assertNull(store.token(address))
        }
    }

    @Test
    fun authenticationFailureAfterConnectRemovesTheActiveSavedToken() = runBlocking {
        val address = RemoteAddress("workspace", RemoteBackendKind.DEEPSEEK_HARNESS, "https://host.example")
        val store = MemoryStore()
        val backend = FakeBackend()
        RemoteWorkbenchModel(this, store) { backend }.use { model ->
            model.connect(address, null, true, false)
            model.awaitIdle()
            backend.listFailure = RemoteAuthenticationException("Unauthorized")
            model.refresh()
            model.awaitIdle()
            assertNull(store.token(address))
        }
    }

    @Test
    fun sendsOnlyTheConfirmedTextToTheConfirmedTarget() = runBlocking {
        val address = RemoteAddress("workspace", RemoteBackendKind.CODEX, "https://host.example")
        val backend = FakeBackend()
        RemoteWorkbenchModel(this, MemoryStore()) { backend }.use { model ->
            model.connect(address, null, true, false, "thread")
            model.awaitIdle()
            model.edit("/unknown")
            model.send()
            model.awaitIdle()
            assertEquals("/unknown", model.state.value.draft)
            assertTrue(backend.sent.isEmpty())

            val target = RemoteTarget(address, "thread", null, "Title")
            model.sendConfirmed(target.copy(address = address.copy(workspace = "other")), "wrong workspace") {
                error("Wrong workspace accepted")
            }
            model.awaitIdle()
            assertTrue(backend.sent.isEmpty())
            model.sendConfirmed(target.copy(directory = "/wrong"), "wrong directory") {
                error("Wrong directory accepted")
            }
            model.awaitIdle()
            assertTrue(backend.sent.isEmpty())

            model.edit("")
            var accepted = 0
            var settled = 0
            model.sendConfirmed(target, "edited text", settled = { settled++ }) {
                assertEquals(1, settled)
                accepted++
            }
            model.sendConfirmed(target, "double click") { accepted++ }
            model.awaitIdle()
            assertEquals(1, settled)
            assertEquals(1, accepted)
            assertEquals(listOf("thread" to "edited text"), backend.sent)
        }
    }

    private suspend fun RemoteWorkbenchModel.awaitIdle() {
        withTimeout(5_000) { state.first { !it.busy } }
    }

    private class FakeBackend(
        private val failSend: Boolean = false,
        private val failList: Boolean = false,
        var listFailure: Exception? = null,
        private val connectFailure: Exception? = null,
    ) : SessionBackend {
        private val session = RemoteSession("thread", "Title")
        override val events = MutableSharedFlow<RemoteEvent>()
        override var isConnected = false
            private set
        val sent = mutableListOf<Pair<String, String>>()

        override suspend fun connect() {
            connectFailure?.let { throw it }
            isConnected = true
        }
        override suspend fun list(): List<RemoteSession> {
            listFailure?.let { throw it }
            check(!failList) { "Invalid credential" }
            return listOf(session)
        }
        override suspend fun create(directory: String?) = session
        override suspend fun open(sessionId: String): RemoteSession {
            check(sessionId == session.id)
            return session
        }
        override suspend fun send(sessionId: String, text: String) {
            sent += sessionId to text
            check(!failSend) { "Connection lost before receipt" }
        }
        override suspend fun interrupt(sessionId: String) = error("Unexpected interrupt")
        override suspend fun answer(interactionId: String, reply: RemoteReply) = error("Unexpected answer")
        override fun close() { isConnected = false }
    }

    private class MemoryStore : RemoteWorkbenchStore {
        private var savedToken: String? = "old"
        private var last: String? = null
        private val drafts = mutableMapOf<String, String>()
        private val pending = mutableSetOf<String>()

        override fun token(address: RemoteAddress) = savedToken
        override fun remember(address: RemoteAddress, newToken: String?) { savedToken = newToken }
        override fun rememberExisting(address: RemoteAddress) = Unit
        override fun forgetRejectedToken(address: RemoteAddress, rejectedToken: String) {
            if (savedToken == rejectedToken) savedToken = null
        }
        override fun lastSession(address: RemoteAddress) = last
        override fun select(address: RemoteAddress, sessionId: String?) { last = sessionId }
        override fun draft(key: String) = drafts[key].orEmpty()
        override fun edit(key: String, text: String) { drafts[key] = text }
        override fun uncertain(key: String) = key in pending
        override fun markSending(key: String) { pending.add(key) }
        override fun settle(key: String, clearDraft: Boolean) {
            pending.remove(key)
            if (clearDraft) drafts.remove(key)
        }
    }
}
