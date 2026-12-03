package com.cordiact.subagent

import com.cordiact.core.conversation.ConversationMessage
import com.cordiact.core.conversation.ConversationSession
import com.cordiact.core.conversation.ConversationSessionStore
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.ModelMessage
import com.cordiact.core.conversation.ModelToolCall
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.conversation.SessionManagerPlugin
import com.cordiact.core.inbox.DeliveredParentMessage
import com.cordiact.core.inbox.InboxItem
import com.cordiact.core.inbox.InboxItemKind
import com.cordiact.core.inbox.ParentAgentInbox
import com.cordiact.core.inbox.ParentMessageClaim
import com.cordiact.core.inbox.ParentMessageStatus
import com.cordiact.core.plugin.PluginInstanceState
import com.cordiact.core.plugin.PluginKernel
import com.cordiact.core.plugin.PluginToolContributions
import com.cordiact.core.subagent.AgentRunRecord
import com.cordiact.core.subagent.AgentRunStore
import com.cordiact.core.subagent.BackgroundLimits
import com.cordiact.core.subagent.ChildNotice
import com.cordiact.core.subagent.CLOSE_CHILD_TOOL_ID
import com.cordiact.core.subagent.CHILD_MESSAGE_STATUS_TOOL_ID
import com.cordiact.core.subagent.ChildRun
import com.cordiact.core.subagent.ChildRunState
import com.cordiact.core.subagent.ChildSpec
import com.cordiact.core.subagent.ChildToolPlanner
import com.cordiact.core.subagent.ChildTurnOutcome
import com.cordiact.core.subagent.ChildTurnRequest
import com.cordiact.core.subagent.ChildTurnRunner
import com.cordiact.core.subagent.QUEUE_CHILD_MESSAGE_TOOL_ID
import com.cordiact.core.subagent.SEND_CHILD_TOOL_ID
import com.cordiact.core.subagent.SPAWN_CHILD_TOOL_ID
import com.cordiact.core.subagent.WAIT_CHILDREN_TOOL_ID
import com.cordiact.core.tool.InMemoryToolDefinitionRegistry
import com.cordiact.core.tool.ToolActivationContext
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolValue
import com.cordiact.core.toolloop.ToolDispatcher
import com.cordiact.core.toolloop.ToolLoopLimits
import com.cordiact.core.toolloop.ToolLoopPlugin
import com.cordiact.core.toolloop.ToolLoopRound
import com.cordiact.core.toolloop.ToolLoopStop
import com.cordiact.core.workspace.Workspace
import com.cordiact.core.workspace.WorkspaceSessionResolver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val WS = "ws-1"

private class BackgroundStore : ConversationSessionStore {
    private val sessions = Collections.synchronizedMap(linkedMapOf<String, ConversationSession>())
    private val messages = Collections.synchronizedList(mutableListOf<ConversationMessage>())
    private val counter = AtomicInteger()

    override fun create(
        id: String, workspaceId: String, title: String, nowMillis: Long,
        parentSessionId: String?, kind: SessionKind, agentLabel: String?, depth: Int,
    ): ConversationSession = ConversationSession(
        id, workspaceId, title, nowMillis, nowMillis, parentSessionId, kind, agentLabel, depth,
    ).also { synchronized(sessions) { sessions[id] = it } }

    override fun get(sessionId: String) = synchronized(sessions) { sessions[sessionId] }
    override fun list(workspaceId: String) = synchronized(sessions) {
        sessions.values.filter { it.workspaceId == workspaceId && it.kind == SessionKind.USER }
    }
    override fun listChildren(parentSessionId: String) = synchronized(sessions) {
        sessions.values.filter { it.parentSessionId == parentSessionId }
    }
    override fun append(sessionId: String, role: MessageRole, content: String, nowMillis: Long, metadataJson: String?) =
        ConversationMessage("m-${counter.incrementAndGet()}", sessionId, role, content, nowMillis, metadataJson)
            .also { messages.add(it) }
    override fun messages(sessionId: String) = synchronized(messages) { messages.filter { it.sessionId == sessionId } }
}

private class MemoryRunStore : AgentRunStore, ParentAgentInbox {
    val rows = Collections.synchronizedMap(linkedMapOf<String, AgentRunRecord>())
    private val pending = mutableListOf<InboxItem>()
    private val inFlight = mutableMapOf<String, DeliveredParentMessage>()
    private val delivered = mutableListOf<DeliveredParentMessage>()
    private var seq = 0L

    override fun put(run: AgentRunRecord) { rows[run.sessionId] = run }

    @Synchronized override fun updateState(sessionId: String, state: ChildRunState, diagnostic: String?) {
        val existing = rows[sessionId] ?: return
        rows[sessionId] = existing.copy(state = state, diagnostic = diagnostic)
        if (state == ChildRunState.CLOSED) pending.removeAll { it.sessionId == sessionId }
    }

    @Synchronized override fun updateState(sessionId: String, state: ChildRunState, diagnostic: String?, notice: ChildNotice?) {
        val existing = rows[sessionId] ?: return
        rows[sessionId] = existing.copy(state = state, diagnostic = diagnostic, notice = notice ?: existing.notice,
            noticeAcknowledged = if (notice == null) existing.noticeAcknowledged else false)
        if (state == ChildRunState.CLOSED) pending.removeAll { it.sessionId == sessionId }
    }

    override fun runOf(sessionId: String) = rows[sessionId]
    override fun runsOf(parentSessionId: String) = synchronized(rows) {
        rows.values.filter { it.parentSessionId == parentSessionId }.toList()
    }

    override fun pendingNotices(): List<ChildNotice> = synchronized(rows) {
        rows.values.filter { it.state != ChildRunState.CLOSED && !it.noticeAcknowledged }
            .mapNotNull { it.notice }
    }

    @Synchronized override fun acknowledgeNotices(parentSessionId: String, ids: List<String>) {
        rows.values.filter { it.parentSessionId == parentSessionId && it.notice?.id in ids }
            .forEach { rows[it.sessionId] = it.copy(noticeAcknowledged = true) }
    }

    override fun abortRunning(): List<AgentRunRecord> = synchronized(rows) {
        val abandoned = rows.values.filter { it.state == ChildRunState.RUNNING }.toList()
        abandoned.forEach { record ->
            val notice = ChildNotice(
                id = "abandoned:${record.sessionId}", parentSessionId = record.parentSessionId,
                childSessionId = record.sessionId, label = record.label, state = ChildRunState.ABORTED,
                summary = "A delegated task did not finish: the app was closed while \"${record.label}\" was still running.",
                body = "Its Session still holds everything it wrote before the app stopped.",
            )
            rows[record.sessionId] = record.copy(state = ChildRunState.ABORTED, notice = notice, noticeAcknowledged = false)
        }
        abandoned
    }

    @Synchronized override fun enqueue(
        workspaceId: String, senderSessionId: String, childSessionId: String, message: String,
        createdAtMillis: Long, maxPending: Int,
    ): Long {
        check(pending.count { it.sessionId == childSessionId } < maxPending) { "The child's message queue is full" }
        return (++seq).also {
            pending += InboxItem(it, InboxItemKind.PARENT_MESSAGE, childSessionId, senderSessionId, "Parent message", message, createdAtMillis)
        }
    }

    @Synchronized override fun claim(childSessionId: String, turnMessageId: String, limit: Int,
        admits: (List<InboxItem>) -> Boolean): ParentMessageClaim? {
        val candidates = pending.filter { it.sessionId == childSessionId }.take(limit)
        val items = candidates.take(candidates.indices.takeWhile { admits(candidates.subList(0, it + 1)) }.size)
        if (items.isEmpty()) return null
        pending.removeAll(items.toSet())
        items.forEach { inFlight[it.seq.toString()] = DeliveredParentMessage(turnMessageId, it) }
        return ParentMessageClaim(items.first().seq.toString(), items)
    }

    @Synchronized override fun messageStatus(workspaceId: String, senderSessionId: String, childSessionId: String,
        messageId: Long): ParentMessageStatus? {
        fun InboxItem.matches() = sessionId == childSessionId && sourceId == senderSessionId && seq == messageId
        return when {
            pending.any { it.matches() } -> ParentMessageStatus.QUEUED
            inFlight.values.any { it.item.matches() } -> ParentMessageStatus.DELIVERING
            delivered.any { it.item.matches() } -> ParentMessageStatus.DELIVERED
            else -> null
        }
    }

    @Synchronized override fun settle(claim: ParentMessageClaim, delivered: Boolean) {
        val receipts = claim.items.mapNotNull { inFlight.remove(it.seq.toString()) }
        if (delivered) this.delivered += receipts
    }

    @Synchronized override fun release(claim: ParentMessageClaim) {
        pending += claim.items.mapNotNull { inFlight.remove(it.seq.toString())?.item }
        pending.sortBy { it.seq }
    }

    @Synchronized override fun delivered(childSessionId: String): List<DeliveredParentMessage> =
        delivered.filter { it.item.sessionId == childSessionId }

    @Synchronized override fun recoverInterruptedClaims() { inFlight.clear() }

    @Synchronized fun pendingMessages(childSessionId: String): Int = pending.count { it.sessionId == childSessionId }
}

private class BackgroundHarness(
    val limits: BackgroundLimits = BackgroundLimits(
        maxRunningChildren = 4,
        minWaitMillis = 50,
        maxWaitMillis = 5_000,
        defaultWaitMillis = 200,
        runTimeoutMillis = 10_000,
    ),
    executor: ExecutorService = Executors.newCachedThreadPool { task ->
        Thread(task, "background-subagent-test").apply { isDaemon = true }
    },
) {
    val store = BackgroundStore()
    val runStore = MemoryRunStore()
    val sessions = SessionManagerPlugin(
        store,
        WorkspaceSessionResolver { id -> if (id == WS) Workspace(id, id, 1L, 1L) else null },
    ).apply { onEnable() }

    val prompts: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** Released by the test to let a child finish. */
    val gate = CountDownLatch(1)
    @Volatile var gateEnabled = false
    @Volatile var outcome: (String) -> Pair<String, ToolLoopStop> = { p -> "answer $p" to ToolLoopStop.COMPLETED }
    var runTurn: ((ChildTurnRequest) -> ChildTurnOutcome)? = null

    val runtime = SubagentRuntime(
        sessions = sessions,
        runner = ChildTurnRunner { request ->
            prompts += request.prompt
            val input = sessions.appendMessage(request.sessionId, MessageRole.USER, request.prompt)
            runTurn?.let { return@ChildTurnRunner it(request.copy(context = request.context.copy(delegatedInputMessageId = input.id))) }
            if (gateEnabled) gate.await(10, TimeUnit.SECONDS)
            val (text, stop) = outcome(request.prompt)
            ChildTurnOutcome(text, stop, 1, 2)
        },
        toolPlanner = ChildToolPlanner { _, _ -> emptyList() },
    ).apply { onEnable() }

    val background = BackgroundSubagentRuntime(
        runtime = runtime,
        runs = runStore,
        parentMessages = runStore,
        limits = limits,
        executor = executor,
    ).apply { onEnable() }

    val root = sessions.createSession(WS, "root")

    fun context() = ToolInvocationContext(
        workspaceId = WS,
        sessionId = root.id,
        modelProviderId = "deepseek",
        modelId = "deepseek-flash",
    )

    fun spawn(label: String = "task", prompt: String = "do it") =
        background.spawn(ChildSpec(WS, root.id, label, prompt), context())

    @AfterEach
    fun tearDown() {
        gate.countDown()
    }
}

class BackgroundSubagentTest {

    @Test
    fun `background plugin withdraws its exact tool generation and retains child state`() {
        val h = BackgroundHarness()
        val registry = InMemoryToolDefinitionRegistry()
        val activation = ToolActivationContext(WS, sessionId = h.root.id)
        val plugin = BackgroundSubagentPlugin(PluginKernel(), PluginToolContributions(registry), h.background)
        plugin.onRegister()
        assertTrue(registry.all().isEmpty())

        plugin.onEnable()
        assertEquals(PluginInstanceState.ACTIVE, plugin.runtimeStatus()?.state)
        val first = registry.all().associateBy { it.descriptor.id }
        assertEquals(setOf(SPAWN_CHILD_TOOL_ID, WAIT_CHILDREN_TOOL_ID, CLOSE_CHILD_TOOL_ID,
            SEND_CHILD_TOOL_ID, QUEUE_CHILD_MESSAGE_TOOL_ID, CHILD_MESSAGE_STATUS_TOOL_ID), first.keys)
        val child = h.spawn()
        h.background.waitFor(h.context(), listOf(child.sessionId), 5_000)

        plugin.onDisable()
        assertTrue(registry.all().isEmpty())
        assertFailsWith<IllegalStateException> { h.background.states(h.context()) }
        assertFalse(registry.isVisible(first.getValue(QUEUE_CHILD_MESSAGE_TOOL_ID), activation))

        plugin.onEnable()
        assertEquals(ChildRunState.COMPLETED, h.background.states(h.context()).single().state)
        val current = assertNotNull(registry.get(QUEUE_CHILD_MESSAGE_TOOL_ID))
        assertNotSame(first.getValue(QUEUE_CHILD_MESSAGE_TOOL_ID).registration, current.registration)
        assertFalse(registry.isVisible(first.getValue(QUEUE_CHILD_MESSAGE_TOOL_ID), activation))
        assertTrue(registry.isVisible(current, activation))

        // A different registration with this ID should survive withdrawal of the plugin's old token.
        assertTrue(registry.unregister(QUEUE_CHILD_MESSAGE_TOOL_ID))
        registry.register(current)
        val replacement = assertNotNull(registry.get(QUEUE_CHILD_MESSAGE_TOOL_ID))
        plugin.onUninstall()
        assertSame(replacement.registration, registry.all().single().registration)
        assertTrue(registry.isVisible(replacement, activation))
    }

    @Test
    fun `background contribution registration failure rolls back the whole activation`() {
        val h = BackgroundHarness()
        val registry = InMemoryToolDefinitionRegistry()
        val plugin = BackgroundSubagentPlugin(PluginKernel(), PluginToolContributions(registry), h.background)
        plugin.onEnable()
        val conflict = assertNotNull(registry.get(QUEUE_CHILD_MESSAGE_TOOL_ID))
        plugin.onDisable()
        registry.register(conflict)
        val replacement = assertNotNull(registry.get(QUEUE_CHILD_MESSAGE_TOOL_ID))

        assertFailsWith<IllegalStateException> { plugin.onEnable() }
        assertSame(replacement.registration, registry.all().single().registration)
        assertFailsWith<IllegalStateException> { h.background.states(h.context()) }
    }

    @Test
    fun `queued worker cannot start a turn after background activation retires`() {
        val worker = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            worker.submit { release.await() }
            val h = BackgroundHarness(executor = worker)
            val child = h.spawn()
            h.background.onDisable()
            h.background.onEnable()
            release.countDown()

            h.background.waitFor(h.context(), listOf(child.sessionId), 5_000)

            assertTrue(h.prompts.isEmpty())
            assertEquals(ChildRunState.FAILED, h.runStore.runOf(child.sessionId)?.state)
            assertTrue(h.runStore.runOf(child.sessionId)?.diagnostic.orEmpty().contains("activation was withdrawn"))
            assertNotNull(h.sessions.getSession(child.sessionId))
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun `background activation retirement keeps a completed in flight result and blocks further rounds`() {
        val h = BackgroundHarness()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val allowed = Collections.synchronizedList(mutableListOf<Boolean>())
        h.runTurn = { request ->
            val maySend = requireNotNull(request.maySendRound)
            allowed += maySend()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            allowed += maySend()
            ChildTurnOutcome("already requested model result", ToolLoopStop.COMPLETED)
        }
        val child = h.spawn()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            h.background.onDisable()
            h.background.onEnable()
        } finally {
            release.countDown()
        }
        val result = h.background.waitFor(h.context(), listOf(child.sessionId), 5_000).single()

        assertEquals(listOf(true, false), allowed)
        assertEquals(ChildRunState.COMPLETED, result.state)
        assertEquals("already requested model result", result.result?.text)
        assertEquals(ChildRunState.COMPLETED, h.runStore.runOf(child.sessionId)?.state)
    }

    @Test
    fun `spawn returns immediately while the child keeps running`() {
        val h = BackgroundHarness()
        h.gateEnabled = true

        val run = h.spawn()

        // The whole point: the parent has an id before the child has an answer.
        assertTrue(run.sessionId.isNotBlank())
        assertEquals(ChildRunState.RUNNING, run.state)
        assertNotNull(h.sessions.getSession(run.sessionId))
    }

    @Test
    fun `a settled child queues exactly one notice for the parent`() {
        val h = BackgroundHarness()
        val run = h.spawn("pricing", "find prices")

        h.background.waitFor(h.context(), listOf(run.sessionId), 5_000)
        val notices = h.background.pendingNotices(h.root.id)

        assertEquals(1, notices.size)
        assertEquals("pricing", notices.single().label)
        assertEquals(ChildRunState.COMPLETED, notices.single().state)
        assertTrue(notices.single().body!!.contains("answer find prices"))
    }

    @Test
    fun `acknowledging a notice removes it`() {
        val h = BackgroundHarness()
        val run = h.spawn()
        h.background.waitFor(h.context(), listOf(run.sessionId), 5_000)

        val notices = h.background.pendingNotices(h.root.id)
        h.background.acknowledgeNotices(h.root.id, notices.map { it.id })

        assertTrue(h.background.pendingNotices(h.root.id).isEmpty())
    }

    @Test
    fun `an unacknowledged notice survives until a turn reads it`() {
        val h = BackgroundHarness()
        h.spawn()
        h.background.waitFor(h.context(), emptyList(), 5_000)
        // Read twice: a turn that failed to start must not consume it, so pending is not a drain.
        assertEquals(1, h.background.pendingNotices(h.root.id).size)
        assertEquals(1, h.background.pendingNotices(h.root.id).size)
    }

    @Test
    fun `waitFor returns after a child settles rather than burning the full timeout`() {
        val h = BackgroundHarness()
        val run = h.spawn()
        val started = System.currentTimeMillis()

        h.background.waitFor(h.context(), listOf(run.sessionId), 5_000)

        val elapsed = System.currentTimeMillis() - started
        assertTrue(elapsed < 4_000, "wait took ${elapsed}ms; it should have returned when the child settled")
    }

    @Test
    fun `later child can settle first and release the wait`() {
        val h = BackgroundHarness()
        val slowGate = CountDownLatch(1)
        val fastGate = CountDownLatch(1)
        val started = CountDownLatch(2)
        h.outcome = { prompt ->
            started.countDown()
            (if (prompt == "slow") slowGate else fastGate).await(10, TimeUnit.SECONDS)
            "answer" to ToolLoopStop.COMPLETED
        }
        val slow = h.spawn(prompt = "slow")
        val fast = h.spawn(prompt = "fast")
        val waiter = Executors.newSingleThreadExecutor()
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS))
            val wait = waiter.submit<List<ChildRun>> {
                h.background.waitFor(h.context(), listOf(slow.sessionId, fast.sessionId), 5_000)
            }
            fastGate.countDown()
            val states = wait.get(3, TimeUnit.SECONDS).associateBy { it.sessionId }
            assertEquals(ChildRunState.RUNNING, states.getValue(slow.sessionId).state)
            assertEquals(ChildRunState.COMPLETED, states.getValue(fast.sessionId).state)
        } finally {
            slowGate.countDown()
            fastGate.countDown()
            waiter.shutdownNow()
        }
    }

    @Test
    fun `wait rejects foreign and unknown ids with the same error`() {
        val h = BackgroundHarness()
        val run = h.spawn()
        val other = h.context().copy(sessionId = h.sessions.createSession(WS, "other").id)
        val foreign = assertFailsWith<IllegalArgumentException> {
            h.background.waitFor(other, listOf(run.sessionId), 1_000)
        }
        val unknown = assertFailsWith<IllegalArgumentException> {
            h.background.waitFor(other, listOf("unknown"), 1_000)
        }
        assertEquals(unknown.message, foreign.message)
    }

    @Test
    fun `a closed in-flight child stays closed when its worker exits`() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val h = BackgroundHarness(executor = worker)
            val started = CountDownLatch(1)
            val gate = CountDownLatch(1)
            h.outcome = {
                started.countDown()
                gate.await(10, TimeUnit.SECONDS)
                "answer" to ToolLoopStop.COMPLETED
            }
            val child = h.spawn()
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertEquals(ChildRunState.CLOSED, h.background.close(h.context(), child.sessionId).state)
            worker.submit {}.get(3, TimeUnit.SECONDS)
            assertEquals(ChildRunState.CLOSED, h.runStore.runOf(child.sessionId)?.state)
            assertTrue(h.background.pendingNotices(h.root.id).isEmpty())
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun `host close validates parent and persists closed state`() {
        val h = BackgroundHarness()
        val child = h.spawn()
        val closed = h.background.closeFromHost(h.root.id, child.sessionId)
        assertEquals(ChildRunState.CLOSED, closed.state)
        assertEquals(ChildRunState.CLOSED, h.runStore.runOf(child.sessionId)?.state)
        val foreign = h.sessions.createSession(WS, "foreign")
        assertFailsWith<IllegalArgumentException> {
            h.background.closeFromHost(foreign.id, child.sessionId)
        }
    }

    @Test
    fun `waitFor honours the minimum wait so a tight poll loop cannot spin`() {
        val h = BackgroundHarness(limits = BackgroundLimits(minWaitMillis = 300, maxWaitMillis = 5_000, defaultWaitMillis = 300))
        h.gateEnabled = true
        val run = h.spawn()
        val started = System.currentTimeMillis()

        h.background.waitFor(h.context(), listOf(run.sessionId), 0)

        val elapsed = System.currentTimeMillis() - started
        assertTrue(elapsed >= 250, "wait returned after ${elapsed}ms, below the 300ms floor")
        h.gate.countDown()
    }

    @Test
    fun `the concurrency limit fails a spawn instead of queueing it`() {
        val h = BackgroundHarness(limits = BackgroundLimits(maxRunningChildren = 1, minWaitMillis = 50, maxWaitMillis = 2_000, defaultWaitMillis = 100))
        h.gateEnabled = true
        val first = h.spawn("first", "one")
        assertEquals(ChildRunState.RUNNING, first.state)

        // Give the first task time to take the only slot.
        Thread.sleep(150)
        val second = h.spawn("second", "two")

        assertEquals(ChildRunState.FAILED, second.state)
        assertTrue(
            second.diagnostic!!.contains("too many"),
            "expected the slot diagnosis, got: ${second.diagnostic}",
        )
        h.gate.countDown()
    }

    @Test
    fun `a refused admission creates no Session`() {
        val h = BackgroundHarness()
        // No model route on the context: admission must refuse before a child Session exists.
        val context = ToolInvocationContext(workspaceId = WS, sessionId = h.root.id)

        val run = h.background.spawn(ChildSpec(WS, h.root.id, "task", "do it"), context)

        assertEquals(ChildRunState.FAILED, run.state)
        assertTrue(run.sessionId.isBlank())
        assertTrue(h.sessions.listChildSessions(h.root.id).isEmpty())
    }

    @Test
    fun `closing a settled child marks it closed and frees future work`() {
        val h = BackgroundHarness()
        val run = h.spawn()
        h.background.waitFor(h.context(), listOf(run.sessionId), 5_000)

        val closed = h.background.close(h.context(), run.sessionId)

        assertEquals(ChildRunState.CLOSED, closed.state)
        assertEquals(ChildRunState.CLOSED, h.runStore.runOf(run.sessionId)?.state)
    }

    @Test
    fun `a closed child refuses further messages`() {
        val h = BackgroundHarness()
        val run = h.spawn()
        h.background.waitFor(h.context(), listOf(run.sessionId), 5_000)
        h.background.close(h.context(), run.sessionId)

        val failure = assertFailsWith<IllegalArgumentException> {
            h.background.send(h.context(), run.sessionId, "one more thing")
        }
        assertTrue(failure.message!!.contains("closed"))
    }

    @Test
    fun `send continues the existing child Session instead of creating a new one`() {
        val h = BackgroundHarness()
        val run = h.spawn("pricing", "first pass")
        h.background.waitFor(h.context(), listOf(run.sessionId), 5_000)

        val resumed = h.background.send(h.context(), run.sessionId, "second pass")
        h.background.waitFor(h.context(), listOf(run.sessionId), 5_000)

        assertEquals(run.sessionId, resumed.sessionId)
        assertEquals(1, h.sessions.listChildSessions(h.root.id).size)
        assertEquals(listOf("first pass", "second pass"), h.prompts.toList())
    }

    @Test
    fun `a running child cannot start a second turn`() {
        val h = BackgroundHarness()
        h.gateEnabled = true
        val run = h.spawn()

        val failure = assertFailsWith<IllegalStateException> {
            h.background.send(h.context(), run.sessionId, "steer")
        }
        assertTrue(failure.message!!.contains("still running"))
        h.gate.countDown()
    }

    @Test
    fun `queued tool messages reach the child's next round without a second turn`() {
        val h = BackgroundHarness()
        val dispatching = CountDownLatch(1)
        val finishDispatch = CountDownLatch(1)
        val finalRequest = mutableListOf<ModelMessage>()
        val registry = InMemoryToolDefinitionRegistry()
        BackgroundSubagentPlugin(PluginKernel(), PluginToolContributions(registry), h.background).onEnable()
        val loop = ToolLoopPlugin(limits = ToolLoopLimits(maxRounds = 1), parentMessages = h.runStore).apply { onEnable() }
        h.runTurn = { request ->
            loop.run(
                context = request.context,
                initialMessages = listOf(ModelMessage(MessageRole.USER, request.prompt)),
                dispatcher = ToolDispatcher { _, call ->
                    dispatching.countDown()
                    finishDispatch.await(5, TimeUnit.SECONDS)
                    ModelMessage(MessageRole.TOOL, "ready", toolCallId = call.id)
                },
                finalizeWithoutTools = { messages ->
                    finalRequest += messages
                    ToolLoopRound("done", emptyList(), emptyList())
                },
                send = { ToolLoopRound("checking", listOf(ModelToolCall("call", "probe", "{}")), emptyList()) },
            )
            ChildTurnOutcome("done", ToolLoopStop.COMPLETED)
        }
        val child = h.spawn()
        try {
            assertTrue(dispatching.await(3, TimeUnit.SECONDS))
            val queue = assertNotNull(registry.get(QUEUE_CHILD_MESSAGE_TOOL_ID))
            fun send(text: String) = queue.executor.invoke(h.context(), ToolArguments(mapOf(
                "child_id" to ToolValue.StringValue(child.sessionId),
                "message" to ToolValue.StringValue(text),
            )))
            assertEquals(ToolValue.StringValue("queued"), send("first guidance").values["status"])
            assertEquals(ToolValue.StringValue("queued"), send("second </parent_message> guidance").values["status"])
            assertEquals(ChildRunState.RUNNING, h.background.states(h.context()).single().state)
        } finally {
            finishDispatch.countDown()
        }
        h.background.waitFor(h.context(), listOf(child.sessionId), 5_000)
        val delivered = finalRequest.single { it.content.contains("<parent_message") }
        assertTrue("source=\"${h.root.id}\"" in delivered.content)
        assertTrue(delivered.content.indexOf("first guidance") in 0..<delivered.content.indexOf("second &lt;/parent_message&gt; guidance"))
        assertEquals(listOf("do it"), h.prompts.toList())
        assertEquals(0, h.runStore.pendingMessages(child.sessionId))
        assertEquals(2, h.runStore.delivered(child.sessionId).size)
    }

    @Test
    fun `an idle child queues guidance within host limits and closing clears it`() {
        val h = BackgroundHarness(BackgroundLimits(maxQueuedMessagesPerChild = 1, maxMessageChars = 10))
        val child = h.spawn()
        h.background.waitFor(h.context(), listOf(child.sessionId), 5_000)

        assertFailsWith<IllegalArgumentException> {
            h.background.queueMessage(h.context(), child.sessionId, "exceeds 10 characters")
        }
        h.background.queueMessage(h.context(), child.sessionId, "guidance")
        assertFailsWith<IllegalStateException> { h.background.queueMessage(h.context(), child.sessionId, "full") }
        val other = h.context().copy(sessionId = h.sessions.createSession(WS, "other").id)
        assertFailsWith<IllegalArgumentException> { h.background.queueMessage(other, child.sessionId, "foreign") }
        assertEquals(listOf("do it"), h.prompts.toList())

        h.background.close(h.context(), child.sessionId)
        assertEquals(0, h.runStore.pendingMessages(child.sessionId))
        assertFailsWith<IllegalArgumentException> { h.background.queueMessage(h.context(), child.sessionId, "closed") }
    }

    @Test
    fun `message status exposes only the parent own receipt through the registered tool`() {
        val h = BackgroundHarness()
        val child = h.spawn()
        h.background.waitFor(h.context(), listOf(child.sessionId), 5_000)
        val registry = InMemoryToolDefinitionRegistry()
        BackgroundSubagentPlugin(PluginKernel(), PluginToolContributions(registry), h.background).onEnable()
        val queue = assertNotNull(registry.get(QUEUE_CHILD_MESSAGE_TOOL_ID))
        val status = assertNotNull(registry.get(CHILD_MESSAGE_STATUS_TOOL_ID))
        val queued = queue.executor.invoke(h.context(), ToolArguments(mapOf(
            "child_id" to ToolValue.StringValue(child.sessionId),
            "message" to ToolValue.StringValue("private guidance"),
        )))
        val id = assertNotNull(queued.values["messageId"] as? ToolValue.StringValue)
        fun lookup(context: ToolInvocationContext = h.context(), messageId: ToolValue = id) =
            status.executor.invoke(context, ToolArguments(mapOf("child_id" to ToolValue.StringValue(child.sessionId), "message_id" to messageId)))

        val receipt = lookup()
        assertEquals(ToolValue.StringValue("queued"), receipt.values["status"])
        assertEquals(setOf("ok", "status", "childId", "messageId"), receipt.values.keys)
        assertTrue(receipt.metadata.isEmpty())
        val foreign = h.context().copy(sessionId = h.sessions.createSession(WS, "other").id)
        assertEquals(lookup(messageId = ToolValue.StringValue("999")).values, lookup(foreign).values)
        assertEquals(ToolValue.StringValue("invalid_arguments"), lookup(messageId = ToolValue.StringValue("+1")).values["error"])

        val input = h.sessions.messages(child.sessionId).single()
        val claim = assertNotNull(h.runStore.claim(child.sessionId, input.id, 1))
        assertEquals(ToolValue.StringValue("delivering"), lookup().values["status"])
        h.runStore.settle(claim, delivered = true)
        assertEquals(ToolValue.StringValue("delivered"), lookup().values["status"])
    }

    @Test
    fun `follow up tool resumes a persisted child after process restart`() {
        val h = BackgroundHarness()
        val child = h.spawn(prompt = "initial work")
        h.background.waitFor(h.context(), listOf(child.sessionId), 5_000)
        val restored = BackgroundSubagentRuntime(h.runtime, h.runStore, h.runStore).apply { onEnable() }
        val registry = InMemoryToolDefinitionRegistry()
        BackgroundSubagentPlugin(PluginKernel(), PluginToolContributions(registry), restored).onEnable()
        val followUp = assertNotNull(registry.get(SEND_CHILD_TOOL_ID))
        val result = followUp.executor.invoke(h.context(), ToolArguments(mapOf(
            "child_id" to ToolValue.StringValue(child.sessionId),
            "message" to ToolValue.StringValue("continue it"),
        )))
        assertEquals(ToolValue.StringValue(child.sessionId), result.values["childId"])
        restored.waitFor(h.context(), listOf(child.sessionId), 5_000)
        assertEquals(listOf("initial work", "continue it"), h.prompts.toList())
        assertEquals(1, h.sessions.listChildSessions(h.root.id).size)
    }

    @Test
    fun `a recovered preset child cannot resume with the ordinary tool policy`() {
        val h = BackgroundHarness()
        val child = h.sessions.createChildSession(WS, h.root.id, "previous work", SessionKind.SUBAGENT, 1)
        h.sessions.appendMessage(child.id, MessageRole.USER, "first", """{"subagent_preset_id":"example.review"}""")
        h.runStore.put(AgentRunRecord(child.id, h.root.id, "previous work", ChildRunState.COMPLETED, 1L))

        val error = assertFailsWith<IllegalStateException> { h.background.send(h.context(), child.id, "continue") }

        assertTrue(error.message.orEmpty().contains("original tool policy"))
        assertEquals(ChildRunState.COMPLETED, h.runStore.runOf(child.id)?.state)
        assertTrue(h.prompts.isEmpty())
    }

    @Test
    fun `acknowledging an old attempt leaves the child's follow up notice pending`() {
        val h = BackgroundHarness()
        val child = h.spawn(prompt = "first")
        h.background.waitFor(h.context(), listOf(child.sessionId), 5_000)
        val first = h.background.pendingNotices(h.root.id).single()
        h.background.send(h.context(), child.sessionId, "second")
        h.background.waitFor(h.context(), listOf(child.sessionId), 5_000)

        h.background.acknowledgeNotices(h.root.id, listOf(first.id))

        assertEquals("answer second", h.background.pendingNotices(h.root.id).single().body)
    }

    @Test
    fun `one conversation cannot close another's child`() {
        val h = BackgroundHarness()
        val other = h.sessions.createSession(WS, "other")
        val run = h.spawn()
        h.background.waitFor(h.context(), listOf(run.sessionId), 5_000)

        val otherContext = h.context().copy(sessionId = other.id)
        assertFailsWith<IllegalArgumentException> { h.background.close(otherContext, run.sessionId) }
    }

    @Test
    fun `states reports a child this process never started`() {
        val h = BackgroundHarness()
        // A row from a previous process: durable, with no live run.
        h.runStore.put(
            AgentRunRecord("old-child", h.root.id, "from before", ChildRunState.COMPLETED, 1L),
        )

        val states = h.background.states(h.context())

        assertEquals(ChildRunState.COMPLETED, states.single { it.sessionId == "old-child" }.state)
    }

    @Test
    fun `a run left RUNNING by a dead process is aborted and reported`() {
        val h = BackgroundHarness()
        h.runStore.put(
            AgentRunRecord("killed-child", h.root.id, "interrupted", ChildRunState.RUNNING, 1L),
        )

        val abandoned = h.background.recoverAbandonedRuns()

        assertEquals(listOf("killed-child"), abandoned.map { it.sessionId })
        assertEquals(ChildRunState.ABORTED, h.runStore.runOf("killed-child")?.state)
        // And the parent learns about it, instead of waiting forever.
        val notice = h.background.pendingNotices(h.root.id).single()
        assertEquals(ChildRunState.ABORTED, notice.state)
        assertTrue(notice.summary.contains("did not finish"))
    }

    @Test
    fun `a failed child is reported as FAILED with its diagnostic`() {
        val h = BackgroundHarness()
        h.outcome = { _ -> "half an answer" to ToolLoopStop.ROUND_LIMIT }
        val run = h.spawn()
        h.background.waitFor(h.context(), listOf(run.sessionId), 5_000)

        val state = h.background.states(h.context()).single { it.sessionId == run.sessionId }

        assertEquals(ChildRunState.FAILED, state.state)
    }

    @Test
    fun `notices are exposed per parent conversation`() {
        val h = BackgroundHarness()
        val other = h.sessions.createSession(WS, "other")
        val run = h.spawn()
        h.background.waitFor(h.context(), listOf(run.sessionId), 5_000)

        assertEquals(1, h.background.pendingNotices(h.root.id).size)
        assertTrue(h.background.pendingNotices(other.id).isEmpty())
    }

    @Test
    fun `a fresh runtime rehydrates an unacknowledged terminal notice`() {
        val h = BackgroundHarness()
        val run = h.spawn()
        h.background.waitFor(h.context(), listOf(run.sessionId), 5_000)
        val first = h.background.pendingNotices(h.root.id).single()

        val restored = BackgroundSubagentRuntime(h.runtime, h.runStore, h.runStore).apply { onEnable() }

        assertEquals(first.id, restored.pendingNotices(h.root.id).single().id)
    }

    @Test
    fun `only a released child may be dropped from memory`() {
        val h = BackgroundHarness()
        val run = h.spawn()
        h.background.waitFor(h.context(), listOf(run.sessionId), 5_000)

        // Settled but still open: the parent may continue it, so it must stay addressable.
        assertTrue(!h.background.isForgettable(run.sessionId))
        assertTrue(!h.background.forget(run.sessionId))

        h.background.close(h.context(), run.sessionId)

        // Released: its retained result text can go. The database row is untouched, so the
        // transcript still opens — that is the whole point of evicting memory rather than state.
        assertTrue(h.background.isForgettable(run.sessionId))
        assertTrue(h.background.forget(run.sessionId))
        assertTrue(!h.background.forget(run.sessionId))
        assertNotNull(h.sessions.getSession(run.sessionId))
    }
}
