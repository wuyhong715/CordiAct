package com.cordiact.core.mission

import com.cordiact.core.plugin.PluginInstanceState
import com.cordiact.core.plugin.PluginKernel
import com.cordiact.core.plugin.PluginToolContributions
import com.cordiact.core.tool.InMemoryToolDefinitionRegistry
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolDefinition
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolManagerException
import com.cordiact.core.tool.ToolResult
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class CordiCoordinatorPluginTest {
    private val registry = InMemoryToolDefinitionRegistry()
    private val plugin = CordiCoordinatorPlugin(
        InMemoryCordiCoordinator { 10L }, PluginKernel(), PluginToolContributions(registry),
    )

    @Test
    fun coordinatorAndToolsShareOneActivation() {
        plugin.onRegister()
        assertTrue(registry.all().isEmpty())
        assertFailsWith<IllegalStateException> {
            plugin.createMission(MissionCreateRequest("w", "inspect", MissionMode.DIRECT, "s"))
        }

        plugin.onEnable()
        assertEquals(PluginInstanceState.ACTIVE, plugin.runtimeStatus()?.state)
        assertEquals(10, registry.all().size)
        val original = assertNotNull(registry.get(MISSION_CREATE_TOOL_ID))
        val mission = plugin.createMission(MissionCreateRequest("w", "inspect", MissionMode.DIRECT, "s"))
        assertEquals(MissionStatus.DRAFT, mission.status)

        plugin.onDisable()
        assertTrue(registry.all().isEmpty())
        assertFailsWith<IllegalStateException> {
            plugin.listMissions("w")
        }

        plugin.onEnable()
        assertNotSame(original.registration, assertNotNull(registry.get(MISSION_CREATE_TOOL_ID)).registration)
        val retired = assertFailsWith<ToolManagerException> {
            original.executor.invoke(ToolInvocationContext("w", sessionId = "s"), ToolArguments())
        }
        assertEquals(ToolManagerException.Code.OWNER_PLUGIN_UNAVAILABLE, retired.code)
        assertEquals(listOf(mission), plugin.listMissions("w"))
        plugin.onUninstall()
        assertTrue(registry.all().isEmpty())
    }

    @Test
    fun conflictingToolLeavesNoPartialMissionPublication() {
        registry.register(ToolDefinition(missionEventsDescriptor()) { _, _ -> ToolResult() })

        assertFailsWith<IllegalStateException> { plugin.onEnable() }

        assertEquals(listOf(MISSION_EVENTS_TOOL_ID), registry.all().map { it.descriptor.id })
        assertFailsWith<IllegalStateException> { plugin.listMissions("w") }
        assertTrue(registry.unregister(MISSION_EVENTS_TOOL_ID))
        plugin.onEnable()
        assertEquals(10, registry.all().size)
    }
}
