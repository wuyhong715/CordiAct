package com.cordiact.app.linux

import android.content.Context
import com.cordiact.app.service.ExecutionPresenceHost
import com.cordiact.core.jobs.ExecutionPhase
import com.cordiact.core.jobs.JobHandle
import com.cordiact.core.jobs.JobKind
import com.cordiact.core.jobs.JobRegistry
import com.cordiact.core.jobs.JobSpec
import com.cordiact.core.jobs.JobState
import com.cordiact.core.jobs.JobSurvival
import com.cordiact.core.linux.LinuxCommandSpec
import com.cordiact.core.linux.LinuxRuntimeSession
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Bridges Linux commands into the existing durable JobRegistry lifecycle. */
class LinuxCommandJobExecutor(
    private val context: Context,
    private val jobs: JobRegistry,
    private val executor: Executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "cordiact-linux-job").apply { isDaemon = true }
    },
) {
    fun submit(
        workspaceId: String,
        ownerSessionId: String,
        session: LinuxRuntimeSession,
        command: LinuxCommandSpec,
    ): JobHandle {
        val handleRef = java.util.concurrent.atomic.AtomicReference<JobHandle?>()
        val handle = jobs.start(
            JobSpec(
                kind = JobKind.LINUX,
                survival = JobSurvival.PROCESS_LOCAL,
                label = "linux:$workspaceId ${command.argv.firstOrNull().orEmpty()}",
                ownerSessionId = ownerSessionId,
                outputLimitBytes = command.maxOutputBytes,
                cancel = { reason ->
                    runCatching { session.stop(1_000) }
                    // The registry invokes this callback synchronously. Settling here keeps
                    // cancellation idempotent and prevents a stale foreground presence entry.
                    handleRef.get()?.settle(JobState.KILLED, diagnostic = reason)
                    publishPresence()
                },
            ),
        )
        handleRef.set(handle)
        publishPresence()
        executor.execute {
            try {
                val result = session.execute(command)
                val output = buildString {
                    if (result.stdout.isNotEmpty()) append(result.stdout)
                    if (result.stderr.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(result.stderr)
                    }
                }
                if (output.isNotEmpty()) handle.append(output)
                when {
                    result.timedOut -> handle.settle(JobState.FAILED, result.exitCode, "Linux command timed out")
                    result.isSuccess -> handle.settle(JobState.SUCCEEDED, result.exitCode)
                    else -> handle.settle(JobState.FAILED, result.exitCode, result.stderr.ifBlank { "Linux command failed" })
                }
            } catch (error: Throwable) {
                handle.settle(JobState.FAILED, diagnostic = error.message ?: error::class.java.simpleName)
            } finally {
                runCatching { session.stop(1_000) }
                publishPresence()
            }
        }
        return handle
    }

    private fun publishPresence() {
        val active = jobs.listActive().filter { it.label.startsWith("linux:") }
        ExecutionPresenceHost.replace(
            context,
            SOURCE,
            active.map { com.cordiact.core.jobs.ExecutionPresence(it.id, ExecutionPhase.TOOL, foregroundEligible = true) },
        )
    }

    companion object {
        private const val SOURCE = "linux"
    }
}
