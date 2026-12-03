package com.cordiact.subagent

import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.conversation.TurnNotice
import com.cordiact.core.conversation.TurnNoticeSource
import com.cordiact.core.inbox.ParentAgentInbox
import com.cordiact.core.inbox.ParentMessageStatus
import com.cordiact.core.plugin.PackageAgentContributions
import com.cordiact.core.subagent.AgentRunRecord
import com.cordiact.core.subagent.AgentRunStore
import com.cordiact.core.subagent.BackgroundLimits
import com.cordiact.core.subagent.BackgroundSubagentService
import com.cordiact.core.subagent.ChildNotice
import com.cordiact.core.subagent.ChildResult
import com.cordiact.core.subagent.ChildRun
import com.cordiact.core.subagent.ChildRunState
import com.cordiact.core.subagent.ChildSpec
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.toolloop.ToolLoopStop
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Background delegation: same admission as [SubagentRuntime], different waiting.
 *
 * Three things make this different from `delegate_task` rather than a flag on it:
 *
 * 1. **A run outlives the turn that started it.** It therefore needs its own wall clock, its own
 *    concurrency budget, and durable bookkeeping — a run killed with the process must be
 *    discoverable afterwards, or the parent waits forever.
 * 2. **Results reach the parent at two points, not by interruption.** A settled child queues a
 *    notice that the parent's *next* turn reads, and `onReportQueued` lets the host also hand the
 *    same report to a tool loop that is already running, at its next round boundary. A model
 *    request in flight is never interrupted.
 * 3. **A finished child stays addressable.** Settlement releases its execution slot. Closing
 *    the child prevents further turns while preserving its transcript.
 */
class BackgroundSubagentRuntime(
    private val runtime: SubagentRuntime,
    private val runs: AgentRunStore,
    private val parentMessages: ParentAgentInbox,
    internal val limits: BackgroundLimits = BackgroundLimits(),
    private val clockMillis: () -> Long = System::currentTimeMillis,
    /**
     * Called the moment a child's report is queued, before any parent turn reads it.
     *
     * This is what lets the host deliver a report *inside* a running turn instead of only at the
     * head of the next one, and decide whether an idle Session should be woken.
     */
    private val onReportQueued: ((ChildNotice) -> Unit)? = null,
    /** Projects active child runs onto the host's foreground execution/notification surface. */
    private val onPresenceChanged: ((Set<String>) -> Unit)? = null,
    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "cordiact-subagent-bg").apply { isDaemon = true }
    },
) : BackgroundSubagentService, TurnNoticeSource {

    @Volatile
    private var activation: Any? = null

    private val enabled: Boolean get() = activation != null

    internal fun onEnable() {
        completionLock.withLock { if (activation == null) activation = Any() }
        // Rehydrate terminal reports produced by a previous process before any parent turn can
        // inspect this source. The durable outbox makes this idempotent by notice id.
        runs.pendingNotices().forEach(::enqueue)
    }

    internal fun onDisable() {
        completionLock.withLock {
            activation = null
            completionChanged.signalAll()
        }
        publishPresence()
    }

    /** In-flight work for this process only; the durable record is what survives a restart. */
    private class LiveRun(
        record: AgentRunRecord,
        val preset: PackageAgentContributions.SubagentPreset? = null,
        var needsRecovery: Boolean = false,
    ) {
        val childSessionId = record.sessionId
        val label = record.label
        val parentSessionId = record.parentSessionId
        val startedAtMillis = record.startedAtMillis
        @Volatile var result: ChildResult? = null
        @Volatile var diagnostic = record.diagnostic
        @Volatile var closed = record.state == ChildRunState.CLOSED
        var worker: Thread? = null // guarded by the run monitor
        @Volatile var completion = TurnCompletion(settled = record.state != ChildRunState.RUNNING)

        @Volatile var state = record.state
    }

    private class TurnCompletion(@Volatile var settled: Boolean = false) {
        val id: UUID = UUID.randomUUID()
    }

    private val live = ConcurrentHashMap<String, LiveRun>()
    private val completionLock = ReentrantLock()
    private val completionChanged = completionLock.newCondition()

    /** Notices the parent has not been told yet, keyed by parent Session. */
    private val pending = ConcurrentHashMap<String, MutableList<ChildNotice>>()

    /** Bounds the children actually running, not the ones merely still open. */
    private val slots = Semaphore(limits.maxRunningChildren, true)

    override fun spawn(spec: ChildSpec, parent: ToolInvocationContext): ChildRun {
        val acceptedActivation = checkNotNull(activation) { "Background delegation is not enabled" }
        val parentSessionId = parent.sessionId
            ?: error("Delegation requires a calling Session")

        // Admission is synchronous: the parent needs an id it can hold on to, even if the run
        // never produces an answer. A child that cannot be admitted therefore fails here, before
        // anything is queued.
        val admission = runtime.admit(spec.copy(kind = SessionKind.SUBAGENT), parent)
        if (admission is SubagentRuntime.Admission.Refused) {
            val record = AgentRunRecord(
                sessionId = "",
                parentSessionId = parentSessionId,
                label = spec.label,
                state = ChildRunState.FAILED,
                startedAtMillis = clockMillis(),
                diagnostic = admission.reason,
            )
            return ChildRun(
                sessionId = "",
                parentSessionId = parentSessionId,
                label = spec.label,
                state = ChildRunState.FAILED,
                diagnostic = admission.reason,
                startedAtMillis = record.startedAtMillis,
            )
        }
        val admitted = (admission as SubagentRuntime.Admission.Admitted).child

        // The slot is taken here, on the caller's thread, not inside the task: a spawn that
        // cannot run must fail while the parent can still react, rather than queue behind work
        // whose duration nobody knows.
        if (!slots.tryAcquire()) {
            val diagnostic = "too many delegated tasks are already running " +
                "(max ${limits.maxRunningChildren}); wait for one, or close it"
            runs.put(
                AgentRunRecord(
                    sessionId = admitted.sessionId,
                    parentSessionId = parentSessionId,
                    label = admitted.label,
                    state = ChildRunState.FAILED,
                    startedAtMillis = clockMillis(),
                    diagnostic = diagnostic,
                ),
            )
            return ChildRun(
                sessionId = admitted.sessionId,
                parentSessionId = parentSessionId,
                label = admitted.label,
                state = ChildRunState.FAILED,
                diagnostic = diagnostic,
                startedAtMillis = clockMillis(),
            )
        }

        val record = AgentRunRecord(
            sessionId = admitted.sessionId,
            parentSessionId = parentSessionId,
            label = admitted.label,
            state = ChildRunState.RUNNING,
            startedAtMillis = clockMillis(),
        )
        try {
            runs.put(record)
        } catch (failure: Exception) {
            slots.release()
            throw failure
        }
        val run = LiveRun(record, admitted.preset)
        live[admitted.sessionId] = run
        publishPresence()

        // The worker owns the slot until its turn finishes.
        submit(run, admitted, acceptedActivation)
        return describe(run)
    }

    /**
     * Runs one child turn and records what happened.
     *
     * Shared by spawn and send so both settle identically: a failure path that only one of them
     * knew about would leave a run looking RUNNING forever.
     */
    private fun submit(run: LiveRun, admitted: SubagentRuntime.AdmittedChild, acceptedActivation: Any) {
        val completion = run.completion
        try {
            executor.execute { runToSettle(run, admitted, completion, acceptedActivation) }
        } catch (_: RejectedExecutionException) {
            try {
                settle(run, null, "The delegated worker is unavailable")
            } finally {
                finish(completion)
            }
        }
    }

    private fun runToSettle(
        run: LiveRun,
        admitted: SubagentRuntime.AdmittedChild,
        completion: TurnCompletion,
        acceptedActivation: Any,
    ) {
        var watchdog: Thread? = null
        try {
            synchronized(run) {
                if (run.closed) return
                run.worker = Thread.currentThread()
            }
            watchdog = Thread {
                val delay = (clockMillis() + limits.runTimeoutMillis - clockMillis()).coerceAtLeast(1)
                try {
                    Thread.sleep(delay)
                    synchronized(run) { if (!run.completion.settled) run.worker?.interrupt() }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }.apply { isDaemon = true; name = "cordiact-subagent-watchdog"; start() }
            val result = runtime.execute(admitted, clockMillis() + limits.runTimeoutMillis) {
                activation === acceptedActivation && !run.closed
            }
            settle(run, result, null)
        } catch (_: InterruptedException) {
            settle(run, null, "The run was interrupted")
            Thread.currentThread().interrupt()
        } catch (failure: Exception) {
            settle(run, null, failure.message ?: "The delegated turn failed")
        } finally {
            runCatching { watchdog?.interrupt() }
            synchronized(run) { run.worker = null }
            finish(completion)
        }
    }

    private fun settle(run: LiveRun, result: ChildResult?, diagnostic: String?) {
        val notice = synchronized(run) {
            if (run.closed) return
            run.result = result
            run.state = if (result?.stop == ToolLoopStop.COMPLETED) ChildRunState.COMPLETED else ChildRunState.FAILED
            run.diagnostic = diagnostic
            val notice = completionNotice(run, result)
            runs.updateState(
                run.childSessionId,
                run.state,
                (diagnostic ?: result?.text).takeIf { run.state == ChildRunState.FAILED },
                notice,
            )
            notice
        }
        enqueue(notice)
        publishPresence()
    }

    private fun finish(completion: TurnCompletion) {
        slots.release()
        signalSettled(completion)
    }

    private fun signalSettled(completion: TurnCompletion) = completionLock.withLock {
        completion.settled = true
        completionChanged.signalAll()
    }

    override fun waitFor(
        parent: ToolInvocationContext,
        childIds: List<String>,
        timeoutMillis: Long,
    ): List<ChildRun> {
        check(enabled) { "Background delegation is not enabled" }
        require(runtime.ownsActiveSession(parent)) { "Waiting requires a live session in this workspace" }
        val children = states(parent)
        val ownAttempts = children.associate { child ->
            child.sessionId to live[child.sessionId]?.takeUnless { it.closed }?.completion
        }
        val attempts = if (childIds.isEmpty()) {
            ownAttempts.values.filter { it?.settled == false }
        } else {
            require(childIds.all { it in ownAttempts }) { "Cannot wait for an unknown child" }
            childIds.distinct().map { ownAttempts[it] }
        }
        if (attempts.isNotEmpty() && attempts.all { it != null }) {
            val timeout = timeoutMillis.coerceIn(limits.minWaitMillis, limits.maxWaitMillis)
            completionLock.withLock {
                var remaining = TimeUnit.MILLISECONDS.toNanos(timeout)
                while (enabled && remaining > 0 && attempts.none { it?.settled == true }) {
                    remaining = completionChanged.awaitNanos(remaining)
                }
            }
        }
        return states(parent)
    }

    override fun states(parent: ToolInvocationContext): List<ChildRun> {
        check(enabled) { "Background delegation is not enabled" }
        require(runtime.ownsActiveSession(parent)) { "Listing requires a live session in this workspace" }
        val parentSessionId = checkNotNull(parent.sessionId)

        // Durable rows first: they cover children this process never started (an earlier process
        // finished or abandoned them), which the in-memory map cannot know about.
        val durable = runs.runsOf(parentSessionId).associateBy { it.sessionId }
        val ordered = linkedMapOf<String, ChildRun>()
        durable.forEach { (sessionId, record) ->
            ordered[sessionId] = ChildRun(
                sessionId = sessionId,
                parentSessionId = parentSessionId,
                label = record.label,
                state = record.state,
                result = live[sessionId]?.result,
                startedAtMillis = record.startedAtMillis,
                diagnostic = record.diagnostic,
            )
        }
        live.values.filter { it.parentSessionId == parentSessionId }.forEach { run ->
            ordered[run.childSessionId] = describe(run)
        }
        return ordered.values.toList()
    }

    override fun close(parent: ToolInvocationContext, childId: String): ChildRun {
        val run = ownedRun(parent, childId)
        return closeRun(run)
    }

    /** Host-owned cancellation used by the foreground Cordi task surface. */
    fun closeFromHost(parentSessionId: String, childId: String): ChildRun {
        val record = runs.runOf(childId) ?: throw IllegalArgumentException("Unknown child")
        require(record.parentSessionId == parentSessionId) { "Child belongs to another parent" }
        val run = live[childId]
        if (run == null) {
            runs.updateState(childId, ChildRunState.CLOSED)
            return ChildRun(childId, parentSessionId, record.label, ChildRunState.CLOSED, startedAtMillis = record.startedAtMillis)
        }
        return closeRun(run)
    }

    private fun closeRun(run: LiveRun): ChildRun {
        return synchronized(run) {
            if (!run.closed) {
                runs.updateState(run.childSessionId, ChildRunState.CLOSED)
                if (run.state == ChildRunState.RUNNING) run.worker?.interrupt()
                run.closed = true
                run.state = ChildRunState.CLOSED
                signalSettled(run.completion)
            }
            publishPresence()
            describe(run)
        }
    }

    /**
     * Drops a released child's retained result from memory.
     *
     * A run keeps its result text (up to `maxResultChars`) for as long as the process lives, even
     * after the parent closed it. Only a closed run may be forgotten: an open child can still be
     * continued, and dropping it would turn "continue this child" into "that child never existed".
     *
     * The database record is untouched, so the transcript still opens.
     */
    fun forget(childSessionId: String): Boolean {
        val run = live[childSessionId] ?: return false
        if (!run.closed) return false
        return live.remove(childSessionId) != null
    }

    /** Whether [forget] would succeed right now; used by the residency policy. */
    fun isForgettable(childSessionId: String): Boolean = live[childSessionId]?.closed == true

    override fun send(parent: ToolInvocationContext, childId: String, message: String): ChildRun {
        val acceptedActivation = checkNotNull(activation) { "Background delegation is not enabled" }
        val text = validateMessage(message)
        val run = ownedRun(parent, childId)
        return synchronized(run) {
            require(!run.closed) { "Child $childId was closed and no longer accepts messages" }
            check(run.state != ChildRunState.RUNNING && run.completion.settled) {
                "Child $childId is still running; queue a message or wait for it to finish"
            }
            val admission = runtime.admitExisting(childId, text, parent, run.preset, run.needsRecovery)
            if (admission is SubagentRuntime.Admission.Refused) throw IllegalStateException(admission.reason)
            check(slots.tryAcquire()) {
                "too many delegated tasks are already running (max ${limits.maxRunningChildren})"
            }
            try {
                runs.updateState(childId, ChildRunState.RUNNING)
            } catch (failure: Exception) {
                slots.release()
                throw failure
            }
            run.result = null
            run.diagnostic = null
            run.needsRecovery = false
            run.completion = TurnCompletion()
            run.state = ChildRunState.RUNNING
            submit(run, (admission as SubagentRuntime.Admission.Admitted).child, acceptedActivation)
            publishPresence()
            describe(run)
        }
    }

    override fun queueMessage(parent: ToolInvocationContext, childId: String, message: String): Long {
        val text = validateMessage(message)
        val run = ownedRun(parent, childId)
        return synchronized(run) {
            require(!run.closed) { "Child $childId was closed and no longer accepts messages" }
            require(runtime.ownsActiveChild(parent, childId)) { "Unknown child" }
            parentMessages.enqueue(
                workspaceId = parent.workspaceId,
                senderSessionId = run.parentSessionId,
                childSessionId = childId,
                message = text,
                createdAtMillis = clockMillis(),
                maxPending = limits.maxQueuedMessagesPerChild,
            )
        }
    }

    override fun messageStatus(parent: ToolInvocationContext, childId: String, messageId: Long): ParentMessageStatus? {
        check(enabled) { "Background delegation is not enabled" }
        val parentSessionId = parent.sessionId ?: return null
        if (!runtime.ownsActiveSession(parent) || !runtime.ownsActiveChild(parent, childId)) return null
        return parentMessages.messageStatus(parent.workspaceId, parentSessionId, childId, messageId)
    }

    private fun validateMessage(message: String): String = message.trim().also {
        require(it.isNotEmpty() && it.length <= limits.maxMessageChars) {
            "Message must contain 1 to ${limits.maxMessageChars} characters"
        }
    }

    override fun pendingNotices(parentSessionId: String): List<ChildNotice> =
        synchronized(pending) { pending[parentSessionId]?.toList().orEmpty() }

    override fun acknowledgeNotices(parentSessionId: String, ids: List<String>) {
        if (ids.isEmpty()) return
        runs.acknowledgeNotices(parentSessionId, ids)
        synchronized(pending) {
            pending[parentSessionId]?.removeAll { it.id in ids }
            if (pending[parentSessionId]?.isEmpty() == true) pending.remove(parentSessionId)
        }
    }

    override fun recoverAbandonedRuns(): List<AgentRunRecord> {
        val abandoned = runs.abortRunning()
        // The durable store includes both newly-aborted runs and terminal runs whose notice was
        // queued by a previous process but never acknowledged by a parent turn.
        runs.pendingNotices().forEach(::enqueue)
        return abandoned
    }

    // --- TurnNoticeSource: how a settled child reaches the parent's next turn ---

    override fun pending(sessionId: String): List<TurnNotice> =
        pendingNotices(sessionId).map { notice ->
            TurnNotice(
                id = notice.id,
                heading = notice.summary,
                body = notice.body,
            )
        }

    override fun acknowledge(sessionId: String, ids: List<String>) = acknowledgeNotices(sessionId, ids)

    // --- internals ---

    private fun describe(run: LiveRun) = ChildRun(
        sessionId = run.childSessionId,
        parentSessionId = run.parentSessionId,
        label = run.label,
        state = run.state,
        result = run.result,
        startedAtMillis = run.startedAtMillis,
        diagnostic = run.diagnostic,
    )

    private fun ownedRun(parent: ToolInvocationContext, childId: String): LiveRun {
        check(enabled) { "Background delegation is not enabled" }
        require(runtime.ownsActiveSession(parent)) { "This action requires a live session in this workspace" }
        return live.computeIfAbsent(childId) {
            val record = runs.runOf(childId)?.takeIf { it.parentSessionId == parent.sessionId }
                ?: throw IllegalArgumentException("Unknown child")
            check(record.state != ChildRunState.RUNNING) { "The child's interrupted turn has not been recovered" }
            LiveRun(record, needsRecovery = true)
        }.also { run ->
            require(run.parentSessionId == parent.sessionId) { "Unknown child" }
        }
    }

    private fun completionNotice(run: LiveRun, result: ChildResult?): ChildNotice {
        val summary = when (run.state) {
            ChildRunState.COMPLETED -> "Delegated task \"${run.label}\" finished."
            ChildRunState.FAILED -> "Delegated task \"${run.label}\" failed."
            else -> "Delegated task \"${run.label}\" ended (${run.state})."
        }
        return ChildNotice(
            id = "${run.childSessionId}:${run.completion.id}",
            parentSessionId = run.parentSessionId,
            childSessionId = run.childSessionId,
            label = run.label,
            state = run.state,
            summary = summary,
            body = result?.text ?: run.diagnostic,
        )
    }

    private fun enqueue(notice: ChildNotice) {
        val added = synchronized(pending) {
            val list = pending.getOrPut(notice.parentSessionId) { mutableListOf() }
            if (list.any { it.id == notice.id }) false else {
                list += notice
                true
            }
        }
        if (!added) return
        // Outside the lock: the host may start a turn from here, and that must not run while the
        // queue is held.
        runCatching { onReportQueued?.invoke(notice) }
    }

    private fun publishPresence() {
        onPresenceChanged?.invoke(
            live.values.filter { it.state == ChildRunState.RUNNING && !it.closed }
                .map { it.childSessionId }.toSet(),
        )
    }
}
