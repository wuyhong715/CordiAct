package com.cordiact.app.automation.tasks

import com.cordiact.core.plugin.PluginSpec
import com.cordiact.core.plugin.PluginTarget
import com.cordiact.core.tool.ToolDescriptor
import com.cordiact.core.tool.ToolInputSchema
import com.cordiact.core.tool.ToolParameter
import com.cordiact.core.tool.ToolValueType
import java.time.Instant

const val TASK_PLUGIN_ID = "automation-tasks"
const val TASK_CAPABILITY = "automation.tasks"
private const val TASK_TOOL_ID = "automation.tasks"
private const val TASK_TOOL_NAME = "automation_tasks"
private const val TASK_PLUGIN_VERSION = "0.1.0"

/** Plugin declaration for the automation task tool surface. */
fun automationTasksPluginSpec(): PluginSpec = PluginSpec(
    id = TASK_PLUGIN_ID,
    version = TASK_PLUGIN_VERSION,
    target = PluginTarget.ANDROID_NATIVE,
    requestedCapabilities = setOf(TASK_CAPABILITY),
    dependencies = setOf("core.tool-manager"),
)

internal fun automationTasksDescriptor(): ToolDescriptor = ToolDescriptor(
    id = TASK_TOOL_ID,
    name = TASK_TOOL_NAME,
    description = "Manage scheduled automation tasks for the current workspace. " +
        "Actions: list, create, edit, pause, resume, run_now, history, cancel, delete. " +
        "Triggers support once, interval, daily and weekly schedules. " +
        "DESTRUCTIVE: delete permanently removes the task and its run history; delete requires confirm=true.",
    inputSchema = ToolInputSchema(
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ToolValueType.STRING,
                required = true,
                description = "Operation to perform.",
                enumValues = listOf(
                    "list",
                    "create",
                    "edit",
                    "pause",
                    "resume",
                    "run_now",
                    "history",
                    "cancel",
                    "delete",
                ),
            ),
            ToolParameter(
                name = "id",
                type = ToolValueType.STRING,
                description = "Automation task id. Required for edit, pause, resume, run_now and delete; optional for history.",
            ),
            ToolParameter(
                name = "run_id",
                type = ToolValueType.STRING,
                description = "Automation run id, required for cancel.",
            ),
            ToolParameter(
                name = "name",
                type = ToolValueType.STRING,
                description = "Human-readable task name (create) or replacement name (edit).",
            ),
            ToolParameter(
                name = "prompt",
                type = ToolValueType.STRING,
                description = "Prompt sent to the agent when the task fires.",
            ),
            ToolParameter(
                name = "trigger_kind",
                type = ToolValueType.STRING,
                description = "Schedule kind: once, interval, daily or weekly.",
                enumValues = listOf("once", "interval", "daily", "weekly"),
            ),
            ToolParameter(
                name = "at",
                type = ToolValueType.STRING,
                description = "For a once trigger: ISO-8601 Instant, for example 2026-11-18T01:00:00Z.",
            ),
            ToolParameter(
                name = "interval_minutes",
                type = ToolValueType.INTEGER,
                description = "For an interval trigger: minutes between runs (minimum 15).",
                minimum = 15.0,
            ),
            ToolParameter(
                name = "local_time",
                type = ToolValueType.STRING,
                description = "For daily/weekly triggers: local wall-clock time in HH:mm form.",
            ),
            ToolParameter(
                name = "weekdays",
                type = ToolValueType.ARRAY,
                description = "For a weekly trigger: ISO weekdays, 1=Monday through 7=Sunday.",
                itemType = ToolValueType.INTEGER,
                minItems = 1,
                maxItems = 7,
            ),
            ToolParameter(
                name = "timezone",
                type = ToolValueType.STRING,
                description = "IANA timezone id for daily/weekly triggers. Default Asia/Shanghai.",
            ),
            ToolParameter(
                name = "destination",
                type = ToolValueType.STRING,
                description = "Where runs go: new for a fresh session, existing for target_session_id.",
                enumValues = listOf("new", "existing"),
            ),
            ToolParameter(
                name = "target_session_id",
                type = ToolValueType.STRING,
                description = "Existing, unarchived session id in this workspace. Required when destination=existing.",
            ),
            ToolParameter(
                name = "max_duration_minutes",
                type = ToolValueType.INTEGER,
                description = "Maximum run duration in minutes (1-8 on Android background).",
                minimum = 1.0,
                maximum = 8.0,
            ),
            ToolParameter(
                name = "max_tool_rounds",
                type = ToolValueType.INTEGER,
                description = "Maximum tool rounds per run (1-50).",
                minimum = 1.0,
                maximum = 50.0,
            ),
            ToolParameter(
                name = "expected_revision",
                type = ToolValueType.INTEGER,
                description = "Required for edit: revision returned by list/create. Guards against lost updates.",
                minimum = 1.0,
            ),
            ToolParameter(
                name = "confirm",
                type = ToolValueType.BOOLEAN,
                description = "Required for delete. Must be exactly true to permanently delete the task.",
            ),
        ),
        allowAdditional = false,
    ),
    ownerPluginId = TASK_PLUGIN_ID,
    defaultEnabled = true,
    requiredCapabilities = setOf(TASK_CAPABILITY),
    timeoutMs = 30_000L,
    concurrencySafe = false,
)
