package com.cordiact.core.linux

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class LinuxRuntimeContractsTest {
    private val rootfs = LinuxRootfsManifest(
        id = "debian-stable",
        version = "2026.01",
        abi = "arm64-v8a",
        sha256 = "a".repeat(64),
        sizeBytes = 1024,
    )

    @Test
    fun `workspace profile accepts bounded defaults`() {
        val profile = LinuxWorkspaceProfile("workspace-1", LinuxRuntimeKind.PROOT, rootfs)
        val workspace = LinuxWorkspace("workspace-1", profile, LinuxWorkspaceState.READY)

        assertEquals(LinuxNetworkPolicy.OFF, profile.network)
        assertEquals(LinuxWorkspaceState.READY, workspace.state)
    }

    @Test
    fun `command rejects unsafe cwd and nul input`() {
        assertFailsWith<IllegalArgumentException> {
            LinuxCommandSpec(listOf("git", "status"), cwd = "/workspace/../other")
        }
        assertFailsWith<IllegalArgumentException> {
            LinuxCommandSpec(listOf("printf", "bad\u0000value"))
        }
    }

    @Test
    fun `pty uses same command bounds and validates dimensions`() {
        LinuxPtySpec(listOf("bash"), columns = 80, rows = 24)
        assertFailsWith<IllegalArgumentException> {
            LinuxPtySpec(listOf("bash"), columns = 0, rows = 24)
        }
    }

    @Test
    fun `job transitions reject terminal reuse`() {
        assertTrue(LinuxJobTransitions.canTransition(LinuxJobState.PENDING, LinuxJobState.RUNNING))
        assertTrue(LinuxJobTransitions.canTransition(LinuxJobState.RUNNING, LinuxJobState.UNKNOWN))
        assertFalse(LinuxJobTransitions.canTransition(LinuxJobState.SUCCEEDED, LinuxJobState.RUNNING))
        assertFailsWith<IllegalArgumentException> {
            LinuxJobTransitions.requireTransition(LinuxJobState.SUCCEEDED, LinuxJobState.RUNNING)
        }
    }

    @Test
    fun `workspace transitions require explicit install and start`() {
        assertTrue(LinuxWorkspaceTransitions.canTransition(LinuxWorkspaceState.NEW, LinuxWorkspaceState.INSTALLING))
        assertFalse(LinuxWorkspaceTransitions.canTransition(LinuxWorkspaceState.NEW, LinuxWorkspaceState.RUNNING))
        assertFailsWith<IllegalArgumentException> {
            LinuxWorkspaceTransitions.requireTransition(LinuxWorkspaceState.NEW, LinuxWorkspaceState.RUNNING)
        }
    }

    @Test
    fun `exec result is successful only with observed zero exit`() {
        assertTrue(LinuxExecResult(exitCode = 0, runtimeSessionId = "runtime-1").isSuccess)
        assertTrue(LinuxExecResult(exitCode = 0, truncated = true, runtimeSessionId = "runtime-1").isSuccess)
        assertFalse(LinuxExecResult(signal = LinuxSignal.TERM, runtimeSessionId = "runtime-1").isSuccess)
    }
}
