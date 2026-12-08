package com.cordiact.core.mission

import com.cordiact.core.plugin.PluginKernel
import com.cordiact.core.plugin.PluginToolContributions
import com.cordiact.core.tool.InMemoryToolDefinitionRegistry
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolValue
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MissionToolsTest {
    private val registry = InMemoryToolDefinitionRegistry()
    private val coordinator = InMemoryCordiCoordinator { 1_000L }
    private val context = ToolInvocationContext("workspace-a", sessionId = "session-a")

    @BeforeTest
    fun enableMissionPlugin() {
        CordiCoordinatorPlugin(coordinator, PluginKernel(), PluginToolContributions(registry)).onEnable()
    }

    @Test
    fun toolsCreatePlanAndReadStructuredState() {
        val create = registry.get(MISSION_CREATE_TOOL_ID)!!.executor.invoke(
            context,
            ToolArguments(mapOf(
                "objective" to ToolValue.StringValue("Ship the feature"),
                "mode" to ToolValue.StringValue("team"),
            )),
        )
        assertTrue((create.values["ok"] as ToolValue.BooleanValue).value)
        val missionId = ((create.values["mission_id"] as ToolValue.StringValue).value)
        val revision = ((create.values["mission"] as ToolValue.ObjectValue).values["revision"] as ToolValue.NumberValue).value.toLong()
        val plan = registry.get(MISSION_PLAN_TOOL_ID)!!.executor.invoke(
            context,
            ToolArguments(mapOf(
                "mission_id" to ToolValue.StringValue(missionId),
                "expected_revision" to ToolValue.NumberValue(revision.toDouble()),
                "tasks" to ToolValue.ArrayValue(listOf(
                    ToolValue.ObjectValue(mapOf("id" to ToolValue.StringValue("research"), "title" to ToolValue.StringValue("Research"))),
                )),
            )),
        )
        assertTrue((plan.values["ok"] as ToolValue.BooleanValue).value)
        val status = registry.get(MISSION_STATUS_TOOL_ID)!!.executor.invoke(
            context,
            ToolArguments(mapOf("mission_id" to ToolValue.StringValue(missionId))),
        )
        assertEquals("planned", (status.values["status"] as ToolValue.StringValue).value)
        val tasks = registry.get(MISSION_TASKS_TOOL_ID)!!.executor.invoke(
            context,
            ToolArguments(mapOf("mission_id" to ToolValue.StringValue(missionId))),
        )
        assertEquals(1, ((tasks.values["tasks"] as ToolValue.ArrayValue).values).size)

        val startedRevision = (plan.values["mission"] as ToolValue.ObjectValue)
            .values.getValue("revision") as ToolValue.NumberValue
        val started = registry.get(MISSION_START_TOOL_ID)!!.executor.invoke(
            context,
            ToolArguments(mapOf(
                "mission_id" to ToolValue.StringValue(missionId),
                "expected_revision" to ToolValue.NumberValue(startedRevision.value),
            )),
        )
        assertTrue((started.values["ok"] as ToolValue.BooleanValue).value)
        val claim = registry.get(MISSION_CLAIM_TASK_TOOL_ID)!!.executor.invoke(
            context,
            ToolArguments(mapOf("task_id" to ToolValue.StringValue("research"))),
        )
        assertTrue((claim.values["ok"] as ToolValue.BooleanValue).value)
    }

    @Test
    fun toolsEnforceWorkspaceScopeAndReturnErrorsWithoutThrowing() {
        val create = registry.get(MISSION_CREATE_TOOL_ID)!!.executor.invoke(
            context,
            ToolArguments(mapOf("objective" to ToolValue.StringValue("Private"), "mode" to ToolValue.StringValue("direct"))),
        )
        val missionId = (create.values["mission_id"] as ToolValue.StringValue).value
        val foreign = registry.get(MISSION_STATUS_TOOL_ID)!!.executor.invoke(
            ToolInvocationContext("workspace-b", sessionId = "session-b"),
            ToolArguments(mapOf("mission_id" to ToolValue.StringValue(missionId))),
        )
        assertEquals(false, (foreign.values["ok"] as ToolValue.BooleanValue).value)
        assertEquals("MISSION_OPERATION_REJECTED", (foreign.values["error"] as ToolValue.StringValue).value)
        val missing = registry.get(MISSION_STATUS_TOOL_ID)!!.executor.invoke(context, ToolArguments())
        assertEquals("INVALID_ARGUMENT", (missing.values["error"] as ToolValue.StringValue).value)
    }
}
