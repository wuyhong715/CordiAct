package com.cordiact.app.linux

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cordiact.core.linux.LinuxPtyExit
import com.cordiact.core.linux.LinuxPtyHandle
import com.cordiact.core.linux.LinuxSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class NativeLinuxPtyTest {
    @Test
    fun connectsStandardStreamsAndResizesTheControllingTerminal() {
        val script = """
            [ -t 0 ] && [ -t 1 ] && [ -t 2 ] || exit 1
            stty size || exit 2
            printf 'ready>'
            IFS= read -r line || exit 3
            stty size || exit 4
            printf 'input=%s' "${'$'}line" >&2
            exit 23
        """.trimIndent()
        start("/system/bin/sh", "-c", script).use { terminal ->
            assertEquals("37 92\r\nready>", readThrough(terminal, "ready>"))
            terminal.resize(columns = 111, rows = 44)
            val input = "hello-世界\n".encodeToByteArray()
            assertEquals(input.size, terminal.write(input))
            assertEquals(LinuxPtyExit.Exited(23), waitForExit(terminal))
            assertTrue(readThrough(terminal, "input=hello-世界").contains("44 111\r\n"))
            assertEquals(0, terminal.read().size)
        }
    }

    @Test
    fun terminalOutlivesTheCallingThreadAndReportsSignalExit() {
        val launch = FutureTask { start("/system/bin/sleep", "30") }
        val caller = Thread(launch).apply { start() }
        launch.get(10, TimeUnit.SECONDS).use { terminal ->
            caller.join(5_000)
            assertFalse(caller.isAlive)
            assertTrue(terminal.isAlive)
            terminal.signal(LinuxSignal.TERM)
            assertEquals(LinuxPtyExit.Signaled(15), waitForExit(terminal))
        }
    }

    @Test
    fun deadlineKillsTheProcessAndCloseReleasesTheTerminal() {
        val terminal = start("/system/bin/sleep", "30", timeoutMillis = 1_000)
        terminal.use {
            assertEquals(LinuxPtyExit.Signaled(9), waitForExit(it))
        }
        terminal.close()
        assertThrows(IllegalStateException::class.java) { terminal.read() }
    }

    @Test
    fun concurrentCloseTerminatesTheProcessAndReleasesTheTerminal() {
        start("/system/bin/sleep", "30").use { terminal ->
            val requests = List(2) {
                FutureTask { terminal.close() }.also { task -> Thread(task).start() }
            }
            requests.forEach { it.get(8, TimeUnit.SECONDS) }
            assertEquals(LinuxPtyExit.Signaled(15), terminal.exit)
            assertThrows(IllegalStateException::class.java) { terminal.read() }
        }
    }

    @Test
    fun missingExecutableFailsAtLaunch() {
        assertThrows(IOException::class.java) { start("/cordiact-test-no-such-executable") }
    }

    private fun start(vararg argv: String, timeoutMillis: Long = 20_000): LinuxPtyHandle =
        NativeLinuxPtyHandle.start(
            argv.toList(),
            environment = mapOf("PATH" to "/system/bin", "TERM" to "xterm"),
            columns = 92,
            rows = 37,
            runtimeSessionId = "android-test",
            timeoutMillis = timeoutMillis,
        )

    private fun readThrough(terminal: LinuxPtyHandle, marker: String): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        val output = ByteArrayOutputStream()
        while (System.nanoTime() - deadline < 0) {
            output.write(terminal.read())
            val received = output.toString(Charsets.UTF_8.name())
            if (marker in received) return received
            Thread.sleep(10)
        }
        error("Terminal did not emit \"$marker\". Received \"$output\"")
    }

    private fun waitForExit(terminal: LinuxPtyHandle): LinuxPtyExit {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (System.nanoTime() - deadline < 0) {
            terminal.exit?.let { return it }
            Thread.sleep(10)
        }
        error("Terminal process did not exit")
    }
}
