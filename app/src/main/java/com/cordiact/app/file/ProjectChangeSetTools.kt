package com.cordiact.app.file

import com.cordiact.core.development.ProjectChangeSet
import com.cordiact.core.development.ProjectChangeSets
import com.cordiact.core.development.ProjectTaskReceipt
import com.cordiact.core.development.ProjectTextEdit
import com.cordiact.core.development.SessionProjectSelection
import com.cordiact.core.file.FILE_MANAGER_PLUGIN_ID
import com.cordiact.core.security.SecurityContext
import com.cordiact.core.security.ToolEffectClass
import com.cordiact.core.tool.GlobalToolPublication
import com.cordiact.core.tool.ToolActivationContext
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolDefinition
import com.cordiact.core.tool.ToolDefinitionRegistry
import com.cordiact.core.tool.ToolDescriptor
import com.cordiact.core.tool.ToolInputSchema
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolParameter
import com.cordiact.core.tool.ToolResult
import com.cordiact.core.tool.ToolValue
import com.cordiact.core.tool.ToolValueType.ARRAY
import com.cordiact.core.tool.ToolValueType.INTEGER
import com.cordiact.core.tool.ToolValueType.OBJECT
import com.cordiact.core.tool.ToolValueType.STRING
import com.cordiact.core.tool.ToolVisibilityGate

internal fun registerProjectChangeSetTools(
    registry: ToolDefinitionRegistry,
    changes: ProjectChangeSets,
    visible: (ToolActivationContext) -> Boolean,
    mayWrite: (SecurityContext) -> Boolean,
) {
    fun definition(
        suffix: String, name: String, description: String, inputs: List<ToolParameter>, writes: Boolean = false,
        rawSchema: String? = null,
        invoke: (SessionProjectSelection, ToolInvocationContext, ToolArguments) -> ToolResult,
    ): GlobalToolPublication {
        val id = "workspace.development.$suffix"
        val descriptor = ToolDescriptor(
            id, name, description, ToolInputSchema(inputs), FILE_MANAGER_PLUGIN_ID, defaultEnabled = true, concurrencySafe = false,
            rawInputSchemaJson = rawSchema,
        )
        return GlobalToolPublication(ToolDefinition(descriptor) { context, args ->
            val selection = requireNotNull(context.projectSelection) { "Select a project for this session" }
            try {
                invoke(selection, context, args)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (failure: Exception) {
                ToolResult(mapOf("error" to ToolValue.StringValue(failure.message?.take(400) ?: "Project operation failed")))
            }
        }, ToolVisibilityGate(visible),
            if (writes) ToolEffectClass.APPROVED_WORKSPACE_WRITE else ToolEffectClass.BOUNDED_WORKSPACE_READ)
    }

    fun writeAllowed(context: ToolInvocationContext): Boolean {
        val security = context.securityContext ?: return false
        val recheck = context.recheckApprovedWrite ?: return false
        recheck()
        return security.workspaceId == context.workspaceId && security.sessionId == context.sessionId && mayWrite(security)
    }

    val changeId = ToolParameter("changeId", STRING, required = true, maxLength = 36)
    val taskIdParameter = ToolParameter("taskId", STRING, required = true, maxLength = 36)
    registry.publishGlobalBatch(listOf(
        definition("authorize_project_task", "Authorize project task",
            "Ask the user to authorize this plan, exact paths, bounded patch applications and an optional JavaScript test entry. " +
                "Use the task ID for apply_change_set and verify_javascript.",
            listOf(
                ToolParameter("paths", ARRAY, required = true, itemType = STRING, minItems = 1, maxItems = 16),
                ToolParameter("applications", INTEGER, required = true, minimum = 1.0, maximum = 8.0),
                ToolParameter("plan", STRING, maxLength = 800, required = true),
                ToolParameter("verificationEntry", STRING, description = "Project-relative JavaScript test entry, if the plan includes verification."),
            ), writes = true,
        ) { selection, context, args ->
            val paths = (args.values["paths"] as ToolValue.ArrayValue).values.map { (it as ToolValue.StringValue).value }.toSet()
            val budget = (args.values["applications"] as ToolValue.NumberValue).value.toInt()
            val taskId = changes.authorizeTask(selection, paths, budget, { writeAllowed(context) }, {
                context.foregroundCurrent?.invoke() == true
            }, args.values.required("plan"), (args.values["verificationEntry"] as? ToolValue.StringValue)?.value)
            ToolResult(taskId?.let { mapOf("taskId" to ToolValue.StringValue(it)) }
                ?: mapOf("status" to ToolValue.StringValue("NOT_AUTHORIZED")))
        },
        definition("prepare_change_set", "Prepare project changes",
            "Prepare changes across existing project files. Map each project-relative path to its revision, oldText and newText. Returns a diff and change ID.",
            listOf(ToolParameter("edits", OBJECT, required = true, sensitive = true)),
            rawSchema = CHANGE_EDITS_SCHEMA,
        ) { selection, _, args ->
            val entries = (args.values["edits"] as ToolValue.ObjectValue).values.map { (path, value) ->
                val edit = (value as ToolValue.ObjectValue).values
                require(edit.keys == setOf("revision", "oldText", "newText")) { "An edit requires revision, oldText and newText" }
                ProjectTextEdit(path, edit.required("revision"), edit.required("oldText"), edit.required("newText"))
            }
            changes.prepare(selection, entries).result(includeDiff = true)
        },
        definition("apply_change_set", "Apply project changes",
            "Apply the prepared changes. Supply a task ID to use an existing task authorization, or ask for approval for this batch.",
            listOf(changeId, ToolParameter("taskId", STRING, maxLength = 36)), writes = true,
        ) { selection, context, args ->
            val taskId = (args.values["taskId"] as? ToolValue.StringValue)?.value
            changes.change(selection, args.values.required("changeId"), false, { writeAllowed(context) }, {
                context.foregroundCurrent?.invoke() == true
            }, taskId).result()
        },
        definition("undo_change_set", "Undo project changes",
            "Ask the user to restore originals for a change set whose modified files still match the recorded result.",
            listOf(changeId), writes = true,
        ) { selection, context, args ->
            changes.change(selection, args.values.required("changeId"), true, { writeAllowed(context) }, {
                context.foregroundCurrent?.invoke() == true
            }).result()
        },
        definition("project_task_status", "Read project task",
            "Read the current project plan, remaining change budget, latest verification and recent change-set receipts.",
            emptyList(),
        ) { selection, _, _ ->
            val status = changes.developmentStatus(selection)
            ToolResult(buildMap {
                status.task?.let { put("task", ToolValue.ObjectValue(it.toolValues())) }
                put("changes", ToolValue.ArrayValue(status.changes.map { receipt ->
                    ToolValue.ObjectValue(mapOf(
                        "changeId" to ToolValue.StringValue(receipt.id),
                        "state" to ToolValue.StringValue(receipt.state.name),
                        "files" to ToolValue.ArrayValue(receipt.paths.map { ToolValue.StringValue(it) }),
                    ))
                }))
            })
        },
        definition("finish_project_task", "Finish project task",
            "Close the current project task when the work and verification results are ready to hand back to the user.",
            listOf(taskIdParameter),
        ) { selection, _, args ->
            ToolResult(changes.closeTask(selection, args.values.required("taskId"), cancel = false).toolValues())
        },
        definition("change_set_status", "Read project change status",
            "Recover and inspect the recorded state of a staged, applied or interrupted project change set.",
            listOf(changeId),
        ) { selection, _, args -> changes.status(selection, args.values.required("changeId")).result() },
    ))
}

private fun Map<String, ToolValue>.required(key: String) =
    requireNotNull((get(key) as? ToolValue.StringValue)?.value) { "$key is required" }

private fun ProjectChangeSet.result(includeDiff: Boolean = false): ToolResult = ToolResult(buildMap {
    val filePaths = this@result.entries.map { it.path }
    put("changeId", ToolValue.StringValue(id))
    put("state", ToolValue.StringValue(state.name))
    put("files", ToolValue.ArrayValue(filePaths.map { ToolValue.StringValue(it) }))
    if (includeDiff) put("diff", ToolValue.StringValue(unifiedDiff()))
})

private val CHANGE_EDITS_SCHEMA = """
    {
      "type": "object",
      "required": ["edits"],
      "additionalProperties": false,
      "properties": {
        "edits": {
          "type": "object",
          "description": "Keys are project-relative paths",
          "minProperties": 1,
          "maxProperties": 8,
          "additionalProperties": {
            "type": "object",
            "required": ["revision", "oldText", "newText"],
            "additionalProperties": false,
            "properties": {
              "revision": {"type": "string"},
              "oldText": {"type": "string"},
              "newText": {"type": "string"}
            }
          }
        }
      }
    }
""".trimIndent()

private fun ProjectTaskReceipt.toolValues(): Map<String, ToolValue> = buildMap {
    put("taskId", ToolValue.StringValue(id))
    put("state", ToolValue.StringValue(state.name))
    put("plan", ToolValue.StringValue(plan))
    put("files", ToolValue.ArrayValue(paths.sorted().map { ToolValue.StringValue(it) }))
    put("applicationsRemaining", ToolValue.NumberValue(applicationsRemaining.toDouble()))
    put("verificationsRemaining", ToolValue.NumberValue((verificationBudget - verificationsUsed).coerceAtLeast(0).toDouble()))
    verificationEntry?.let { put("entry", ToolValue.StringValue(it)) }
    latestVerification?.let {
        put("verification", ToolValue.ObjectValue(mapOf(
            "entry" to ToolValue.StringValue(it.entry),
            "revision" to ToolValue.StringValue(it.revision),
            "status" to ToolValue.StringValue(it.status),
        )))
    }
}
