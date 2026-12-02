package com.cordiact.app.remote

import com.cordiact.core.remote.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class RemoteWorkspaceState(
    val connected: Boolean = false,
    val busy: Boolean = false,
    val sessions: List<RemoteSession> = emptyList(),
    val session: RemoteSession? = null,
    val prompts: List<RemoteInteraction> = emptyList(),
    val draft: String = "",
    val uncertain: Boolean = false,
    val historyChecked: Boolean = false,
    val message: String? = null,
)

/** Commands and projection updates are serialized on the UI scope. Network and vault I/O use IO. */
internal class RemoteWorkbenchModel(
    private val scope: CoroutineScope,
    private val store: RemoteWorkbenchStore,
    private val backendFor: (RemoteEndpoint) -> SessionBackend,
) : AutoCloseable {
    private val mutable = MutableStateFlow(RemoteWorkspaceState())
    val state = mutable.asStateFlow()
    private var backend: SessionBackend? = null
    private var address: RemoteAddress? = null
    private var subscription: Job? = null
    private var command: Job? = null
    private var epoch = 0L
    private var opening: String? = null
    private var reconciledKey: String? = null
    /** Credential used by the currently active backend generation, if any. */
    private var activeToken: String? = null
    private val interactions = mutableMapOf<String, LinkedHashMap<String, RemoteInteraction>>()
    private val duringOpen = mutableListOf<RemoteEvent>()

    fun connect(target: RemoteAddress, typedToken: String?, allowAnswers: Boolean, tunnel: Boolean) {
        close()
        mutable.value = RemoteWorkspaceState()
        runCommand {
            RemoteEndpoint(target.kind, target.url, allowLoopbackCleartext = tunnel).validatedUrl()
            val savedToken = if (typedToken == null) withContext(Dispatchers.IO) { store.token(target) } else null
            val credential = typedToken ?: savedToken
            val client = backendFor(RemoteEndpoint(target.kind, target.url, credential, allowAnswers, tunnel))
            activeToken = credential
            address = target
            backend = client
            subscription = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                client.events.collect { if (client === backend) receive(it) }
            }
            val sessions = withContext(Dispatchers.IO) {
                client.connect()
                client.list().also {
                    if (typedToken == null) store.rememberExisting(target) else store.remember(target, typedToken)
                }
            }
            mutable.value = mutable.value.copy(connected = true, sessions = sessions)
            val last = store.lastSession(target)
            if (last != null && sessions.any { it.id == last }) openSession(client, target, last)
        }
    }

    fun refresh() = runCommand {
        val client = requireNotNull(backend)
        val list = withContext(Dispatchers.IO) { client.list() }
        mutable.value = mutable.value.copy(sessions = list)
    }
    fun open(id: String) = runCommand { openSession(requireNotNull(backend), requireNotNull(address), id) }
    fun create(directory: String?) = runCommand {
        val client = requireNotNull(backend)
        val created = withContext(Dispatchers.IO) { client.create(directory) }
        mutable.value = mutable.value.copy(sessions = listOf(created) + mutable.value.sessions.filterNot { it.id == created.id })
        openSession(client, requireNotNull(address), created.id)
    }
    private suspend fun openSession(client: SessionBackend, target: RemoteAddress, id: String) {
        opening = id
        duringOpen.clear()
        try {
            val snapshot = withContext(Dispatchers.IO) { client.open(id) }
            check(snapshot.id == id) { "宿主返回了不同的会话" }
            val key = target.sessionKey(id)
            reconciledKey = key
            store.select(target, id)
            mutable.value = mutable.value.copy(session = snapshot, draft = store.draft(key),
                uncertain = store.uncertain(key), historyChecked = true, prompts = interactions[id]?.values?.toList().orEmpty())
            val buffered = duringOpen.toList()
            opening = null
            buffered.forEach(::receive)
        } finally { opening = null; duringOpen.clear() }
    }

    fun showList() {
        if (mutable.value.busy) return
        address?.let { store.select(it, null) }
        reconciledKey = null
        mutable.value = mutable.value.copy(session = null, draft = "", uncertain = false, prompts = emptyList())
    }
    fun edit(text: String) {
        if (mutable.value.busy) return
        val key = currentKey() ?: return
        store.edit(key, text)
        mutable.value = mutable.value.copy(draft = text)
    }
    fun send() = runCommand {
        val before = mutable.value
        val id = requireNotNull(before.session).id
        val key = requireNotNull(currentKey())
        val client = requireNotNull(backend)
        check(before.connected && !store.uncertain(key) && before.draft.isNotBlank())
        reconciledKey = null
        withContext(Dispatchers.IO) { store.markSending(key) }
        mutable.value = mutable.value.copy(uncertain = true, historyChecked = false)
        withContext(Dispatchers.IO) { client.send(id, before.draft); store.settle(key, clearDraft = true) }
        mutable.value = mutable.value.copy(draft = "", uncertain = false)
    }
    fun acknowledgeUncertain() = runCommand {
        val key = requireNotNull(currentKey())
        check(mutable.value.connected && reconciledKey == key) { "先读取宿主记录，再确认发送结果" }
        withContext(Dispatchers.IO) { store.settle(key, clearDraft = false) }
        mutable.value = mutable.value.copy(uncertain = false)
    }
    fun interrupt() = runCommand {
        val client = requireNotNull(backend)
        val id = requireNotNull(mutable.value.session).id
        withContext(Dispatchers.IO) { client.interrupt(id) }
    }
    fun answer(prompt: RemoteInteraction, reply: RemoteReply) = runCommand {
        val id = requireNotNull(mutable.value.session).id
        val client = requireNotNull(backend)
        check(interactions[id]?.get(prompt.id) === prompt) { "此请求已失效" }
        withContext(Dispatchers.IO) { client.answer(prompt.id, reply) }
        receive(RemoteEvent.InteractionClosed(id, prompt.id))
    }
    private fun currentKey() = mutable.value.session?.id?.let { address?.sessionKey(it) }

    private fun receive(event: RemoteEvent) {
        val current = mutable.value
        val session = current.session
        when (event) {
            is RemoteEvent.Disconnected -> {
                interactions.clear()
                opening = null
                reconciledKey = null
                duringOpen.clear()
                epoch++
                command?.cancel()
                mutable.value = current.copy(connected = false, historyChecked = false, prompts = emptyList(), busy = false, message = event.message)
            }
            is RemoteEvent.Interaction -> {
                interactions.getOrPut(event.sessionId) { linkedMapOf() }[event.interaction.id] = event.interaction
                if (session?.id == event.sessionId) mutable.value = current.copy(prompts = interactions.getValue(event.sessionId).values.toList())
            }
            is RemoteEvent.InteractionClosed -> {
                val pending = interactions[event.sessionId] ?: return
                pending.remove(event.interactionId)
                if (session?.id == event.sessionId) mutable.value = current.copy(prompts = pending.values.toList())
            }
            else -> {
                val id = when (event) {
                    is RemoteEvent.Snapshot -> event.session.id
                    is RemoteEvent.ItemRemoved -> event.sessionId
                    is RemoteEvent.Item -> event.sessionId
                    is RemoteEvent.Status -> event.sessionId
                    else -> return
                }
                if (id == opening) { duringOpen.add(event); return }
                if (session == null || session.id != id) return
                when (event) {
                    is RemoteEvent.Snapshot -> mutable.value = current.copy(session = event.session)
                    is RemoteEvent.ItemRemoved -> mutable.value = current.copy(session = session.copy(transcript = session.transcript.filterNot { it.id == event.itemId }))
                    is RemoteEvent.Item -> {
                        val items = session.transcript.toMutableList()
                        val index = items.indexOfFirst { it.id == event.item.id }
                        if (index < 0) items.add(event.item) else items[index] = event.item
                        mutable.value = current.copy(session = session.copy(transcript = items))
                    }
                    is RemoteEvent.Status -> mutable.value = current.copy(session = session.copy(active = event.active), message = event.message ?: current.message)
                    else -> Unit
                }
            }
        }
    }

    private fun runCommand(action: suspend () -> Unit) {
        if (mutable.value.busy) return
        val generation = epoch
        mutable.value = mutable.value.copy(busy = true, message = null)
        command = scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: RemoteAuthenticationException) {
                val target = address
                val credential = activeToken
                if (target != null && credential != null && epoch == generation) {
                    try {
                        withContext(Dispatchers.IO) { store.forgetRejectedToken(target, credential) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        mutable.value = mutable.value.copy(
                            connected = false, historyChecked = false, prompts = emptyList(),
                            message = "远端认证失败，无法清除已保存的连接令牌",
                        )
                    }
                    activeToken = null
                }
                if (epoch == generation) {
                    subscription?.cancel()
                    backend?.close()
                    backend = null
                    interactions.clear()
                    reconciledKey = null
                    mutable.value = mutable.value.copy(
                        connected = false, historyChecked = false, prompts = emptyList(),
                        message = mutable.value.message ?: failure.message?.take(300) ?: "远端认证失败",
                    )
                }
            }
            catch (e: Exception) {
                if (epoch == generation) mutable.value = mutable.value.copy(message = e.message?.take(300) ?: "远端操作失败")
            } finally {
                if (epoch == generation) mutable.value = mutable.value.copy(busy = false)
            }
        }
    }
    fun disconnect() {
        close()
        mutable.value = RemoteWorkspaceState()
    }
    override fun close() {
        epoch++
        command?.cancel()
        subscription?.cancel()
        backend?.close()
        backend = null
        address = null
        opening = null
        reconciledKey = null
        duringOpen.clear()
        interactions.clear()
        activeToken = null
    }
}
