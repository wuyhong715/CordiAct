package com.cordiact.app.linux

import com.cordiact.core.linux.LinuxCommandSpec
import com.cordiact.core.linux.LinuxExecResult
import com.cordiact.core.linux.LinuxNetworkPolicy
import com.cordiact.core.linux.LinuxPtyHandle
import com.cordiact.core.linux.LinuxPtySpec
import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.linux.LinuxSignal
import com.cordiact.core.linux.LinuxWorkspaceProfile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Process launch boundary. Android builds may provide a native PRoot or AVF implementation. */
interface LinuxProcessLauncher {
    val kind: LinuxRuntimeKind
    fun isAvailable(): Boolean
    fun supports(profile: LinuxWorkspaceProfile): Boolean = profile.runtime == kind && isAvailable()
    /** Executes with the workspace mounted at `/workspace` inside the userland root. */
    fun execute(
        rootfs: File,
        workspace: File,
        profile: LinuxWorkspaceProfile,
        command: LinuxCommandSpec,
        runtimeSessionId: String,
        canStart: () -> Boolean = { true },
    ): LinuxExecResult

    fun openPty(
        rootfs: File,
        workspace: File,
        profile: LinuxWorkspaceProfile,
        spec: LinuxPtySpec,
        runtimeSessionId: String,
        canStart: () -> Boolean = { true },
    ): LinuxPtyHandle = throw UnsupportedOperationException("Linux PTY is unavailable")

    /** Sends a best-effort signal to the process currently owned by a runtime session. */
    fun signal(runtimeSessionId: String, signal: LinuxSignal): Boolean = false

    fun stop(runtimeSessionId: String, gracePeriodMillis: Long) {
        signal(runtimeSessionId, LinuxSignal.KILL)
    }
}

/** Safe default while a native launcher is absent. It never runs a host process. */
class UnavailableLinuxProcessLauncher(
    override val kind: LinuxRuntimeKind = LinuxRuntimeKind.PROOT,
    private val diagnostic: String = "No Linux process launcher is bundled in this Android build",
) : LinuxProcessLauncher {
    override fun isAvailable(): Boolean = false
    override fun execute(
        rootfs: File,
        workspace: File,
        profile: LinuxWorkspaceProfile,
        command: LinuxCommandSpec,
        runtimeSessionId: String,
        canStart: () -> Boolean,
    ): LinuxExecResult = error(diagnostic)
}

private val DEFAULT_LINUX_ENVIRONMENT = mapOf(
    "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
    "HOME" to "/root",
    "LANG" to "C.UTF-8",
    "LC_ALL" to "C.UTF-8",
    "TERM" to "dumb",
    // glibc 2.39+ uses clone3 for posix_spawn. Android's PRoot tracee cannot
    // safely supervise that path on API 29, so use the fork/exec fallback.
    "_PYTHON_SUBPROCESS_USE_POSIX_SPAWN" to "0",
)

/** PRoot adapter for trusted workloads, with kernel network restrictions for offline profiles. */
class PRootLinuxProcessLauncher(
    private val executable: File,
    private val loader: File,
    private val offlineLauncher: File,
    private val temporaryDirectory: File,
) : LinuxProcessLauncher {
    override val kind: LinuxRuntimeKind = LinuxRuntimeKind.PROOT
    private val launchLock = Any()
    private val processes = mutableMapOf<String, Process>()
    private val terminals = mutableMapOf<String, NativeLinuxPtyHandle>()

    override fun isAvailable(): Boolean =
        listOf(executable, loader, offlineLauncher).all { it.isFile && it.canExecute() }

    override fun supports(profile: LinuxWorkspaceProfile): Boolean =
        profile.runtime == kind && profile.network in NETWORK_POLICIES && isAvailable()

    override fun execute(
        rootfs: File,
        workspace: File,
        profile: LinuxWorkspaceProfile,
        command: LinuxCommandSpec,
        runtimeSessionId: String,
        canStart: () -> Boolean,
    ): LinuxExecResult {
        require(command.timeoutMillis <= profile.maxCommandMillis) {
            "Linux command timeout exceeds the workspace profile"
        }
        validateWorkspace(rootfs, workspace, profile, command.cwd, command.network)
        return executeInternal(rootfs, workspace, profile, command, runtimeSessionId, canStart)
    }

    override fun signal(runtimeSessionId: String, signal: LinuxSignal): Boolean = synchronized(launchLock) {
        val terminal = terminals[runtimeSessionId]
        if (terminal?.isAlive == true) {
            terminal.signal(signal)
            return@synchronized true
        }
        val process = processes[runtimeSessionId]?.takeIf(Process::isAlive) ?: return@synchronized false
        when (signal) {
            LinuxSignal.KILL -> process.destroyForcibly()
            LinuxSignal.TERM -> process.destroy()
            else -> return@synchronized false
        }
        true
    }

    override fun stop(runtimeSessionId: String, gracePeriodMillis: Long) {
        val (process, terminal) = synchronized(launchLock) { processes[runtimeSessionId] to terminals.remove(runtimeSessionId) }
        try {
            terminal?.close(gracePeriodMillis)
        } finally {
            process?.destroyForcibly()
        }
    }

    override fun openPty(
        rootfs: File,
        workspace: File,
        profile: LinuxWorkspaceProfile,
        spec: LinuxPtySpec,
        runtimeSessionId: String,
        canStart: () -> Boolean,
    ): LinuxPtyHandle {
        validateWorkspace(rootfs, workspace, profile, spec.cwd, spec.network)
        val commandLine = commandLine(
            rootfs, workspace, profile, spec.cwd, spec.argv, mapOf("TERM" to "xterm-256color") + spec.environment,
        )
        return synchronized(launchLock) {
            checkCanStart(runtimeSessionId, canStart)
            NativeLinuxPtyHandle.start(
                commandLine,
                hostEnvironment(profile.network),
                spec.columns,
                spec.rows,
                runtimeSessionId,
                profile.maxCommandMillis,
                workspace,
                profile.diskQuotaBytes,
                profile.processLimit,
            ).also { terminals[runtimeSessionId] = it }
        }
    }

    private fun checkCanStart(runtimeSessionId: String, canStart: () -> Boolean) {
        check(canStart()) { "Linux runtime session is stopped" }
        val terminal = terminals[runtimeSessionId]
        check(runtimeSessionId !in processes && (terminal == null || terminal.canReplace())) {
            "Linux runtime session already has an open command or terminal"
        }
        terminals.remove(runtimeSessionId)
    }

    private fun validateWorkspace(
        rootfs: File,
        workspace: File,
        profile: LinuxWorkspaceProfile,
        cwd: String,
        network: LinuxNetworkPolicy?,
    ) {
        require(profile.runtime == kind && profile.network in NETWORK_POLICIES) {
            "PRoot does not support this workspace profile"
        }
        require(network == null || network == profile.network) { "Linux command network policy must match its workspace" }
        require(cwd == "/workspace" || cwd.startsWith("/workspace/")) { "Linux cwd must remain inside /workspace" }
        check(isAvailable()) { "PRoot executable is unavailable" }
        require(rootfs.isDirectory && workspace.isDirectory) { "Linux rootfs or workspace directory is unavailable" }
        require(LinuxResourceObserver.workspaceSizeBytes(workspace) <= profile.diskQuotaBytes) {
            "Linux workspace exceeds its disk quota"
        }
    }

    private fun commandLine(
        rootfs: File,
        workspace: File,
        profile: LinuxWorkspaceProfile,
        cwd: String,
        argv: List<String>,
        environment: Map<String, String>,
    ): List<String> = buildList {
        if (profile.network == LinuxNetworkPolicy.OFF) add(offlineLauncher.absolutePath)
        add(executable.absolutePath)
        add("--kill-on-exit")
        addAll(listOf("-0", "-r", rootfs.absolutePath, "-b", "${workspace.absolutePath}:/workspace", "-w", cwd))
        for (device in listOf("/dev/null", "/dev/zero", "/dev/random", "/dev/urandom", "/dev/tty")) {
            addAll(listOf("-b", "$device:$device!"))
        }
        add("/usr/bin/prlimit")
        add("--as=${profile.memoryLimitBytes}")
        add("--nproc=${profile.processLimit}")
        add("--cpu=${(profile.maxCommandMillis + 999) / 1000}")
        add("--")
        add("/usr/bin/env")
        add("-i")
        add("--")
        (DEFAULT_LINUX_ENVIRONMENT + environment).forEach { (name, value) -> add("$name=$value") }
        addAll(argv)
    }

    private fun hostEnvironment(network: LinuxNetworkPolicy): Map<String, String> = buildMap {
        check(temporaryDirectory.mkdirs() || temporaryDirectory.isDirectory) { "Unable to create the PRoot temp directory" }
        put("PROOT_LOADER", loader.absolutePath)
        put("PROOT_TMP_DIR", temporaryDirectory.absolutePath)
        // Use syscall-entry ptrace stops so the kernel policy checks the translated syscall.
        if (network == LinuxNetworkPolicy.OFF) put("PROOT_NO_SECCOMP", "1")
    }

    private fun executeInternal(
        rootfs: File,
        workspace: File,
        profile: LinuxWorkspaceProfile,
        command: LinuxCommandSpec,
        runtimeSessionId: String,
        canStart: () -> Boolean,
    ): LinuxExecResult {
        val started = System.nanoTime()
        val args = commandLine(rootfs, workspace, profile, command.cwd, command.argv, command.environment)
        val process = synchronized(launchLock) {
            checkCanStart(runtimeSessionId, canStart)
            ProcessBuilder(args).apply {
                environment().clear()
                environment().putAll(hostEnvironment(profile.network))
            }.start().also { processes[runtimeSessionId] = it }
        }
        val stdoutRef = java.util.concurrent.atomic.AtomicReference<LimitedOutput>()
        val stderrRef = java.util.concurrent.atomic.AtomicReference<LimitedOutput>()
        val resourceLimitExceeded = AtomicBoolean(false)
        val watcherFinished = AtomicBoolean(false)
        val readers = CountDownLatch(2)
        fun readAsync(stream: java.io.InputStream, target: java.util.concurrent.atomic.AtomicReference<LimitedOutput>) {
            Thread {
                try {
                    target.set(readLimited(stream, command.maxOutputBytes))
                } catch (_: IOException) {
                    target.set(LimitedOutput(ByteArray(0), true))
                } finally {
                    readers.countDown()
                }
            }.apply { isDaemon = true; start() }
        }
        readAsync(process.inputStream, stdoutRef)
        readAsync(process.errorStream, stderrRef)
        val quotaWatcher = Thread({
            try {
                while (!watcherFinished.get() && process.isAlive) {
                    if (LinuxResourceObserver.workspaceSizeBytes(workspace) > profile.diskQuotaBytes) {
                        resourceLimitExceeded.set(true)
                        process.destroy()
                        break
                    }
                    val rootPid = LinuxResourceObserver.processId(process)
                    if (rootPid != null && LinuxResourceObserver.processTreeSize(rootPid) > profile.processLimit) {
                        resourceLimitExceeded.set(true)
                        process.destroy()
                        break
                    }
                    Thread.sleep(200)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Exception) {
                // A failed observation cannot prove a quota breach. The command result remains
                // subject to the ordinary timeout and termination evidence.
            }
        }, "cordiact-linux-quota")
        quotaWatcher.isDaemon = true
        quotaWatcher.start()
        try {
            Thread({
                try {
                    process.outputStream.use { input ->
                        command.stdin?.let { input.write(it.toByteArray(Charsets.UTF_8)) }
                    }
                } catch (_: IOException) {
                    // A command can exit without reading all input.
                }
            }, "cordiact-linux-stdin").apply { isDaemon = true; start() }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(command.timeoutMillis)
            var completed = false
            while (!completed && !resourceLimitExceeded.get()) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) break
                completed = process.waitFor(
                    minOf(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1), 200L),
                    TimeUnit.MILLISECONDS,
                )
            }
            if (!completed || resourceLimitExceeded.get()) {
                process.destroy()
                if (!process.waitFor(250, TimeUnit.MILLISECONDS)) process.destroyForcibly()
            }
            val outputComplete = readers.await(1, TimeUnit.SECONDS)
            val stdout = stdoutRef.get() ?: LimitedOutput(ByteArray(0), false)
            val stderr = stderrRef.get() ?: LimitedOutput(ByteArray(0), false)
            val (stdoutText, stderrText, truncated) = fitOutput(stdout, stderr, command.maxOutputBytes)
            return LinuxExecResult(
                exitCode = if (completed) process.exitValue() else null,
                stdout = stdoutText,
                stderr = stderrText,
                timedOut = !completed,
                resourceLimitExceeded = resourceLimitExceeded.get(),
                truncated = truncated || !outputComplete,
                durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                runtimeSessionId = runtimeSessionId,
            )
        } finally {
            watcherFinished.set(true)
            quotaWatcher.interrupt()
            quotaWatcher.join(500)
            if (process.isAlive) process.destroyForcibly()
            synchronized(launchLock) { processes.remove(runtimeSessionId) }
        }
    }

    private fun readLimited(stream: java.io.InputStream, limit: Int): LimitedOutput {
        stream.use { input ->
            val bytes = ByteArrayOutputStream(limit.coerceAtMost(64 * 1024))
            val buffer = ByteArray(16 * 1024)
            var truncated = false
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                val remaining = limit - bytes.size()
                if (remaining > 0) bytes.write(buffer, 0, count.coerceAtMost(remaining))
                if (count > remaining) truncated = true
            }
            return LimitedOutput(bytes.toByteArray(), truncated)
        }
    }

    private fun fitOutput(stdout: LimitedOutput, stderr: LimitedOutput, limit: Int): Triple<String, String, Boolean> {
        val stdoutBytes = stdout.bytes.copyOf(limit.coerceAtMost(stdout.bytes.size))
        val remaining = (limit - stdoutBytes.size).coerceAtLeast(0)
        val stderrBytes = stderr.bytes.copyOf(remaining.coerceAtMost(stderr.bytes.size))
        val truncated = stdout.truncated || stderr.truncated || stdout.bytes.size + stderr.bytes.size > limit
        return Triple(decodeOutput(stdoutBytes), decodeOutput(stderrBytes), truncated)
    }

    private fun decodeOutput(bytes: ByteArray): String =
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).replaceWith("?")
            .decode(ByteBuffer.wrap(bytes)).toString()

    private data class LimitedOutput(val bytes: ByteArray, val truncated: Boolean)

    internal companion object {
        val NETWORK_POLICIES = setOf(LinuxNetworkPolicy.OFF, LinuxNetworkPolicy.FULL)
    }
}

/** Shared best-effort host observations used by command and PTY resource guards. */
internal object LinuxResourceObserver {
    private const val MAX_PROCESS_OBSERVATION = 4096

    fun workspaceSizeBytes(workspace: File): Long =
        Files.walk(workspace.toPath()).use { entries ->
            entries.filter { Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                .mapToLong(Files::size).sum()
        }

    fun processTreeSize(rootPid: Long): Int {
        val parents = HashMap<Long, Long>()
        File("/proc").listFiles().orEmpty().forEach { entry ->
            val pid = entry.name.toLongOrNull() ?: return@forEach
            val stat = File(entry, "stat")
            val line = runCatching { stat.readText() }.getOrNull() ?: return@forEach
            val end = line.lastIndexOf(")")
            if (end < 0 || end + 2 >= line.length) return@forEach
            val fields = line.substring(end + 2).split(' ')
            val parent = fields.getOrNull(1)?.toLongOrNull() ?: return@forEach
            parents[pid] = parent
        }
        val children = parents.entries.groupBy({ it.value }, { it.key })
        val pending = ArrayDeque<Long>().apply { add(rootPid) }
        var count = 0
        while (pending.isNotEmpty() && count <= MAX_PROCESS_OBSERVATION) {
            val pid = pending.removeFirst()
            count++
            children[pid].orEmpty().forEach(pending::addLast)
        }
        return count
    }

    /** Android's Process API omits pid() on some supported API levels. */
    fun processId(process: Process): Long? {
        val reflected = runCatching {
            val method = process.javaClass.methods.firstOrNull { it.name == "pid" && it.parameterCount == 0 }
            (method?.invoke(process) as? Number)?.toLong()
        }.getOrNull()
        return reflected ?: Regex("\\bpid=(\\d+)").find(process.toString())?.groupValues?.getOrNull(1)?.toLongOrNull()
    }
}

data class LinuxRuntimeStatus(
    val kind: LinuxRuntimeKind,
    val installed: Boolean,
    val available: Boolean,
    val reason: String,
    val launcherAvailable: Boolean = false,
    val rootfsCount: Int = 0,
)

/** Probes local capabilities without depending on Termux or starting a process. */
class LinuxRuntimeStatusDetector(
    private val launcher: LinuxProcessLauncher,
    private val countInstalledRootfs: () -> Int,
) {
    fun probe(kind: LinuxRuntimeKind = launcher.kind): LinuxRuntimeStatus {
        if (launcher.kind != kind) {
            return LinuxRuntimeStatus(kind, false, false, "No launcher is registered for $kind")
        }
        val rootfsCount = countInstalledRootfs()
        val launcherAvailable = runCatching { launcher.isAvailable() }.getOrDefault(false)
        val available = launcherAvailable && rootfsCount > 0
        val reason = when {
            !launcherAvailable -> "Linux process launcher is unavailable"
            rootfsCount == 0 -> "No verified Linux rootfs is installed"
            else -> "Linux runtime is ready"
        }
        return LinuxRuntimeStatus(kind, rootfsCount > 0, available, reason, launcherAvailable, rootfsCount)
    }
}
