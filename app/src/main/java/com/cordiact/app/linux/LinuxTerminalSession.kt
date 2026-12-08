package com.cordiact.app.linux

import com.cordiact.core.jobs.JobHandle
import com.cordiact.core.jobs.JobHeartbeats
import com.cordiact.core.jobs.JobKind
import com.cordiact.core.jobs.JobRegistry
import com.cordiact.core.jobs.JobSpec
import com.cordiact.core.jobs.JobState
import com.cordiact.core.jobs.JobSurvival
import com.cordiact.core.jobs.LinuxJobOrigin
import com.cordiact.core.linux.LinuxPtyExit
import com.cordiact.core.linux.LinuxPtyHandle
import com.cordiact.core.linux.LinuxPtySpec
import com.cordiact.core.linux.LinuxRuntimeSession
import com.cordiact.core.linux.LinuxSignal
import com.cordiact.core.linux.LinuxWorkspace
import com.cordiact.core.linux.LinuxWorkspaceRuntime

/** Holds a workspace reservation and one durable receipt for the foreground shell. */
internal class LinuxTerminalSession private constructor(
    val terminal: LinuxPtyHandle,
    private val runtimeSession: LinuxRuntimeSession,
    private val catalog: LinuxWorkspaceCatalog,
    private val job: JobHandle,
) : AutoCloseable {
    private val heartbeat = JobHeartbeats.start(job)
    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        heartbeat.close()
        val requestedStop = runCatching { terminal.exit == null && !terminal.resourceLimitExceeded }.getOrDefault(false)
        val stopped = runCatching { runtimeSession.stop() }.isSuccess
        val exit = runCatching { terminal.exit }.getOrNull()
        val state = when {
            !stopped || exit == null || exit == LinuxPtyExit.Unknown -> JobState.UNKNOWN
            requestedStop || job.snapshot.state == JobState.STOPPING -> JobState.CANCELLED
            terminal.resourceLimitExceeded -> JobState.FAILED
            exit == LinuxPtyExit.Exited(0) -> JobState.SUCCEEDED
            else -> JobState.FAILED
        }
        try {
            // The shell transcript may include secrets. Only the process receipt is persisted.
            if (!job.snapshot.isTerminal) {
                job.settle(
                    state,
                    exitCode = (exit as? LinuxPtyExit.Exited)?.code,
                    diagnostic = when {
                        state == JobState.UNKNOWN -> "Linux terminal termination could not be confirmed"
                        terminal.resourceLimitExceeded -> "Linux workspace resource limit exceeded"
                        else -> null
                    },
                    signal = when ((exit as? LinuxPtyExit.Signaled)?.number) {
                        1 -> LinuxSignal.HUP
                        2 -> LinuxSignal.INT
                        9 -> LinuxSignal.KILL
                        15 -> LinuxSignal.TERM
                        else -> null
                    },
                )
            }
        } finally {
            catalog.finishRun(runtimeSession.workspaceId, runtimeSession.id, if (job.snapshot.isTerminal) job.snapshot.state else JobState.UNKNOWN)
        }
    }

    companion object {
        fun open(
            runtime: LinuxWorkspaceRuntime,
            catalog: LinuxWorkspaceCatalog,
            jobs: JobRegistry,
            workspace: LinuxWorkspace,
            ownerSessionId: String,
            spec: LinuxPtySpec,
            canStart: () -> Boolean,
        ): LinuxTerminalSession {
            check(canStart()) { "Linux terminal is unavailable for the current session" }
            val session = runtime.start(workspace)
            var job: JobHandle? = null
            var dispatching = false
            try {
                catalog.beginRun(workspace, session.id)
                job = jobs.start(JobSpec(
                    kind = JobKind.LINUX,
                    survival = JobSurvival.PROCESS_LOCAL,
                    label = "linux-terminal:${workspace.id}",
                    ownerSessionId = ownerSessionId,
                    linuxOrigin = LinuxJobOrigin(
                        workspace.id, session.kind, session.id, workspace.profile.rootfs.sha256, spec.argv, spec.cwd,
                    ),
                    cancel = { session.stop() },
                ))
                check(canStart() && job.snapshot.state != JobState.STOPPING) { "Linux terminal start was cancelled" }
                dispatching = true
                return LinuxTerminalSession(session.openPty(spec), session, catalog, job)
            } catch (failure: Exception) {
                val stopped = runCatching { session.stop() }.isSuccess
                val state = if (!stopped || dispatching) JobState.UNKNOWN else JobState.FAILED
                try {
                    job?.settle(state, diagnostic = "Linux terminal could not start")
                } finally {
                    catalog.finishRun(workspace.id, session.id, state)
                }
                throw failure
            }
        }
    }
}
