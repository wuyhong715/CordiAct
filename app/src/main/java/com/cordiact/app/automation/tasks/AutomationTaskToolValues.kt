package com.cordiact.app.automation.tasks

import com.cordiact.core.automation.AutomationRun
import com.cordiact.core.automation.AutomationTask
import com.cordiact.core.automation.TaskTrigger
import com.cordiact.core.tool.ToolValue
import java.lang.reflect.Modifier

internal fun taskValue(task: AutomationTask): ToolValue.ObjectValue = ToolValue.ObjectValue(
    linkedMapOf(
        "id" to ToolValue.StringValue(task.id),
        "workspace_id" to ToolValue.StringValue(task.workspaceId),
        "name" to ToolValue.StringValue(task.name),
        "prompt" to ToolValue.StringValue(task.prompt),
        "trigger" to triggerValue(task.trigger),
        "destination" to ToolValue.StringValue(task.destination.name),
        "target_session_id" to nullableString(task.targetSessionId),
        "enabled" to ToolValue.BooleanValue(task.enabled),
        "next_fire_at" to nullableLong(task.nextFireAt),
        "revision" to ToolValue.NumberValue(task.revision.toDouble()),
        "max_duration_minutes" to ToolValue.NumberValue(task.maxDurationMinutes.toDouble()),
        "max_tool_rounds" to ToolValue.NumberValue(task.maxToolRounds.toDouble()),
        "created_at" to ToolValue.NumberValue(task.createdAt.toDouble()),
        "updated_at" to ToolValue.NumberValue(task.updatedAt.toDouble()),
    ),
)

private fun triggerValue(trigger: TaskTrigger): ToolValue.ObjectValue = ToolValue.ObjectValue(
    linkedMapOf(
        "kind" to ToolValue.StringValue(trigger.kind.name),
        "at_millis" to nullableLong(trigger.atMillis),
        "interval_minutes" to nullableLong(trigger.intervalMinutes),
        "local_time" to ToolValue.StringValue(trigger.localTime),
        "weekdays" to ToolValue.ArrayValue(
            trigger.weekdays.sorted().map { ToolValue.NumberValue(it.toDouble()) },
        ),
        "timezone" to ToolValue.StringValue(trigger.zoneId),
    ),
)

internal fun runValue(run: AutomationRun): ToolValue = toToolValue(run)

private fun nullableString(value: String?): ToolValue =
    value?.let(ToolValue::StringValue) ?: ToolValue.NullValue

private fun nullableLong(value: Long?): ToolValue =
    value?.let { ToolValue.NumberValue(it.toDouble()) } ?: ToolValue.NullValue


internal fun automationValueWithJson(key: String, value: ToolValue): Map<String, ToolValue> =
    linkedMapOf(key to value, "json" to ToolValue.StringValue(toolValueJson(value)))

/** Converts arbitrary runtime values (including AutomationRun) into the tool value tree. */
private fun toToolValue(value: Any?, depth: Int = 0): ToolValue = when {
    value == null -> ToolValue.NullValue
    value is ToolValue -> value
    value is String -> ToolValue.StringValue(value)
    value is Boolean -> ToolValue.BooleanValue(value)
    value is Number -> ToolValue.NumberValue(value.toDouble())
    value is Enum<*> -> ToolValue.StringValue(value.name)
    value is Map<*, *> && depth < MAX_VALUE_DEPTH -> ToolValue.ObjectValue(
        value.entries.associateTo(linkedMapOf()) { (key, item) ->
            key.toString() to toToolValue(item, depth + 1)
        },
    )
    value is Iterable<*> && depth < MAX_VALUE_DEPTH -> ToolValue.ArrayValue(
        value.map { toToolValue(it, depth + 1) },
    )
    value is Array<*> && depth < MAX_VALUE_DEPTH -> ToolValue.ArrayValue(
        value.map { toToolValue(it, depth + 1) },
    )
    depth < MAX_VALUE_DEPTH -> reflectiveObject(value, depth)
    else -> ToolValue.StringValue(value.toString())
}

private fun reflectiveObject(value: Any, depth: Int): ToolValue.ObjectValue {
    val values = linkedMapOf<String, ToolValue>()
    value.javaClass.declaredFields
        .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }
        .forEach { field ->
            try {
                field.isAccessible = true
                values[field.name] = toToolValue(field.get(value), depth + 1)
            } catch (_: Exception) {
                // Host implementation detail; skip values the JVM refuses to expose.
            }
        }
    return ToolValue.ObjectValue(values)
}

private const val MAX_VALUE_DEPTH = 5

/** Small JSON serializer used for the human/model-readable `json` mirror; no secrets are added. */
private fun toolValueJson(value: ToolValue): String = buildString { appendToolValue(this, value) }

private fun appendToolValue(out: StringBuilder, value: ToolValue) {
    when (value) {
        ToolValue.NullValue -> out.append("null")
        is ToolValue.StringValue -> out.append(jsonQuote(value.value))
        is ToolValue.NumberValue -> {
            val number = value.value
            if (number.isFinite() && number == number.toLong().toDouble()) {
                out.append(number.toLong())
            } else {
                out.append(number)
            }
        }
        is ToolValue.BooleanValue -> out.append(value.value)
        is ToolValue.ArrayValue -> {
            out.append('[')
            value.values.forEachIndexed { index, item ->
                if (index > 0) out.append(',')
                appendToolValue(out, item)
            }
            out.append(']')
        }
        is ToolValue.ObjectValue -> {
            out.append('{')
            var first = true
            value.values.forEach { (key, item) ->
                if (!first) out.append(',')
                first = false
                out.append(jsonQuote(key)).append(':')
                appendToolValue(out, item)
            }
            out.append('}')
        }
    }
}

private fun jsonQuote(value: String): String = buildString {
    append('"')
    value.forEach { character ->
        when (character) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (character.code < 0x20) append("\\u%04x".format(character.code)) else append(character)
        }
    }
    append('"')
}
