package com.cordiact.app.file

import com.cordiact.core.development.DevelopmentException
import com.cordiact.core.development.DevelopmentService
import com.cordiact.core.development.ProjectPatchOperation
import com.cordiact.core.development.ProjectPatchService
import com.cordiact.core.development.ProjectPatchState
import com.cordiact.core.file.FILE_MANAGER_PLUGIN_ID
import com.cordiact.core.file.WorkspaceFileException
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
import com.cordiact.core.tool.ToolValueType.STRING
import com.cordiact.core.tool.ToolVisibilityGate

internal const val PREPARE_PROJECT_PATCH_TOOL_ID = "workspace.development.prepare_project_patch"
internal const val APPLY_PROJECT_PATCH_TOOL_ID = "workspace.development.apply_project_patch"
internal const val PROJECT_PATCH_STATUS_TOOL_ID = "workspace.development.project_patch_status"

internal fun registerProjectPatchTools(
    registry: ToolDefinitionRegistry,
    patches: ProjectPatchService,
    projectVisible: (ToolActivationContext) -> Boolean,
    statusVisible: (ToolActivationContext) -> Boolean,
    mayWrite: (SecurityContext) -> Boolean,
) {
    fun tool(
        id: String, name: String, description: String, parameters: List<ToolParameter>,
        visible: (ToolActivationContext) -> Boolean, effect: ToolEffectClass,
        execute: (ToolInvocationContext, String, ToolArguments) -> ToolResult,
    ) = GlobalToolPublication(
        ToolDefinition(ToolDescriptor(id, name, description, ToolInputSchema(parameters), FILE_MANAGER_PLUGIN_ID,
            defaultEnabled = true, concurrencySafe = true)) { context, arguments ->
            try {
                val sessionId = requireNotNull(context.sessionId) { "A user conversation is required" }
                execute(context, sessionId, arguments)
            } catch (error: DevelopmentException) {
                patchError(error.code.name, error.message)
            } catch (error: WorkspaceFileException) {
                patchError(error.code.name, error.message)
            } catch (error: IllegalArgumentException) {
                patchError("INVALID_ARGUMENT", error.message)
            }
        }, ToolVisibilityGate(visible), effect,
    )

    val operationId = ToolParameter("operationId", STRING, required = true, maxLength = 64, description = "ID from prepare_project_patch.")
    registry.publishGlobalBatch(listOf(
        tool(PREPARE_PROJECT_PATCH_TOOL_ID, "Prepare project patch",
            "Prepare one exact replacement in an existing project file. Returns an operation ID. Leaves the file intact.",
            listOf(ToolParameter("path", STRING, required = true, description = "Project-relative file."),
                ToolParameter("revision", STRING, required = true, description = "Revision from read_lines."),
                ToolParameter("oldText", STRING, required = true, maxLength = DevelopmentService.MAX_PATCH_CHARS,
                    sensitive = true, description = "One exact occurrence."),
                ToolParameter("newText", STRING, required = true, maxLength = DevelopmentService.MAX_PATCH_CHARS,
                    sensitive = true, description = "Replacement text, or empty for deletion.")),
            projectVisible, ToolEffectClass.BOUNDED_WORKSPACE_READ,
        ) { context, session, args ->
            val selection = requireNotNull(context.projectSelection) { "Select a project for this session" }
            if (context.foregroundCurrent?.invoke() != true) return@tool patchError("FOREGROUND_REQUIRED", "Open the project conversation")
            patches.prepare(context.workspaceId, session, selection, args.required("path"), args.required("revision"),
                args.required("oldText"), args.required("newText")).result()
        },
        tool(APPLY_PROJECT_PATCH_TOOL_ID, "Apply project patch",
            "Request user approval for the prepared replacement, then apply it once if the revision still matches.",
            listOf(operationId), projectVisible, ToolEffectClass.APPROVED_WORKSPACE_WRITE,
        ) { context, session, args ->
            val selection = requireNotNull(context.projectSelection) { "Select a project for this session" }
            val security = requireNotNull(context.securityContext) { "The host permission profile is required" }
            val recheck = checkNotNull(context.recheckApprovedWrite) { "Patch tool admission is unavailable" }
            val foregroundCurrent = context.foregroundCurrent ?: return@tool patchError("FOREGROUND_REQUIRED", "Open the project conversation")
            patches.apply(context.workspaceId, session, selection, args.required("operationId"), mayWrite = {
                recheck()
                security.workspaceId == context.workspaceId && security.sessionId == session && mayWrite(security)
            }, approvalCurrent = foregroundCurrent, reviewMaxBytes = context.appliedPatchReviewMaxBytes,
                onAppliedReviewInput = context.appliedPatchReviewInput).let { it.result(ok = it.state == ProjectPatchState.APPLIED) }
        },
        tool(PROJECT_PATCH_STATUS_TOOL_ID, "Read project patch result",
            "Read the recorded state and revisions for a patch operation in this conversation.",
            listOf(operationId), statusVisible, ToolEffectClass.BOUNDED_WORKSPACE_READ,
        ) { context, session, args -> patches.status(context.workspaceId, session, args.required("operationId")).result() },
    ))
}

private fun ToolArguments.required(key: String): String = requireNotNull((values[key] as? ToolValue.StringValue)?.value) { "$key is required" }

private fun ProjectPatchOperation.result(ok: Boolean = true) = ToolResult(buildMap {
    put("ok", ToolValue.BooleanValue(ok))
    put("operationId", ToolValue.StringValue(id))
    put("state", ToolValue.StringValue(state.name))
    put("path", ToolValue.StringValue(path))
    put("line", ToolValue.NumberValue(line.toDouble()))
    put("expectedRevision", ToolValue.StringValue(expectedRevision))
    put("resultDigest", ToolValue.StringValue(resultDigest))
    resultRevision?.let { put("resultRevision", ToolValue.StringValue(it)) }
    reason?.let { put("reason", ToolValue.StringValue(it)) }
})

private fun patchError(code: String, message: String?) = ToolResult(mapOf(
    "error" to ToolValue.ObjectValue(mapOf("code" to ToolValue.StringValue(code), "message" to ToolValue.StringValue(message.orEmpty()))),
))
