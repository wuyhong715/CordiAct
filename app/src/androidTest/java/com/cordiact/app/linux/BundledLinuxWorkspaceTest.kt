package com.cordiact.app.linux

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cordiact.core.linux.LinuxCommandSpec
import com.cordiact.core.linux.LinuxNetworkPolicy
import com.cordiact.core.linux.LinuxPtyExit
import com.cordiact.core.linux.LinuxPtySpec
import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.linux.LinuxWorkspaceProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class BundledLinuxWorkspaceTest {
    @Test
    fun installsSignedDebianAndEnforcesNetworkPolicyForCommandsAndTerminal() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val runtime = AndroidLinuxWorkspaceRuntime.bundled(context)
        val directories = LinuxWorkspaceDirectories(context)
        assertTrue("APK must extract the PRoot launcher and ELF loader", runtime.status().launcherAvailable)
        val image = runtime.availableManifests().single { it.id == "debian" }
        assertEquals(Build.SUPPORTED_64_BIT_ABIS.first(), image.abi)
        val workspaceId = "device-fixture-${UUID.randomUUID()}"
        val profile = LinuxWorkspaceProfile(workspaceId, LinuxRuntimeKind.PROOT, image)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 3_000 }
        try {
            val workspace = runtime.install(profile, image)
            val connect = "printf 'connected\\n' > /dev/tcp/127.0.0.1/${server.localPort}"
            val connectArgv = listOf("/usr/bin/bash", "--noprofile", "--norc", "-c", connect)
            val session = runtime.start(workspace)
            try {
                val command = LinuxCommandSpec(
                    argv = listOf(
                        "/usr/bin/bash", "--noprofile", "--norc", "-c",
                        "test -z \"${'$'}PROOT_LOADER\" && printf cordiact > proof.txt && pwd && id -u",
                    ),
                    network = LinuxNetworkPolicy.OFF,
                )
                val result = session.execute(command)
                assertTrue("Guest failed: ${result.stderr}", result.isSuccess)
                assertEquals("/workspace\n0", result.stdout.trim())
                assertEquals("cordiact", directories.workspace(workspaceId).resolve("proof.txt").readText())

                val development = InstrumentationRegistry.getInstrumentation().context.assets
                    .open("linux/development.sh").bufferedReader().use { it.readText() }
                val verification = session.execute(LinuxCommandSpec(
                    argv = listOf("/usr/bin/bash", "--noprofile", "--norc", "-s"),
                    stdin = development,
                    timeoutMillis = 120_000,
                ))
                assertTrue("Guest development failed:\n${verification.stdout}\n${verification.stderr}", verification.isSuccess)
                assertTrue(verification.stdout.endsWith("cordiact-offline-development-ok\n"))
                assertTrue(directories.workspace(workspaceId).resolve("development-project/build/workspace-probe").isFile)

                val denied = session.execute(LinuxCommandSpec(connectArgv, timeoutMillis = 5_000))
                assertFalse(denied.isSuccess)
                assertTrue("Expected a kernel denial: ${denied.stderr}", denied.stderr.contains("Operation not permitted"))

                val terminalSpec = LinuxPtySpec(
                    listOf(
                        "/usr/bin/bash", "--noprofile", "--norc", "-c",
                        "if ($connect); then exit 8; fi\n" +
                            "test -t 0 && test -t 1 && test -t 2 && stty size && cat proof.txt",
                    ),
                    rows = 31,
                    columns = 105,
                )
                session.openPty(terminalSpec).use { terminal ->
                    val output = ByteArrayOutputStream()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
                    while (terminal.exit == null && System.nanoTime() - deadline < 0) {
                        output.write(terminal.read())
                        Thread.sleep(10)
                    }
                    output.write(terminal.read())
                    val text = output.toString(Charsets.UTF_8.name())
                    assertEquals(text, LinuxPtyExit.Exited(0), terminal.exit)
                    assertTrue(text, text.contains("Operation not permitted"))
                    assertTrue(text, text.endsWith("31 105\r\ncordiact"))
                }
            } finally {
                runtime.stop(session)
            }
            val online = runtime.install(profile.copy(network = LinuxNetworkPolicy.FULL), image)
            runtime.start(online).use { onlineSession ->
                val allowed = onlineSession.execute(LinuxCommandSpec(connectArgv, timeoutMillis = 5_000))
                assertTrue("FULL connection failed: ${allowed.stderr}", allowed.isSuccess)
                server.accept().use { socket ->
                    socket.soTimeout = 3_000
                    assertEquals("connected", socket.getInputStream().bufferedReader().readLine())
                }
            }
        } finally {
            server.close()
            directories.deleteWorkspace(workspaceId)
            val imageDirectory = directories.rootfs(workspaceId, image).parentFile!!.toPath()
            if (Files.isDirectory(imageDirectory)) {
                Files.walk(imageDirectory).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        }
    }
}
