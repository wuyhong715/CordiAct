package com.cordiact.app.remote

import com.cordiact.core.remote.*
import com.cordiact.core.composer.WorkbenchCommand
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
    val commands: Set<WorkbenchCommand> = emptySet(),
    val models: List<RemoteModel>? = null,
    val detail: String? = null,
    val refreshedAt: Long? = null,
    val awaitingAnswerCheck: Boolean = false,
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

    fun connect(target: RemoteAddress, typedToken: String?, allowAnswers: Boolean, tunnel: Boolean, selectedSession: String? = null) {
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
                    store.saveOptions(target, allowAnswers, tunnel)
                }
            }
            mutable.value = mutable.value.copy(connected = true, sessions = sessions, refreshedAt = System.currentTimeMillis())
            val last = selectedSession ?: store.lastSession(target)
            if (last != null && sessions.any { it.id == last }) openSession(client, target, last)
        }
    }

    fun refresh() = runCommand {
        val client = requireNotNull(backend)
        val list = withContext(Dispatchers.IO) { client.list() }
        mutable.value = mutable.value.copy(sessions = list, refreshedAt = System.currentTimeMillis())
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
            val commands = withContext(Dispatchers.IO) {
                try { client.commands(id) }
                catch (_: RemoteProtocolException) { emptySet() }
                catch (_: kotlinx.coroutines.TimeoutCancellationException) { emptySet() }
            }
            val key = target.sessionKey(id)
            reconciledKey = key
            store.select(target, id)
            mutable.value = mutable.value.copy(session = snapshot, draft = store.draft(key),
                uncertain = store.uncertain(key), historyChecked = true, prompts = interactions[id]?.values?.toList().orEmpty(),
                commands = commands, models = null, detail = null, awaitingAnswerCheck = false)
            val buffered = duringOpen.toList()
            opening = null
            buffered.forEach(::receive)
        } finally { opening = null; duringOpen.clear() }
    }

    fun showList() {
        if (mutable.value.busy) return
        address?.let { store.select(it, null) }
        reconciledKey = null
        mutable.value = mutable.value.copy(session = null, draft = "", uncertain = false, prompts = emptyList(), commands = emptySet(), detail = null, models = null, awaitingAnswerCheck = false)
    }
    fun edit(text: String) {
        if (mutable.value.busy || mutable.value.uncertain) return
        val key = currentKey() ?: return
        store.edit(key, text)
        mutable.value = mutable.value.copy(draft = text)
    }
    fun send() {
        val parsed = WorkbenchCommand.parse(mutable.value.draft)
        if (parsed == null) runCommand { sendText(mutable.value.draft) }
        else runCommand { invoke(parsed.first, parsed.second) }
    }

    fun sendConfirmed(target: RemoteTarget, text: String, settled: () -> Unit = {}, accepted: () -> Unit) = runCommand {
        val session = requireNotNull(mutable.value.session)
        check(address == target.address && session.id == target.id && session.directory == target.directory &&
            session.writable && mutable.value.connected) { "确认的目标已变化，请重新打开会话" }
        check(text.isNotBlank() && WorkbenchCommand.parse(text) == null) { "请输入要发送的对话正文" }
        val key = requireNotNull(currentKey())
        check(!store.uncertain(key)) { "请先核对上次发送的结果" }
        check(store.draft(key).isBlank()) { "请先处理该会话的已有草稿" }
        store.edit(key, text)
        mutable.value = mutable.value.copy(draft = text)
        sendText(text, accepted, settled)
    }

    private suspend fun sendText(text: String, accepted: () -> Unit = {}, settled: () -> Unit = {}) {
        val before = mutable.value
        val session = requireNotNull(before.session)
        val key = requireNotNull(currentKey())
        val client = requireNotNull(backend)
        check(before.connected && session.writable && !store.uncertain(key) && text.isNotBlank())
        reconciledKey = null
        withContext(Dispatchers.IO) { store.markSending(key) }
        mutable.value = mutable.value.copy(uncertain = true, historyChecked = false)
        withContext(Dispatchers.IO) {
            client.send(session.id, text)
            store.settle(key, clearDraft = true)
            settled()
        }
        accepted()
        mutable.value = mutable.value.copy(draft = "", uncertain = false)
    }

    fun chooseModel(model: RemoteModel) = runCommand {
        check(mutable.value.models?.contains(model) == true)
        invoke(WorkbenchCommand.MODEL.verb, model.id)
    }

    fun fork() = runCommand {
        val current = mutable.value
        val source = requireNotNull(current.session)
        val client = requireNotNull(backend)
        check(WorkbenchCommand.FORK in availableCommands(current)) { "当前宿主不支持会话分支" }
        val child = withContext(Dispatchers.IO) { client.fork(source.id) }
        mutable.value = current.copy(
            sessions = listOf(child) + current.sessions.filterNot { it.id == child.id },
            session = null,
            draft = "",
            detail = "已从「${source.title}」创建分支",
        )
        openSession(client, requireNotNull(address), child.id)
    }

    fun dismissDetail() {
        mutable.value = mutable.value.copy(detail = null, models = null)
    }

    private suspend fun invoke(verb: String, argument: String) {
        val current = mutable.value
        val command = WorkbenchCommand.fromVerb(verb)
            ?: error("未知指令 /$verb")
        val session = requireNotNull(current.session)
        check(command in availableCommands(current)) { "当前会话不支持 ${command.invocation}" }
        require(argument.isEmpty() || command == WorkbenchCommand.MODEL ||
            command == WorkbenchCommand.PLAN && argument in setOf("on", "off")) { "参数用法 ${command.invocation} ${command.usage}" }
        val client = requireNotNull(backend)
        when (command) {
            WorkbenchCommand.NEW, WorkbenchCommand.RESUME -> {
                clearCommandDraft()
                address?.let { store.select(it, null) }
                mutable.value = mutable.value.copy(session = null, prompts = emptyList(), commands = emptySet(), uncertain = false)
                return
            }
            WorkbenchCommand.FORK -> {
                clearCommandDraft()
                val child = withContext(Dispatchers.IO) { client.fork(session.id) }
                mutable.value = current.copy(sessions = listOf(child) + current.sessions.filterNot { it.id == child.id }, session = null)
                openSession(client, requireNotNull(address), child.id)
                return
            }
            WorkbenchCommand.HELP -> mutable.value = current.copy(detail = availableCommands(current)
                .joinToString("\n") { "${it.invocation} ${it.usage}  ${it.description}".trim() })
            WorkbenchCommand.STATUS -> mutable.value = current.copy(detail = listOfNotNull(
                address?.kind?.title, address?.url, session.directory, session.title, session.id,
                if (session.active) "回合运行中" else "当前无活动回合",
                "待处理请求 ${session.pendingInteractions ?: current.prompts.size}",
            ).joinToString("\n"))
            WorkbenchCommand.STOP -> withContext(Dispatchers.IO) { client.interrupt(session.id) }
            WorkbenchCommand.DIFF -> {
                val diff = withContext(Dispatchers.IO) { client.diff(session.id) }
                    ?: session.transcript.lastOrNull { it.kind == RemoteItemKind.DIFF }?.text
                mutable.value = mutable.value.copy(detail = diff ?: "此回合尚无宿主差异")
            }
            WorkbenchCommand.MODEL -> if (argument.isBlank()) {
                val models = withContext(Dispatchers.IO) { client.models(session.id) }
                check(models.isNotEmpty()) { "宿主当前未提供模型目录" }
                mutable.value = mutable.value.copy(models = models)
            } else {
                withContext(Dispatchers.IO) { client.execute(session.id, command, argument) }
                mutable.value = mutable.value.copy(models = null, message = "模型选择已提交，将用于后续回合")
            }
            else -> withContext(Dispatchers.IO) { client.execute(session.id, command, argument) }
        }
        clearCommandDraft()
    }

    private fun clearCommandDraft() {
        currentKey()?.let { store.edit(it, "") }
        mutable.value = mutable.value.copy(draft = "")
    }

    fun availableCommands(state: RemoteWorkspaceState): Set<WorkbenchCommand> =
        setOf(WorkbenchCommand.HELP, WorkbenchCommand.NEW, WorkbenchCommand.RESUME, WorkbenchCommand.STATUS) +
            listOfNotNull(WorkbenchCommand.STOP.takeIf { state.session?.let { it.active && it.writable } == true }) +
            state.commands.filter { it == WorkbenchCommand.DIFF || (!state.uncertain && state.session?.writable == true) }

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
        check(!mutable.value.awaitingAnswerCheck && interactions[id]?.get(prompt.id) === prompt) { "此请求已失效" }
        mutable.value = mutable.value.copy(awaitingAnswerCheck = true)
        withContext(Dispatchers.IO) { client.answer(prompt.id, reply) }
        mutable.value = mutable.value.copy(awaitingAnswerCheck = false)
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
            catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                if (epoch == generation) mutable.value = mutable.value.copy(message = "宿主响应超时")
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: RemoteAuthenticationException) {
                val target = address
                val credential = activeToken
                if (target != null && credential != null && epoch == generation) {
                    withContext(Dispatchers.IO) { store.forgetRejectedToken(target, credential) }
                    activeToken = null
                }
                if (epoch == generation) mutable.value = mutable.value.copy(message = failure.message?.take(300) ?: "远端认证失败")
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
        opening = null
        reconciledKey = null
        duringOpen.clear()
        interactions.clear()
        activeToken = null
    }
}
