package com.cordiact.app.linux

import com.cordiact.core.linux.LinuxPtyExit
import com.cordiact.core.linux.LinuxPtyHandle
import com.cordiact.core.linux.LinuxSignal
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Small JNI transport for the kernel PTY, with ownership and deadlines kept in Kotlin. */
internal object NativeLinuxPty {
    init {
        System.loadLibrary("cordiact_linux_pty")
    }

    external fun launch(argv: Array<ByteArray>, environment: Array<ByteArray>, columns: Int, rows: Int): Long
    external fun read(master: Int, bound: Int): ByteArray
    external fun write(master: Int, input: ByteArray): Int
    external fun resize(master: Int, columns: Int, rows: Int)
    external fun pollExit(child: Int): Int
    external fun signal(child: Int, signalNumber: Int): Boolean
    external fun close(master: Int)
}

internal class NativeLinuxPtyHandle private constructor(
    override val runtimeSessionId: String,
    private val master: Int,
    private val child: Int,
    timeoutMillis: Long,
    private val workspace: File?,
    private val diskQuotaBytes: Long,
    private val processLimit: Int,
) : LinuxPtyHandle {
    override val id: String = "pty-${UUID.randomUUID()}"
    private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    private var closed = false
    private var observedExit: LinuxPtyExit? = null
    private var exceededResourceLimit = false

    override val resourceLimitExceeded: Boolean
        @Synchronized get() = exceededResourceLimit

    private var watcher: ScheduledFuture<*>? = null

    override val exit: LinuxPtyExit?
        @Synchronized get() = refreshExit()

    override val isAlive: Boolean
        @Synchronized get() = !closed && refreshExit() == null

    @Synchronized
    fun canReplace(): Boolean = closed && refreshExit() != null

    @Synchronized
    override fun read(maxBytes: Int): ByteArray {
        require(maxBytes in 1..MAX_IO_BYTES) { "Terminal read limit is out of range" }
        check(!closed) { "Linux terminal is closed" }
        return NativeLinuxPty.read(master, maxBytes)
    }

    @Synchronized
    override fun write(input: ByteArray): Int {
        require(input.size <= MAX_IO_BYTES) { "Terminal input exceeds the write limit" }
        check(isAlive) { "Linux terminal is closed" }
        return NativeLinuxPty.write(master, input)
    }

    @Synchronized
    override fun resize(columns: Int, rows: Int) {
        require(columns in 1..500 && rows in 1..500) { "Terminal dimensions are out of range" }
        check(isAlive) { "Linux terminal is closed" }
        NativeLinuxPty.resize(master, columns, rows)
    }

    @Synchronized
    override fun signal(signal: LinuxSignal) {
        if (isAlive) sendSignal(signal)
    }

    @Synchronized
    override fun close(gracePeriodMillis: Long) {
        require(gracePeriodMillis in 0..10_000) { "Terminal close grace period is out of range" }
        if (closed) return
        try {
            if (refreshExit() == null) {
                sendSignal(LinuxSignal.TERM)
                if (!awaitExit(gracePeriodMillis)) {
                    sendSignal(LinuxSignal.KILL)
                    awaitExit(1_000)
                }
            }
        } finally {
            try {
                if (observedExit == null) sendSignal(LinuxSignal.KILL)
            } finally {
                NativeLinuxPty.close(master)
                closed = true
            }
        }
    }

    private fun awaitExit(millis: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        while (refreshExit() == null) {
            if (System.nanoTime() - deadline >= 0) return false
            Thread.sleep(10)
        }
        return true
    }

    private fun refreshExit(): LinuxPtyExit? {
        observedExit?.let { return it }
        val status = NativeLinuxPty.pollExit(child)
        observedExit = when (status) {
            -1 -> null
            in 0..255 -> LinuxPtyExit.Exited(status)
            in 257..320 -> LinuxPtyExit.Signaled(status - 256)
            else -> LinuxPtyExit.Unknown
        }
        return observedExit
    }

    @Synchronized
    private fun watch() {
        if (refreshExit() != null) {
            watcher?.cancel(false)
        } else if (closed || System.nanoTime() - deadline >= 0) {
            sendSignal(LinuxSignal.KILL)
        } else if (workspace?.let { monitoredWorkspace -> runCatching {
                LinuxResourceObserver.workspaceSizeBytes(monitoredWorkspace) > diskQuotaBytes ||
                    LinuxResourceObserver.processTreeSize(child.toLong()) > processLimit
            }.getOrDefault(false)
        } == true) {
            exceededResourceLimit = true
            sendSignal(LinuxSignal.KILL)
        }
    }

    @Synchronized
    private fun watchUntilExit() {
        watcher = reaper.scheduleWithFixedDelay(::watch, 100, 100, TimeUnit.MILLISECONDS)
    }

    private fun sendSignal(signal: LinuxSignal) {
        val number = when (signal) {
            LinuxSignal.HUP -> 1
            LinuxSignal.INT -> 2
            LinuxSignal.TERM -> 15
            LinuxSignal.KILL -> 9
        }
        NativeLinuxPty.signal(child, number)
    }

    companion object {
        private const val MAX_IO_BYTES = 64 * 1024
        // Linux delivers PDEATHSIG when the thread that called fork exits.
        private val launchThread = Executors.newSingleThreadExecutor { task ->
            Thread(task, "cordiact-linux-terminal-launch").apply { isDaemon = true }
        }
        private val reaper = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "cordiact-linux-terminal").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        fun start(
            argv: List<String>,
            environment: Map<String, String>,
            columns: Int,
            rows: Int,
            runtimeSessionId: String,
            timeoutMillis: Long,
            workspace: File? = null,
            diskQuotaBytes: Long = Long.MAX_VALUE,
            processLimit: Int = Int.MAX_VALUE,
        ): NativeLinuxPtyHandle {
            require(timeoutMillis in 1_000..TimeUnit.HOURS.toMillis(6)) { "Terminal timeout is out of range" }
            val args = argv.map(String::encodeToByteArray).toTypedArray()
            val variables = environment.map { (name, value) -> "$name=$value".encodeToByteArray() }.toTypedArray()
            val process = try {
                CompletableFuture.supplyAsync({ NativeLinuxPty.launch(args, variables, columns, rows) }, launchThread).join()
            } catch (error: CompletionException) {
                throw error.cause ?: error
            }
            return NativeLinuxPtyHandle(
                runtimeSessionId,
                process.toInt(),
                (process ushr 32).toInt(),
                timeoutMillis,
                workspace,
                diskQuotaBytes,
                processLimit,
            ).also {
                it.watchUntilExit()
            }
        }
    }
}
