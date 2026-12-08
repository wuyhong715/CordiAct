package com.cordiact.core.linux

/**
 * Linux runtimes available to a CordiAct workspace.
 *
 * PRoot provides the broadest device compatibility. AVF is an optional stronger isolation
 * profile and is selected explicitly by the user. Runtime implementations live in app or a
 * future native module. The core module only owns the contract and its invariants.
 */
enum class LinuxRuntimeKind {
    PROOT,
    AVF,
}

enum class LinuxWorkspaceState {
    NEW,
    INSTALLING,
    READY,
    STARTING,
    RUNNING,
    STOPPING,
    STOPPED,
    FAILED,
    CORRUPT,
}

enum class LinuxNetworkPolicy {
    /** The workspace runs without network access. */
    OFF,
    /** Only the configured package mirror may be reached. */
    PACKAGE_MIRROR,
    /** The workspace may use the network after an explicit workspace grant. */
    FULL,
}

enum class LinuxJobState {
    PENDING,
    RUNNING,
    STOPPING,
    SUCCEEDED,
    FAILED,
    TIMED_OUT,
    CANCELLED,
    UNKNOWN,
}

enum class LinuxSignal {
    HUP,
    INT,
    TERM,
    KILL,
}

/** A verified rootfs artifact installed by the application. */
data class LinuxRootfsManifest(
    val id: String,
    val version: String,
    val abi: String,
    val sha256: String,
    val sizeBytes: Long,
    val formatVersion: Int = 1,
) {
    init {
        require(id.matches(ID_PATTERN)) { "Invalid Linux rootfs id" }
        require(version.matches(Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}"))) { "Invalid Linux rootfs version" }
        require(abi in SUPPORTED_ABIS) { "Unsupported Linux rootfs ABI" }
        require(sha256.matches(SHA256_PATTERN)) { "Linux rootfs SHA-256 must be lowercase hex" }
        require(sizeBytes > 0) { "Linux rootfs size must be positive" }
        require(formatVersion == 1) { "Unsupported Linux rootfs manifest version" }
    }

    companion object {
        val SUPPORTED_ABIS = setOf("arm64-v8a", "x86_64")
        internal val ID_PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,63}")
        internal val SHA256_PATTERN = Regex("[a-f0-9]{64}")
    }
}

/** User-selected limits and capabilities for a Linux workspace. */
data class LinuxWorkspaceProfile(
    val workspaceId: String,
    val runtime: LinuxRuntimeKind,
    val rootfs: LinuxRootfsManifest,
    val network: LinuxNetworkPolicy = LinuxNetworkPolicy.OFF,
    val diskQuotaBytes: Long = 4L * 1024 * 1024 * 1024,
    val processLimit: Int = 128,
    val memoryLimitBytes: Long = DEFAULT_ADDRESS_SPACE_BYTES,
    val maxCommandMillis: Long = 15 * 60 * 1000L,
) {
    init {
        require(workspaceId.matches(ID_PATTERN)) { "Invalid Linux workspace id" }
        require(diskQuotaBytes in MIN_DISK_QUOTA_BYTES..MAX_DISK_QUOTA_BYTES) {
            "Linux workspace disk quota is outside the supported range"
        }
        require(processLimit in 1..MAX_PROCESS_LIMIT) { "Linux process limit is outside the supported range" }
        require(memoryLimitBytes in MIN_MEMORY_BYTES..MAX_MEMORY_BYTES) {
            "Linux workspace memory limit is outside the supported range"
        }
        require(maxCommandMillis in 1_000L..MAX_COMMAND_MILLIS) {
            "Linux command timeout is outside the supported range"
        }
    }

    companion object {
        const val MIN_DISK_QUOTA_BYTES = 128L * 1024 * 1024
        const val MAX_DISK_QUOTA_BYTES = 64L * 1024 * 1024 * 1024
        const val MIN_MEMORY_BYTES = 64L * 1024 * 1024
        const val MAX_MEMORY_BYTES = 16L * 1024 * 1024 * 1024
        // V8 and HotSpot reserve sparse virtual address ranges at startup.
        const val DEFAULT_ADDRESS_SPACE_BYTES = 4L * 1024 * 1024 * 1024
        const val MAX_PROCESS_LIMIT = 4096
        const val MAX_COMMAND_MILLIS = 6L * 60 * 60 * 1000
        internal val ID_PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,127}")
    }
}

data class LinuxWorkspace(
    val id: String,
    val profile: LinuxWorkspaceProfile,
    val state: LinuxWorkspaceState,
    val runtimeSessionId: String? = null,
    val installedAtMillis: Long? = null,
    val lastStartedAtMillis: Long? = null,
    val diagnostic: String? = null,
) {
    init {
        require(id == profile.workspaceId) { "Workspace id must match its profile" }
        require(state == LinuxWorkspaceState.RUNNING || runtimeSessionId == null || runtimeSessionId.isNotBlank()) {
            "Runtime session id must be non-blank when present"
        }
    }
}

/** An argv-based command. Shell parsing is intentionally outside this contract. */
data class LinuxCommandSpec(
    val argv: List<String>,
    val cwd: String = "/workspace",
    val environment: Map<String, String> = emptyMap(),
    val stdin: String? = null,
    val timeoutMillis: Long = 30_000,
    val maxOutputBytes: Int = 256 * 1024,
    val network: LinuxNetworkPolicy? = null,
    val approvalId: String? = null,
) {
    init {
        require(argv.isNotEmpty() && argv.size <= MAX_ARGV) { "Linux command must contain 1..$MAX_ARGV arguments" }
        require(argv.all { it.isNotEmpty() && it.length <= MAX_ARGUMENT_CHARS && '\u0000' !in it }) {
            "Linux command arguments must be bounded and contain no NUL"
        }
        require(cwd.startsWith("/") && isSafePath(cwd)) { "Linux command cwd must be an absolute safe path" }
        require(environment.size <= MAX_ENV_ENTRIES && environment.keys.all { it.matches(ENV_NAME_PATTERN) }) {
            "Linux command environment is invalid"
        }
        require(environment.values.all { it.length <= MAX_ENV_VALUE_CHARS && '\u0000' !in it }) {
            "Linux command environment values are invalid"
        }
        stdin?.let {
            require(it.length <= MAX_STDIN_CHARS && '\u0000' !in it) { "Linux command stdin is too large or contains NUL" }
        }
        require(timeoutMillis in 1_000L..MAX_TIMEOUT_MILLIS) { "Linux command timeout is outside the supported range" }
        require(maxOutputBytes in 1..MAX_OUTPUT_BYTES) { "Linux command output limit is outside the supported range" }
        approvalId?.let { require(it.matches(ID_PATTERN)) { "Invalid Linux command approval id" } }
    }

    companion object {
        const val MAX_ARGV = 256
        const val MAX_ARGUMENT_CHARS = 16 * 1024
        const val MAX_ENV_ENTRIES = 128
        const val MAX_ENV_VALUE_CHARS = 16 * 1024
        const val MAX_STDIN_CHARS = 1 * 1024 * 1024
        const val MAX_TIMEOUT_MILLIS = 6L * 60 * 60 * 1000
        const val MAX_OUTPUT_BYTES = 16 * 1024 * 1024
        internal val ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        private val ENV_NAME_PATTERN = Regex("[A-Za-z_][A-Za-z0-9_]{0,127}")
    }
}

data class LinuxExecResult(
    val exitCode: Int? = null,
    val signal: LinuxSignal? = null,
    val stdout: String = "",
    val stderr: String = "",
    val timedOut: Boolean = false,
    /** A workspace resource limit stopped the process before a normal result was observed. */
    val resourceLimitExceeded: Boolean = false,
    val truncated: Boolean = false,
    val durationMillis: Long = 0,
    val runtimeSessionId: String,
) {
    init {
        require(exitCode == null || signal == null) { "A Linux process cannot have both exit code and signal" }
        require(durationMillis >= 0) { "Linux command duration must not be negative" }
        require(runtimeSessionId.isNotBlank()) { "Linux runtime session id is required" }
    }

    val isSuccess: Boolean
        get() = !timedOut && !resourceLimitExceeded && signal == null && exitCode == 0
}

data class LinuxPtySpec(
    val argv: List<String>,
    val cwd: String = "/workspace",
    val environment: Map<String, String> = emptyMap(),
    val columns: Int = 120,
    val rows: Int = 40,
    val network: LinuxNetworkPolicy? = null,
    val approvalId: String? = null,
) {
    init {
        LinuxCommandSpec(argv, cwd, environment, timeoutMillis = 60_000, approvalId = approvalId)
        require(columns in 1..500 && rows in 1..500) { "PTY dimensions are outside the supported range" }
    }
}

interface LinuxPtyHandle : AutoCloseable {
    val id: String
    val runtimeSessionId: String
    val isAlive: Boolean

    /** Writes up to the amount the terminal can receive immediately. Retry only the unwritten suffix. */
    fun write(input: ByteArray): Int
    fun resize(columns: Int, rows: Int)
    /** Reads available terminal bytes without waiting for a line or decoding control sequences. */
    fun read(maxBytes: Int = 16 * 1024): ByteArray
    val exit: LinuxPtyExit?
    /** True when a workspace resource limit terminated the terminal process. */
    val resourceLimitExceeded: Boolean
        get() = false
    fun signal(signal: LinuxSignal)
    fun close(gracePeriodMillis: Long = 1_000)
    override fun close() = close(1_000)
}

sealed interface LinuxPtyExit {
    data class Exited(val code: Int) : LinuxPtyExit
    data class Signaled(val number: Int) : LinuxPtyExit
    data object Unknown : LinuxPtyExit
}

data class LinuxJobSnapshot(
    val id: String,
    val workspaceId: String,
    val ownerSessionId: String,
    val state: LinuxJobState,
    val command: List<String>,
    val cwd: String,
    val startedAtMillis: Long,
    val finishedAtMillis: Long? = null,
    val exitCode: Int? = null,
    val signal: LinuxSignal? = null,
    val outputPath: String? = null,
    val outputBytes: Long = 0,
    val progressLine: String? = null,
    val runtimeSessionId: String? = null,
    val diagnostic: String? = null,
) {
    init {
        require(id.matches(ID_PATTERN)) { "Invalid Linux job id" }
        require(workspaceId.matches(LinuxWorkspaceProfile.ID_PATTERN)) { "Invalid Linux job workspace id" }
        require(ownerSessionId.isNotBlank()) { "Linux job owner session is required" }
        require(command.isNotEmpty()) { "Linux job command is required" }
        require(cwd.startsWith("/") && isSafePath(cwd)) { "Linux job cwd must be an absolute safe path" }
        require(outputBytes >= 0) { "Linux job output size must not be negative" }
    }

    val isTerminal: Boolean
        get() = state in setOf(
            LinuxJobState.SUCCEEDED,
            LinuxJobState.FAILED,
            LinuxJobState.TIMED_OUT,
            LinuxJobState.CANCELLED,
            LinuxJobState.UNKNOWN,
        )

    companion object {
        internal val ID_PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,127}")
    }
}

interface LinuxRuntimeSession : AutoCloseable {
    val id: String
    val workspaceId: String
    val kind: LinuxRuntimeKind
    val isAlive: Boolean

    fun execute(command: LinuxCommandSpec): LinuxExecResult
    fun openPty(spec: LinuxPtySpec): LinuxPtyHandle
    fun signal(jobId: String, signal: LinuxSignal): Boolean
    fun stop(gracePeriodMillis: Long = 1_000)
    override fun close() = stop()
}

interface LinuxWorkspaceRuntime {
    val kind: LinuxRuntimeKind

    fun install(profile: LinuxWorkspaceProfile, manifest: LinuxRootfsManifest): LinuxWorkspace
    fun start(workspace: LinuxWorkspace): LinuxRuntimeSession
    fun stop(session: LinuxRuntimeSession, gracePeriodMillis: Long = 1_000): LinuxWorkspace
    fun delete(workspace: LinuxWorkspace)
}

interface LinuxJobStore {
    fun insert(snapshot: LinuxJobSnapshot)
    fun update(snapshot: LinuxJobSnapshot)
    fun find(jobId: String): LinuxJobSnapshot?
    fun listByWorkspace(workspaceId: String): List<LinuxJobSnapshot>
    fun listActive(): List<LinuxJobSnapshot>
    fun reconcileOnStartup(): List<LinuxJobSnapshot>
}

object LinuxJobTransitions {
    private val transitions = mapOf(
        LinuxJobState.PENDING to setOf(LinuxJobState.RUNNING, LinuxJobState.CANCELLED, LinuxJobState.UNKNOWN),
        LinuxJobState.RUNNING to setOf(
            LinuxJobState.STOPPING,
            LinuxJobState.SUCCEEDED,
            LinuxJobState.FAILED,
            LinuxJobState.TIMED_OUT,
            LinuxJobState.CANCELLED,
            LinuxJobState.UNKNOWN,
        ),
        LinuxJobState.STOPPING to setOf(LinuxJobState.CANCELLED, LinuxJobState.SUCCEEDED, LinuxJobState.FAILED, LinuxJobState.UNKNOWN),
        LinuxJobState.SUCCEEDED to emptySet(),
        LinuxJobState.FAILED to emptySet(),
        LinuxJobState.TIMED_OUT to emptySet(),
        LinuxJobState.CANCELLED to emptySet(),
        LinuxJobState.UNKNOWN to emptySet(),
    )

    fun canTransition(from: LinuxJobState, to: LinuxJobState): Boolean = to in transitions.getValue(from)

    fun requireTransition(from: LinuxJobState, to: LinuxJobState) {
        require(canTransition(from, to)) { "Invalid Linux job transition $from -> $to" }
    }
}

object LinuxWorkspaceTransitions {
    private val transitions = mapOf(
        LinuxWorkspaceState.NEW to setOf(LinuxWorkspaceState.INSTALLING, LinuxWorkspaceState.FAILED),
        LinuxWorkspaceState.INSTALLING to setOf(LinuxWorkspaceState.READY, LinuxWorkspaceState.FAILED, LinuxWorkspaceState.CORRUPT),
        LinuxWorkspaceState.READY to setOf(LinuxWorkspaceState.STARTING, LinuxWorkspaceState.INSTALLING, LinuxWorkspaceState.CORRUPT),
        LinuxWorkspaceState.STARTING to setOf(LinuxWorkspaceState.RUNNING, LinuxWorkspaceState.FAILED, LinuxWorkspaceState.STOPPED),
        LinuxWorkspaceState.RUNNING to setOf(LinuxWorkspaceState.STOPPING, LinuxWorkspaceState.FAILED, LinuxWorkspaceState.CORRUPT),
        LinuxWorkspaceState.STOPPING to setOf(LinuxWorkspaceState.STOPPED, LinuxWorkspaceState.FAILED),
        LinuxWorkspaceState.STOPPED to setOf(LinuxWorkspaceState.STARTING, LinuxWorkspaceState.CORRUPT),
        LinuxWorkspaceState.FAILED to setOf(LinuxWorkspaceState.INSTALLING, LinuxWorkspaceState.STOPPED, LinuxWorkspaceState.CORRUPT),
        LinuxWorkspaceState.CORRUPT to setOf(LinuxWorkspaceState.INSTALLING),
    )

    fun canTransition(from: LinuxWorkspaceState, to: LinuxWorkspaceState): Boolean = to in transitions.getValue(from)

    fun requireTransition(from: LinuxWorkspaceState, to: LinuxWorkspaceState) {
        require(canTransition(from, to)) { "Invalid Linux workspace transition $from -> $to" }
    }
}

private fun isSafePath(path: String): Boolean {
    if (path.length > 4_096 || '\u0000' in path || '\\' in path) return false
    val segments = path.split('/')
    return segments.firstOrNull().orEmpty().isEmpty() &&
        segments.drop(1).none { it.isEmpty() || it == ".." || it == "." }
}

private val ID_PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,127}")
