package com.cordiact.core.mission

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals

class CordiCoordinatorPluginTest {
    @Test
    fun coordinatorIsUnavailableUntilHostEnablesPlugin() {
        val plugin = CordiCoordinatorPlugin(InMemoryCordiCoordinator { 10L })
        assertFailsWith<IllegalStateException> {
            plugin.createMission(MissionCreateRequest("w", "inspect", MissionMode.DIRECT, "s"))
        }

        plugin.onEnable()
        val mission = plugin.createMission(MissionCreateRequest("w", "inspect", MissionMode.DIRECT, "s"))
        assertEquals(MissionStatus.DRAFT, mission.status)

        plugin.onDisable()
        assertFailsWith<IllegalStateException> {
            plugin.listMissions("w")
        }
    }
}
