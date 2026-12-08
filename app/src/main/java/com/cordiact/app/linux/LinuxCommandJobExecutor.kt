package com.cordiact.app.linux

import android.util.Log
import com.cordiact.core.jobs.JobHandle
import com.cordiact.core.jobs.JobHeartbeats
import com.cordiact.core.jobs.JobKind
import com.cordiact.core.jobs.JobRegistry
import com.cordiact.core.jobs.JobSnapshot
import com.cordiact.core.jobs.JobSpec
import com.cordiact.core.jobs.JobState
import com.cordiact.core.jobs.JobSurvival
import com.cordiact.core.jobs.LinuxJobOrigin
import com.cordiact.core.jobs.LinuxJobOperation
import com.cordiact.core.linux.LinuxCommandSpec
import com.cordiact.core.linux.LinuxExecResult
import com.cordiact.core.linux.LinuxRuntimeSession
import com.cordiact.core.linux.LinuxWorkspace
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Bridges Linux commands into the existing durable JobRegistry lifecycle. */
internal class LinuxCommandJobExecutor(
    private val jobs: JobRegistry,
    private val executor: Executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "cordiact-linux-job").apply { isDaemon = true }
    },
) {
    fun submit(
        workspace: LinuxWorkspace,
        ownerSessionId: String,
        session: LinuxRuntimeSession,
        command: LinuxCommandSpec,
        onStopped: (JobState) -> Unit,
        operation: LinuxJobOperation = LinuxJobOperation.COMMAND,
        background: Boolean = false,
        projectId: String? = null,
        projectCwd: String? = null,
    ): JobHandle {
        val run = Command(workspace, ownerSessionId, session, command, onStopped, operation, background, projectId, projectCwd)
        try {
            executor.execute {
                try {
                    run.execute()
                } catch (failure: Exception) {
                    Log.e("LinuxCommandJobExecutor", "Could not finish job ${run.handle.id}: ${failure.javaClass.simpleName}")
                }
            }
        } catch (failure: java.util.concurrent.RejectedExecutionException) {
            run.rejected()
            throw failure
        }
        return run.handle
    }

    fun execute(
        workspace: LinuxWorkspace,
        ownerSessionId: String,
        session: LinuxRuntimeSession,
        command: LinuxCommandSpec,
        onStopped: (JobState) -> Unit,
        operation: LinuxJobOperation = LinuxJobOperation.COMMAND,
        background: Boolean = false,
        projectId: String? = null,
        projectCwd: String? = null,
    ): Receipt {
        val run = Command(workspace, ownerSessionId, session, command, onStopped, operation, background, projectId, projectCwd)
        val result = run.execute()
        return Receipt(run.handle.snapshot, result)
    }

    data class Receipt(val job: JobSnapshot, val result: LinuxExecResult?)

    private inner class Command(
        workspace: LinuxWorkspace,
        ownerSessionId: String,
        private val session: LinuxRuntimeSession,
        private val command: LinuxCommandSpec,
        private val onStopped: (JobState) -> Unit,
        private val operation: LinuxJobOperation,
        private val background: Boolean,
        private val projectId: String?,
        private val projectCwd: String?,
    ) {
        val handle = try {
            require(workspace.id == session.workspaceId && workspace.profile.runtime == session.kind) {
                "Linux session does not belong to this workspace"
            }
            jobs.start(JobSpec(
                kind = JobKind.LINUX,
                survival = JobSurvival.PROCESS_LOCAL,
                label = "linux:${operation.name.lowercase()}:${workspace.id}",
                ownerSessionId = ownerSessionId,
                outputLimitBytes = command.maxOutputBytes,
                linuxOrigin = LinuxJobOrigin(
                    workspace.id, session.kind, session.id, workspace.profile.rootfs.sha256, command.argv, command.cwd, operation, background,
                    projectId, projectCwd,
                ),
                cancel = { session.stop() },
            ))
        } catch (failure: Exception) {
            onStopped(if (runCatching { session.stop() }.isSuccess) JobState.FAILED else JobState.UNKNOWN)
            throw failure
        }

        fun execute(): LinuxExecResult? {
            val entered = handle.snapshot.state != JobState.STOPPING
            var result: LinuxExecResult? = null
            var interrupted = false
            try {
                if (entered) {
                    result = JobHeartbeats.start(handle).use { session.execute(command) }
                        .takeIf { it.runtimeSessionId == session.id }
                }
            } catch (_: InterruptedException) {
                interrupted = true
            } catch (_: Exception) {
                // The launcher can fail after dispatch. Only an observed result proves the outcome.
            } finally {
                try {
                    val stopped = runCatching { session.stop() }.isSuccess
                    finish(entered, result, stopped)
                } finally {
                    if (interrupted) Thread.currentThread().interrupt()
                }
            }
            return result
        }

        fun rejected() {
            val stopped = runCatching { session.stop() }.isSuccess
            handle.settle(if (stopped) JobState.FAILED else JobState.UNKNOWN, diagnostic = "Linux worker unavailable")
            onStopped(handle.snapshot.state)
        }

        private fun finish(entered: Boolean, result: LinuxExecResult?, stopped: Boolean) {
            val state = when {
                !stopped -> JobState.UNKNOWN
                !entered -> JobState.CANCELLED
                result == null || handle.snapshot.state == JobState.STOPPING -> JobState.UNKNOWN
                result.resourceLimitExceeded -> JobState.FAILED
                result.timedOut -> JobState.TIMED_OUT
                result.isSuccess -> JobState.SUCCEEDED
                result.exitCode != null || result.signal != null -> JobState.FAILED
                else -> JobState.UNKNOWN
            }
            val diagnostic = when (state) {
                JobState.UNKNOWN -> "Linux worker could not confirm the command outcome"
                JobState.FAILED -> if (result?.resourceLimitExceeded == true) "Linux workspace resource limit exceeded" else null
                JobState.TIMED_OUT -> "Linux command timed out"
                else -> null
            }
            try {
                val outputSaved = runCatching {
                    result?.let {
                        handle.append(it.stdout)
                        handle.append(it.stderr)
                    }
                }.isSuccess
                handle.settle(
                    state,
                    result?.exitCode,
                    diagnostic,
                    signal = result?.signal,
                    outputTruncated = result?.truncated == true || !outputSaved,
                )
            } finally {
                onStopped(if (handle.snapshot.isTerminal) handle.snapshot.state else JobState.UNKNOWN)
            }
        }
    }
}
