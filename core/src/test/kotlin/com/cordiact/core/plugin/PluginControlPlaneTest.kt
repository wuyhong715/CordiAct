package com.cordiact.core.plugin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PluginControlPlaneTest {
    @Test
    fun `scoped owner must be active in its own scope`() {
        val work = PluginInstanceId("pkg.notes", "work")
        val trial = PluginInstanceId("authored.notes", "work", "one")
        val current = setOf(work, trial)
        var host = PluginState.ENABLED
        val plane = PluginControlPlane(
            globalRecord = { id ->
                PluginRecord(PluginSpec(id, "1", PluginTarget.ANDROID_NATIVE), PluginOrigin.BUNDLED_SYSTEM, host)
            },
            workspacePackageState = { owner -> PluginState.ENABLED.takeIf { owner in current } },
            sessionTrialState = { owner -> PluginState.ENABLED.takeIf { owner in current } },
        )

        assertEquals(PluginState.ENABLED, plane.scopedState("pkg.notes", "work", null))
        assertNull(plane.scopedState("pkg.notes", "other", null))
        assertNull(plane.scopedState("pkg.notes", "work", "one"))
        assertEquals(PluginState.ENABLED, plane.scopedState("authored.notes", "work", "one"))
        assertNull(plane.scopedState("authored.notes", "work", "two"))
        assertNull(plane.scopedState("authored.notes", "work", null))
        host = PluginState.DISABLING
        assertNull(plane.scopedState("authored.notes", "work", "one"))
    }

    @Test
    fun `enabled intent alone cannot admit a runtime-aware global owner`() {
        val id = PluginInstanceId("core.mcp.docs")
        val spec = PluginSpec(id.pluginId, "1", PluginTarget.ANDROID_NATIVE)
        var status = PluginInstanceStatus(id, PluginInstanceState.WAITING, emptySet(), null)
        val plane = PluginControlPlane(
            { PluginRecord(spec, PluginOrigin.USER_INSTALLED, PluginState.ENABLED, runtimeStatus = status) },
            { null }, { null },
        )

        assertNull(plane.state(id.pluginId))
        status = status.copy(state = PluginInstanceState.ACTIVE)
        assertEquals(PluginState.ENABLED, plane.state(id.pluginId))
        status = status.copy(id = PluginInstanceId(id.pluginId, "other"))
        assertNull(plane.state(id.pluginId))
        status = status.copy(id = id)
        status = status.copy(state = PluginInstanceState.FAILED)
        assertNull(plane.state(id.pluginId))
    }
}
