package com.cordiact.core.mission

import com.cordiact.core.plugin.PluginContext
import com.cordiact.core.plugin.PluginToolContributions
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolDefinition
import com.cordiact.core.tool.ToolDescriptor
import com.cordiact.core.tool.ToolExecutor
import com.cordiact.core.tool.ToolInputSchema
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolParameter
import com.cordiact.core.tool.ToolResult
import com.cordiact.core.tool.ToolManagerException
import com.cordiact.core.tool.ToolValue
import com.cordiact.core.tool.ToolValueType
import java.util.Locale

const val MISSION_CREATE_TOOL_ID = "create_mission"
const val MISSION_PLAN_TOOL_ID = "propose_plan"
const val MISSION_STATUS_TOOL_ID = "mission_status"
const val MISSION_TASKS_TOOL_ID = "mission_tasks"
const val MISSION_ARTIFACTS_TOOL_ID = "mission_artifacts"
const val MISSION_EVENTS_TOOL_ID = "mission_events"
const val MISSION_START_TOOL_ID = "start_mission"
const val MISSION_CLAIM_TASK_TOOL_ID = "claim_mission_task"
const val MISSION_HEARTBEAT_TASK_TOOL_ID = "heartbeat_mission_task"
const val MISSION_TRANSITION_TASK_TOOL_ID = "transition_mission_task"

private val missionModeNames = MissionMode.entries.map { it.name.lowercase(Locale.ROOT) }

/** Publishes read and planning tools with the owning coordinator activation. */
internal fun publishMissionTools(
    tools: PluginToolContributions,
    publisher: PluginContext,
    coordinator: CordiCoordinatorService,
) {
    for (definition in missionToolDefinitions(coordinator)) {
        tools.register(publisher, ToolDefinition(definition.descriptor) { context, arguments ->
            if (!publisher.isContributionActive()) throw ToolManagerException(
                ToolManagerException.Code.OWNER_PLUGIN_UNAVAILABLE, "Cordi coordinator plugin is not enabled",
            )
            definition.executor.invoke(context, arguments)
        })
    }
}

private fun missionToolDefinitions(coordinator: CordiCoordinatorService): List<ToolDefinition> = buildList {
    add(ToolDefinition(createMissionDescriptor(), ToolExecutor { context, arguments ->
        runMissionTool {
            val sessionId = context.sessionId ?: fail("SESSION_REQUIRED")
            val request = MissionCreateRequest(
                workspaceId = context.workspaceId,
                objective = arguments.requireString("objective"),
                mode = arguments.requireMode("mode"),
                ownerSessionId = sessionId,
                budget = arguments.budget(),
            )
            missionResult(coordinator.createMission(request))
        }
    }))

    add(ToolDefinition(proposePlanDescriptor(), ToolExecutor { context, arguments ->
        runMissionTool {
            val mission = requireMission(coordinator, context, arguments.requireString("mission_id"))
            val expectedRevision = arguments.requireLong("expected_revision")
            val drafts = arguments.requireTasks()
            missionResult(coordinator.proposePlan(mission.id, expectedRevision, drafts))
        }
    }))

    add(ToolDefinition(startMissionDescriptor(), ToolExecutor { context, arguments ->
        runMissionTool {
            val mission = requireMission(coordinator, context, arguments.requireString("mission_id"))
            missionResult(coordinator.startMission(mission.id, arguments.requireLong("expected_revision")))
        }
    }))

    add(ToolDefinition(claimTaskDescriptor(), ToolExecutor { context, arguments ->
        runMissionTool {
            val agentSessionId = context.sessionId ?: fail("SESSION_REQUIRED")
            val taskId = arguments.requireString("task_id")
            val task = requireTask(coordinator, context, taskId)
            val claim = coordinator.claimTask(task.id, agentSessionId, arguments.long("lease_millis") ?: 60_000L)
            success(
                "task_id" to ToolValue.StringValue(claim.taskId),
                "agent_session_id" to ToolValue.StringValue(claim.agentSessionId),
                "lease_id" to ToolValue.StringValue(claim.leaseId),
                "expires_at_ms" to ToolValue.NumberValue(claim.expiresAtMillis.toDouble()),
                "task_revision" to ToolValue.NumberValue(claim.taskRevision.toDouble()),
            )
        }
    }))

    add(ToolDefinition(heartbeatTaskDescriptor(), ToolExecutor { context, arguments ->
        runMissionTool {
            requireTask(coordinator, context, arguments.requireString("task_id"))
            val claim = arguments.requireClaim(context)
            val task = coordinator.heartbeatTask(claim.taskId, claim, arguments.long("lease_millis") ?: 60_000L)
            taskResult(task)
        }
    }))

    add(ToolDefinition(transitionTaskDescriptor(), ToolExecutor { context, arguments ->
        runMissionTool {
            requireTask(coordinator, context, arguments.requireString("task_id"))
            val claim = arguments.requireClaim(context)
            val status = arguments.requireTaskStatus("status")
            taskResult(coordinator.transitionTask(claim.taskId, claim, status))
        }
    }))

    add(ToolDefinition(missionStatusDescriptor(), ToolExecutor { context, arguments ->
        runMissionTool {
            val mission = requireMission(coordinator, context, arguments.requireString("mission_id"))
            missionResult(mission)
        }
    }))

    add(ToolDefinition(missionTasksDescriptor(), ToolExecutor { context, arguments ->
        runMissionTool {
            val mission = requireMission(coordinator, context, arguments.requireString("mission_id"))
            success(
                "mission_id" to ToolValue.StringValue(mission.id),
                "tasks" to ToolValue.ArrayValue(coordinator.listTasks(mission.id).map(::taskValue)),
            )
        }
    }))

    add(ToolDefinition(missionArtifactsDescriptor(), ToolExecutor { context, arguments ->
        runMissionTool {
            val mission = requireMission(coordinator, context, arguments.requireString("mission_id"))
            success(
                "mission_id" to ToolValue.StringValue(mission.id),
                "artifacts" to ToolValue.ArrayValue(coordinator.listArtifacts(mission.id).map(::artifactValue)),
            )
        }
    }))

    add(ToolDefinition(missionEventsDescriptor(), ToolExecutor { context, arguments ->
        runMissionTool {
            val mission = requireMission(coordinator, context, arguments.requireString("mission_id"))
            val afterSequence = arguments.long("after_sequence") ?: 0L
            require(afterSequence >= 0) { "after_sequence must not be negative" }
            success(
                "mission_id" to ToolValue.StringValue(mission.id),
                "events" to ToolValue.ArrayValue(coordinator.events(mission.id, afterSequence).map(::eventValue)),
            )
        }
    }))
}

fun createMissionDescriptor(): ToolDescriptor = ToolDescriptor(
    id = MISSION_CREATE_TOOL_ID,
    name = MISSION_CREATE_TOOL_ID,
    description = "Create a governed Mission for Cordi to plan. This only records intent and does not execute work.",
    inputSchema = ToolInputSchema(
        parameters = listOf(
            ToolParameter("objective", ToolValueType.STRING, required = true, maxLength = 4_000),
            ToolParameter("mode", ToolValueType.STRING, required = true, enumValues = missionModeNames),
            ToolParameter("budget", ToolValueType.OBJECT, required = false),
        ),
    ),
    ownerPluginId = CORDI_COORDINATOR_PLUGIN_ID,
    defaultEnabled = true,
    timeoutMs = 5_000L,
)

fun proposePlanDescriptor(): ToolDescriptor = ToolDescriptor(
    id = MISSION_PLAN_TOOL_ID,
    name = MISSION_PLAN_TOOL_ID,
    description = "Replace a Mission draft plan after validating task dependencies and cycles.",
    inputSchema = ToolInputSchema(
        parameters = listOf(
            ToolParameter("mission_id", ToolValueType.STRING, required = true, maxLength = 128),
            ToolParameter("expected_revision", ToolValueType.INTEGER, required = true, minimum = 1.0),
            // The compact ToolInputSchema records an array for discovery. The raw schema below
            // carries the object item shape while the executor validates ToolValue data.
            ToolParameter("tasks", ToolValueType.ARRAY, required = true, itemType = ToolValueType.STRING, minItems = 1),
        ),
    ),
    ownerPluginId = CORDI_COORDINATOR_PLUGIN_ID,
    defaultEnabled = true,
    timeoutMs = 5_000L,
    rawInputSchemaJson = """{"type":"object","properties":{"mission_id":{"type":"string","maxLength":128},"expected_revision":{"type":"integer","minimum":1},"tasks":{"type":"array","minItems":1,"items":{"type":"object","properties":{"id":{"type":"string"},"title":{"type":"string"},"description":{"type":"string"},"role":{"type":"string","enum":["lead","specialist","reviewer"]},"dependencies":{"type":"array","items":{"type":"string"}},"required_capabilities":{"type":"array","items":{"type":"string"}},"assigned_profile_id":{"type":"string"}},"required":["title"]}}},"required":["mission_id","expected_revision","tasks"],"additionalProperties":false}""",
)

fun missionStatusDescriptor(): ToolDescriptor = readMissionDescriptor(
    MISSION_STATUS_TOOL_ID,
    "Return the current status, mode, budget and revision for a Mission.",
)

fun missionTasksDescriptor(): ToolDescriptor = readMissionDescriptor(
    MISSION_TASKS_TOOL_ID,
    "List the task graph for a Mission, including dependency and lease state.",
)

fun missionArtifactsDescriptor(): ToolDescriptor = readMissionDescriptor(
    MISSION_ARTIFACTS_TOOL_ID,
    "List bounded artifact references published by a Mission's agents.",
)

fun missionEventsDescriptor(): ToolDescriptor = ToolDescriptor(
    id = MISSION_EVENTS_TOOL_ID,
    name = MISSION_EVENTS_TOOL_ID,
    description = "Read the append-only Mission event stream after a sequence number.",
    inputSchema = ToolInputSchema(
        parameters = listOf(
            ToolParameter("mission_id", ToolValueType.STRING, required = true, maxLength = 128),
            ToolParameter("after_sequence", ToolValueType.INTEGER, required = false, minimum = 0.0),
        ),
    ),
    ownerPluginId = CORDI_COORDINATOR_PLUGIN_ID,
    defaultEnabled = true,
    timeoutMs = 5_000L,
    concurrencySafe = true,
)

fun startMissionDescriptor(): ToolDescriptor = ToolDescriptor(
    id = MISSION_START_TOOL_ID,
    name = MISSION_START_TOOL_ID,
    description = "Start an approved Mission plan and make dependency-free tasks ready.",
    inputSchema = ToolInputSchema(listOf(
        ToolParameter("mission_id", ToolValueType.STRING, required = true, maxLength = 128),
        ToolParameter("expected_revision", ToolValueType.INTEGER, required = true, minimum = 1.0),
    )),
    ownerPluginId = CORDI_COORDINATOR_PLUGIN_ID,
    defaultEnabled = true,
    timeoutMs = 5_000L,
)

fun claimTaskDescriptor(): ToolDescriptor = ToolDescriptor(
    id = MISSION_CLAIM_TASK_TOOL_ID,
    name = MISSION_CLAIM_TASK_TOOL_ID,
    description = "Claim one ready Mission task for the current Agent session with a bounded lease.",
    inputSchema = ToolInputSchema(listOf(
        ToolParameter("task_id", ToolValueType.STRING, required = true, maxLength = 128),
        ToolParameter("lease_millis", ToolValueType.INTEGER, required = false, minimum = 1.0, maximum = 600_000.0),
    )),
    ownerPluginId = CORDI_COORDINATOR_PLUGIN_ID,
    defaultEnabled = true,
    timeoutMs = 5_000L,
)

fun heartbeatTaskDescriptor(): ToolDescriptor = taskLeaseDescriptor(
    MISSION_HEARTBEAT_TASK_TOOL_ID,
    "Renew one current Agent task lease without changing its status.",
)

fun transitionTaskDescriptor(): ToolDescriptor = taskLeaseDescriptor(
    MISSION_TRANSITION_TASK_TOOL_ID,
    "Advance one current Agent task after validating its lease and revision.",
    includeStatus = true,
)

private fun taskLeaseDescriptor(id: String, description: String, includeStatus: Boolean = false): ToolDescriptor = ToolDescriptor(
    id = id,
    name = id,
    description = description,
    inputSchema = ToolInputSchema(listOf(
        ToolParameter("task_id", ToolValueType.STRING, required = true, maxLength = 128),
        ToolParameter("lease_id", ToolValueType.STRING, required = true, maxLength = 128),
        ToolParameter("expires_at_ms", ToolValueType.INTEGER, required = true, minimum = 1.0),
        ToolParameter("task_revision", ToolValueType.INTEGER, required = true, minimum = 1.0),
        ToolParameter("lease_millis", ToolValueType.INTEGER, required = false, minimum = 1.0, maximum = 600_000.0),
        ToolParameter("status", ToolValueType.STRING, required = includeStatus, enumValues = TaskStatus.entries.map { it.name.lowercase(Locale.ROOT) }),
    )),
    ownerPluginId = CORDI_COORDINATOR_PLUGIN_ID,
    defaultEnabled = true,
    timeoutMs = 5_000L,
)

private fun readMissionDescriptor(id: String, description: String): ToolDescriptor = ToolDescriptor(
    id = id,
    name = id,
    description = description,
    inputSchema = ToolInputSchema(
        parameters = listOf(ToolParameter("mission_id", ToolValueType.STRING, required = true, maxLength = 128)),
    ),
    ownerPluginId = CORDI_COORDINATOR_PLUGIN_ID,
    defaultEnabled = true,
    timeoutMs = 5_000L,
    concurrencySafe = true,
)

private fun requireMission(
    coordinator: CordiCoordinatorService,
    context: ToolInvocationContext,
    missionId: String,
): Mission = coordinator.getMission(missionId)?.also {
    check(it.workspaceId == context.workspaceId) { "MISSION_SCOPE_DENIED" }
    check(it.ownerSessionId == context.sessionId) { "MISSION_SESSION_DENIED" }
} ?: fail("MISSION_NOT_FOUND")

private fun requireTask(
    coordinator: CordiCoordinatorService,
    context: ToolInvocationContext,
    taskId: String,
): Task {
    val task = coordinator.getTask(taskId) ?: fail("TASK_NOT_FOUND")
    val mission = coordinator.getMission(task.missionId) ?: fail("MISSION_NOT_FOUND")
    check(mission.workspaceId == context.workspaceId) { "MISSION_SCOPE_DENIED" }
    return task
}

private fun missionResult(mission: Mission): ToolResult = success(
    "mission" to missionValue(mission),
    "mission_id" to ToolValue.StringValue(mission.id),
    "status" to ToolValue.StringValue(mission.status.name.lowercase(Locale.ROOT)),
)

private fun taskResult(task: Task): ToolResult = success(
    "task" to taskValue(task),
    "task_id" to ToolValue.StringValue(task.id),
    "status" to ToolValue.StringValue(task.status.name.lowercase(Locale.ROOT)),
)

private fun missionValue(mission: Mission): ToolValue.ObjectValue = ToolValue.ObjectValue(
    mapOf(
        "id" to ToolValue.StringValue(mission.id),
        "workspace_id" to ToolValue.StringValue(mission.workspaceId),
        "objective" to ToolValue.StringValue(mission.objective),
        "mode" to ToolValue.StringValue(mission.mode.name.lowercase(Locale.ROOT)),
        "owner_session_id" to ToolValue.StringValue(mission.ownerSessionId),
        "status" to ToolValue.StringValue(mission.status.name.lowercase(Locale.ROOT)),
        "revision" to ToolValue.NumberValue(mission.revision.toDouble()),
        "created_at_ms" to ToolValue.NumberValue(mission.createdAtMillis.toDouble()),
        "updated_at_ms" to ToolValue.NumberValue(mission.updatedAtMillis.toDouble()),
        "budget" to ToolValue.ObjectValue(
            mapOf(
                "max_agents" to ToolValue.NumberValue(mission.budget.maxAgents.toDouble()),
                "max_concurrent_tasks" to ToolValue.NumberValue(mission.budget.maxConcurrentTasks.toDouble()),
                "max_duration_ms" to ToolValue.NumberValue(mission.budget.maxDurationMillis.toDouble()),
                "max_cost_micros" to (mission.budget.maxCostMicros?.let { ToolValue.NumberValue(it.toDouble()) } ?: ToolValue.NullValue),
            ),
        ),
    ),
)

private fun taskValue(task: Task): ToolValue.ObjectValue = ToolValue.ObjectValue(
    mapOf(
        "id" to ToolValue.StringValue(task.id),
        "mission_id" to ToolValue.StringValue(task.missionId),
        "title" to ToolValue.StringValue(task.title),
        "description" to ToolValue.StringValue(task.description),
        "role" to ToolValue.StringValue(task.role.name.lowercase(Locale.ROOT)),
        "dependencies" to ToolValue.ArrayValue(task.dependencies.map(ToolValue::StringValue)),
        "required_capabilities" to ToolValue.ArrayValue(task.requiredCapabilities.map(ToolValue::StringValue)),
        "assigned_profile_id" to (task.assignedProfileId?.let(ToolValue::StringValue) ?: ToolValue.NullValue),
        "assigned_agent_session_id" to (task.assignedAgentSessionId?.let(ToolValue::StringValue) ?: ToolValue.NullValue),
        "status" to ToolValue.StringValue(task.status.name.lowercase(Locale.ROOT)),
        "lease_id" to (task.leaseId?.let(ToolValue::StringValue) ?: ToolValue.NullValue),
        "lease_expires_at_ms" to (task.leaseExpiresAtMillis?.let { ToolValue.NumberValue(it.toDouble()) } ?: ToolValue.NullValue),
        "artifact_refs" to ToolValue.ArrayValue(task.artifactRefs.map(ToolValue::StringValue)),
        "revision" to ToolValue.NumberValue(task.revision.toDouble()),
    ),
)

private fun artifactValue(artifact: ArtifactRef): ToolValue.ObjectValue = ToolValue.ObjectValue(
    mapOf(
        "id" to ToolValue.StringValue(artifact.id),
        "mission_id" to ToolValue.StringValue(artifact.missionId),
        "workspace_id" to ToolValue.StringValue(artifact.workspaceId),
        "type" to ToolValue.StringValue(artifact.type.name.lowercase(Locale.ROOT)),
        "name" to ToolValue.StringValue(artifact.name),
        "media_type" to ToolValue.StringValue(artifact.mediaType),
        "sha256" to ToolValue.StringValue(artifact.sha256),
        "size_bytes" to ToolValue.NumberValue(artifact.sizeBytes.toDouble()),
        "producer_session_id" to ToolValue.StringValue(artifact.producerSessionId),
        "revision" to ToolValue.NumberValue(artifact.revision.toDouble()),
        "created_at_ms" to ToolValue.NumberValue(artifact.createdAtMillis.toDouble()),
    ),
)

private fun eventValue(event: EventEnvelope): ToolValue.ObjectValue = ToolValue.ObjectValue(
    mapOf(
        "event_id" to ToolValue.StringValue(event.eventId),
        "sequence" to ToolValue.NumberValue(event.sequence.toDouble()),
        "workspace_id" to ToolValue.StringValue(event.workspaceId),
        "mission_id" to ToolValue.StringValue(event.missionId),
        "event_type" to ToolValue.StringValue(event.eventType.name.lowercase(Locale.ROOT)),
        "actor_id" to ToolValue.StringValue(event.actorId),
        "session_id" to (event.sessionId?.let(ToolValue::StringValue) ?: ToolValue.NullValue),
        "causation_id" to (event.causationId?.let(ToolValue::StringValue) ?: ToolValue.NullValue),
        "revision" to ToolValue.NumberValue(event.revision.toDouble()),
        "policy_decision" to (event.policyDecision?.name?.lowercase(Locale.ROOT)?.let(ToolValue::StringValue) ?: ToolValue.NullValue),
        "payload_ref" to (event.payloadRef?.let(ToolValue::StringValue) ?: ToolValue.NullValue),
        "occurred_at_ms" to ToolValue.NumberValue(event.occurredAtMillis.toDouble()),
    ),
)

private fun ToolArguments.requireString(name: String): String =
    (values[name] as? ToolValue.StringValue)?.value?.trim()?.takeIf { it.isNotEmpty() }
        ?: fail("MISSING_OR_INVALID_$name")

private fun ToolArguments.long(name: String): Long? = (values[name] as? ToolValue.NumberValue)?.value?.let {
    require(it.isFinite() && it % 1.0 == 0.0 && it >= Long.MIN_VALUE && it <= Long.MAX_VALUE) {
        "Invalid integer parameter $name"
    }
    it.toLong()
}

private fun ToolArguments.requireLong(name: String): Long = long(name) ?: fail("MISSING_OR_INVALID_$name")

private fun ToolArguments.requireTaskStatus(name: String): TaskStatus = try {
    TaskStatus.valueOf(requireString(name).uppercase(Locale.ROOT))
} catch (_: IllegalArgumentException) {
    fail("INVALID_TASK_STATUS")
}

private fun ToolArguments.requireClaim(context: ToolInvocationContext): TaskClaim {
    val sessionId = context.sessionId ?: fail("SESSION_REQUIRED")
    val claimedSession = (values["agent_session_id"] as? ToolValue.StringValue)?.value
    check(claimedSession == null || claimedSession == sessionId) { "TASK_SESSION_DENIED" }
    return TaskClaim(
        taskId = requireString("task_id"),
        agentSessionId = sessionId,
        leaseId = requireString("lease_id"),
        expiresAtMillis = requireLong("expires_at_ms"),
        taskRevision = requireLong("task_revision"),
    )
}

private fun ToolArguments.requireMode(name: String): MissionMode = try {
    MissionMode.valueOf(requireString(name).uppercase(Locale.ROOT))
} catch (_: IllegalArgumentException) {
    fail("INVALID_MODE")
}

private fun ToolArguments.budget(): MissionBudget {
    val rawBudget = values["budget"] ?: return MissionBudget()
    val objectValue = rawBudget as? ToolValue.ObjectValue ?: fail("INVALID_BUDGET")
    fun number(name: String): Long? = objectValue.values[name]?.let { value ->
        (value as? ToolValue.NumberValue)?.value?.let { number ->
            require(number.isFinite() && number % 1.0 == 0.0 && number >= Long.MIN_VALUE && number <= Long.MAX_VALUE) {
                "Invalid budget integer $name"
            }
            number.toLong()
        } ?: fail("INVALID_BUDGET_$name")
    }
    fun positiveInt(name: String, default: Int): Int {
        val value = number(name) ?: return default
        require(value in 1..Int.MAX_VALUE) { "Invalid budget integer $name" }
        return value.toInt()
    }
    return MissionBudget(
        maxAgents = positiveInt("max_agents", 4),
        maxConcurrentTasks = positiveInt("max_concurrent_tasks", 4),
        maxDurationMillis = number("max_duration_ms") ?: 600_000L,
        maxCostMicros = number("max_cost_micros"),
    )
}

private fun ToolArguments.requireTasks(): List<TaskDraft> {
    val array = values["tasks"] as? ToolValue.ArrayValue ?: fail("MISSING_OR_INVALID_tasks")
    return array.values.mapIndexed { index, value ->
        val item = value as? ToolValue.ObjectValue ?: fail("INVALID_TASK_$index")
        fun string(name: String, required: Boolean = false): String? {
            val parsed = (item.values[name] as? ToolValue.StringValue)?.value?.trim()?.takeIf { it.isNotEmpty() }
            if (required && parsed == null) fail("MISSING_TASK_${name}_$index")
            return parsed
        }
        fun strings(name: String): Set<String> {
            val raw = item.values[name] ?: return emptySet()
            val values = (raw as? ToolValue.ArrayValue)?.values ?: fail("INVALID_TASK_${name}_$index")
            return values.map {
                (it as? ToolValue.StringValue)?.value?.trim()?.takeIf(String::isNotEmpty)
                    ?: fail("INVALID_TASK_${name}_$index")
            }.toSet()
        }
        val role = string("role")?.let {
            try { AgentRole.valueOf(it.uppercase(Locale.ROOT)) } catch (_: IllegalArgumentException) { fail("INVALID_TASK_ROLE_$index") }
        } ?: AgentRole.SPECIALIST
        TaskDraft(
            id = string("id") ?: java.util.UUID.randomUUID().toString(),
            title = string("title", required = true)!!,
            description = string("description") ?: "",
            role = role,
            dependencies = strings("dependencies"),
            requiredCapabilities = strings("required_capabilities"),
            assignedProfileId = string("assigned_profile_id"),
        )
    }
}

private fun runMissionTool(block: () -> ToolResult): ToolResult = try {
    block()
} catch (error: IllegalArgumentException) {
    failure("INVALID_ARGUMENT", error.message)
} catch (error: IllegalStateException) {
    failure("MISSION_OPERATION_REJECTED", error.message)
} catch (_: Throwable) {
    failure("MISSION_OPERATION_FAILED", null)
}

private fun success(vararg values: Pair<String, ToolValue>): ToolResult = ToolResult(
    values = mapOf("ok" to ToolValue.BooleanValue(true)) + values,
)

private fun failure(code: String, detail: String?): ToolResult = ToolResult(
    values = mapOf(
        "ok" to ToolValue.BooleanValue(false),
        "error" to ToolValue.StringValue(code),
        "detail" to (detail?.let(ToolValue::StringValue) ?: ToolValue.NullValue),
    ),
)

private fun fail(code: String): Nothing = throw IllegalArgumentException(code)
