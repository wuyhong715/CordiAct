package com.cordiact.core.jobs

import com.cordiact.core.linux.LinuxCommandSpec
import com.cordiact.core.linux.LinuxRootfsManifest
import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.linux.LinuxSignal
import com.cordiact.core.linux.LinuxWorkspaceProfile

enum class JobKind {
    /** Command or PTY work executed inside an isolated CordiAct Linux workspace. */
    LINUX,
    SHELL,
    SSH,
    TERMUX,
    SUBAGENT,
    PLUGIN_WORKFLOW,
}

/**
 * Survival expectation across host process restarts.
 */
enum class JobSurvival {
    /** Dies with the Android process; marked ABORTED on process restart. */
    PROCESS_LOCAL,
    /** Runs on a remote machine (e.g. detached SSH nohup); marked DETACHED_UNKNOWN on restart until probed. */
    REMOTE_DETACHED,
}

/** The product surface that requested a Linux process. */
enum class LinuxJobOperation {
    COMMAND,
    BUILD,
    TEST,
    DEBUG,
}

enum class JobState {
    PENDING,
    RUNNING,
    STOPPING,
    SUCCEEDED,
    FAILED,
    TIMED_OUT,
    CANCELLED,
    KILLED,
    ABORTED,
    /** The worker disappeared or termination could not be confirmed. */
    UNKNOWN,

    /**
     * A detached remote job whose remote outcome we do not know.
     *
     * The default after dispatch, and after a restart: the process may be running, finished, or
     * never have started. Claiming either outcome would be a guess.
     */
    DETACHED_UNKNOWN,

    /** A probe confirmed the remote process still exists. Exit code still unknown. */
    DETACHED_RUNNING,

    /** A probe confirmed the remote process is gone. Its exit code was never observed. */
    DETACHED_FINISHED,
}

/** Durable execution identity captured before dispatch. Keep environment and stdin out of the ledger. */
data class LinuxJobOrigin(
    val workspaceId: String,
    val runtimeKind: LinuxRuntimeKind,
    val runtimeSessionId: String,
    val rootfsSha256: String,
    val argv: List<String>,
    val cwd: String,
    val operation: LinuxJobOperation = LinuxJobOperation.COMMAND,
    /** Whether the caller explicitly requested a detached/background execution window. */
    val background: Boolean = false,
    /** Registration generation and guest root for a project-scoped task. */
    val projectId: String? = null,
    val projectCwd: String? = null,
) {
    init {
        require(workspaceId.matches(LinuxWorkspaceProfile.ID_PATTERN))
        require(runtimeSessionId.matches(LinuxCommandSpec.ID_PATTERN))
        require(rootfsSha256.matches(LinuxRootfsManifest.SHA256_PATTERN))
        LinuxCommandSpec(argv, cwd)
        require((projectId == null) == (projectCwd == null)) { "Linux project binding fields must be provided together" }
        projectId?.let { require(it.matches(LinuxCommandSpec.ID_PATTERN)) { "Invalid Linux project binding id" } }
        projectCwd?.let {
            require(it == "/workspace" || it.startsWith("/workspace/")) { "Linux project cwd must stay inside /workspace" }
            LinuxCommandSpec(listOf("project-scope"), it)
        }
        // Keep escaped argv within the capacity of an Android SQLite cursor row.
        require(argv.sumOf { it.encodeToByteArray().size } <= 128 * 1024) { "Linux job argv exceeds the receipt size limit" }
    }
}

data class JobSpec(
    val kind: JobKind,
    val survival: JobSurvival,
    val label: String,
    val ownerSessionId: String,
    val outputLimitBytes: Int = 64_000,
    val remotePid: Long? = null,
    /**
     * Where the detached process lives, so a later probe knows what to connect to.
     *
     * A saved host name when the job came from `ssh_exec_saved`. Null for an ad-hoc host: its
     * credentials only exist in memory, so it cannot be probed after a restart and pretending
     * otherwise would produce a probe that always fails.
     */
    val remoteHostRef: String? = null,
    val linuxOrigin: LinuxJobOrigin? = null,
    /**
     * Cancellation callback. Must return synchronously and be idempotent.
     * Linux workers settle once they observe a result or record UNKNOWN.
     */
    val cancel: (reason: String) -> Unit = {},
) {
    init {
        require((linuxOrigin != null) == (kind == JobKind.LINUX))
    }
}

interface JobHandle {
    val id: String
    val ownerSessionId: String
    val snapshot: JobSnapshot
    fun append(text: String)
    /** Publish a complete output and settle success only while the job still accepts results. */
    fun completeWithOutput(text: String): Boolean
    fun updateProgress(line: String?)
    fun updateRemotePid(pid: Long)

    /**
     * Refreshes the liveness lease without producing output.
     *
     * A worker blocked in a long call should tick this from a watchdog; a worker that is simply
     * gone stops ticking, which is what [JobReaper] is looking for.
     */
    fun heartbeat()
    fun settle(
        state: JobState,
        exitCode: Int? = null,
        diagnostic: String? = null,
        signal: LinuxSignal? = null,
        outputTruncated: Boolean = false,
    )
}

data class JobSnapshot(
    val id: String,
    val kind: JobKind,
    val survival: JobSurvival,
    val state: JobState,
    val label: String,
    val ownerSessionId: String,
    val startedAtMillis: Long,
    val finishedAtMillis: Long? = null,
    val exitCode: Int? = null,
    val progressLine: String? = null,
    val outputPath: String? = null,
    val outputBytes: Long = 0,
    val remotePid: Long? = null,
    val remoteHostRef: String? = null,
    val diagnostic: String? = null,
    val lastHeartbeatAtMillis: Long = startedAtMillis,
    val linuxOrigin: LinuxJobOrigin? = null,
    val signal: LinuxSignal? = null,
    val outputTruncated: Boolean = false,
) {
    val isTerminal: Boolean
        get() = state in setOf(
            JobState.SUCCEEDED,
            JobState.FAILED,
            JobState.TIMED_OUT,
            JobState.CANCELLED,
            JobState.KILLED,
            JobState.ABORTED,
            JobState.UNKNOWN,
            // A detached remote job has no local worker left to wait on. Its remote outcome is
            // unknown rather than pending, so it must not hold a quota slot or a wake lock.
            JobState.DETACHED_UNKNOWN,
            JobState.DETACHED_RUNNING,
            JobState.DETACHED_FINISHED,
        )
}

/** Reclassifies an interrupted receipt. Recovery never dispatches or signals a saved command. */
fun JobSnapshot.afterWorkerLost(nowMillis: Long): JobSnapshot {
    if (isTerminal) return this
    return when {
        kind == JobKind.LINUX -> copy(
            state = JobState.UNKNOWN,
            finishedAtMillis = nowMillis,
            diagnostic = "The app lost the Linux worker before confirming the command result.",
        )
        survival == JobSurvival.REMOTE_DETACHED -> copy(
            state = JobState.DETACHED_UNKNOWN,
            finishedAtMillis = nowMillis,
            diagnostic = "The app restarted. The remote process may still be running; " +
                "use job_probe to check before assuming an outcome.",
        )
        else -> copy(
            state = JobState.ABORTED,
            finishedAtMillis = nowMillis,
            diagnostic = "The app was closed while this job was running; it did not survive.",
        )
    }
}

data class JobRead(
    val snapshot: JobSnapshot,
    val text: String,
    val nextOffset: Long,
    val eof: Boolean,
)

class JobAdmissionException(message: String) : IllegalStateException(message)

interface JobStore {
    fun insert(snapshot: JobSnapshot)
    fun update(snapshot: JobSnapshot)
    fun find(jobId: String): JobSnapshot?
    fun listByOwner(ownerSessionId: String): List<JobSnapshot>
    fun listActive(): List<JobSnapshot>
    fun updateHeartbeat(jobId: String, timestamp: Long)
    fun reconcileOnStartup(): List<JobSnapshot>
}

interface JobRegistry {
    fun start(spec: JobSpec): JobHandle
    fun list(ownerSessionId: String): List<JobSnapshot>
    fun listActive(): List<JobSnapshot>
    fun get(jobId: String): JobSnapshot?
    fun read(jobId: String, offset: Long = 0, limitBytes: Int = 8_000): JobRead?
    fun kill(jobId: String, reason: String = "user requested"): JobSnapshot?
    fun probe(jobId: String): JobSnapshot?

    /**
     * Teaches the registry how to check on a detached job of this kind.
     *
     * The registry cannot know how to reach a remote host; the backend that started the job does.
     */
    fun registerProbeHandler(kind: JobKind, handler: (JobSnapshot) -> JobSnapshot)

    fun addStartedListener(listener: (JobSnapshot) -> Unit)
    fun addSettledListener(listener: (JobSnapshot) -> Unit)
    fun reconcileOnStartup(): List<JobSnapshot>
}
