package com.cordiact.app.linux

import com.cordiact.core.linux.LinuxCommandSpec
import com.cordiact.core.linux.LinuxExecResult
import com.cordiact.core.linux.LinuxRootfsManifest
import com.cordiact.core.linux.LinuxRuntimeKind
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch

/** Process launch boundary. Android builds may provide a native PRoot or AVF implementation. */
interface LinuxProcessLauncher {
    val kind: LinuxRuntimeKind
    fun isAvailable(): Boolean
    fun execute(rootfs: File, command: LinuxCommandSpec, runtimeSessionId: String): LinuxExecResult
}

/** Rootfs installation boundary. Verification and unpacking belong to the platform adapter. */
interface LinuxRootfsInstaller {
    fun install(manifest: LinuxRootfsManifest, destination: File): Boolean
}

/** Safe default while a native launcher is absent. It never runs a host process. */
class UnavailableLinuxProcessLauncher(
    override val kind: LinuxRuntimeKind = LinuxRuntimeKind.PROOT,
    private val diagnostic: String = "No Linux process launcher is bundled in this Android build",
) : LinuxProcessLauncher {
    override fun isAvailable(): Boolean = false
    override fun execute(rootfs: File, command: LinuxCommandSpec, runtimeSessionId: String): LinuxExecResult =
        error(diagnostic)
}

/** Safe default that leaves no unverified rootfs behind. */
class UnavailableLinuxRootfsInstaller : LinuxRootfsInstaller {
    override fun install(manifest: LinuxRootfsManifest, destination: File): Boolean = false
}

/** Optional PRoot adapter. It is never selected implicitly by the Android runtime. */
class PRootLinuxProcessLauncher(
    private val executable: File = File("/data/data/com.cordiact.app/files/usr/bin/proot"),
) : LinuxProcessLauncher {
    override val kind: LinuxRuntimeKind = LinuxRuntimeKind.PROOT

    override fun isAvailable(): Boolean = executable.isFile && executable.canExecute()

    override fun execute(rootfs: File, command: LinuxCommandSpec, runtimeSessionId: String): LinuxExecResult {
        check(isAvailable()) { "PRoot executable is unavailable" }
        val started = System.currentTimeMillis()
        val process = ProcessBuilder(
            buildList {
                add(executable.absolutePath)
                addAll(listOf("-r", rootfs.absolutePath, "-w", command.cwd))
                addAll(command.argv)
            },
        ).apply {
            environment().putAll(command.environment)
        }.start()
        command.stdin?.let { process.outputStream.bufferedWriter().use { writer -> writer.write(it) } }
        val stdoutRef = java.util.concurrent.atomic.AtomicReference<String>()
        val stderrRef = java.util.concurrent.atomic.AtomicReference<String>()
        val readers = CountDownLatch(2)
        fun readAsync(stream: java.io.InputStream, target: java.util.concurrent.atomic.AtomicReference<String>) {
            Thread {
                target.set(readLimited(stream, command.maxOutputBytes))
                readers.countDown()
            }.apply { isDaemon = true; start() }
        }
        readAsync(process.inputStream, stdoutRef)
        readAsync(process.errorStream, stderrRef)
        val completed = process.waitFor(command.timeoutMillis, TimeUnit.MILLISECONDS)
        if (!completed) {
            process.destroyForcibly()
            readers.await(1, TimeUnit.SECONDS)
            return LinuxExecResult(
                timedOut = true,
                durationMillis = (System.currentTimeMillis() - started).coerceAtLeast(0),
                runtimeSessionId = runtimeSessionId,
            )
        }
        readers.await(1, TimeUnit.SECONDS)
        val stdout = stdoutRef.get().orEmpty()
        val stderr = stderrRef.get().orEmpty()
        val limit = command.maxOutputBytes
        val combinedSize = stdout.toByteArray().size + stderr.toByteArray().size
        val halfLimit = (limit / 2).coerceAtLeast(1)
        return LinuxExecResult(
            exitCode = process.exitValue(),
            stdout = stdout.take(halfLimit),
            stderr = stderr.take(halfLimit),
            truncated = combinedSize > limit,
            durationMillis = (System.currentTimeMillis() - started).coerceAtLeast(0),
            runtimeSessionId = runtimeSessionId,
        )
    }

    private fun readLimited(stream: java.io.InputStream, limit: Int): String {
        stream.use { input ->
            val bytes = java.io.ByteArrayOutputStream((limit.coerceAtMost(64 * 1024)))
            val buffer = ByteArray(16 * 1024)
            var truncated = false
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                val remaining = limit - bytes.size()
                if (remaining > 0) bytes.write(buffer, 0, count.coerceAtMost(remaining))
                if (count > remaining) truncated = true
            }
            return bytes.toByteArray().toString(Charsets.UTF_8) + if (truncated) "\n...[truncated]..." else ""
        }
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
    private val rootfsDirectory: File,
) {
    fun probe(kind: LinuxRuntimeKind = launcher.kind): LinuxRuntimeStatus {
        if (launcher.kind != kind) {
            return LinuxRuntimeStatus(kind, false, false, "No launcher is registered for $kind")
        }
        val rootfsCount = rootfsDirectory.listFiles { file -> file.isDirectory }?.size ?: 0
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
