package com.cordiact.app.conversation

import com.cordiact.core.development.CodeReviewSource
import com.cordiact.core.file.WorkspaceFileService
import com.cordiact.core.settings.WorkspaceDefaults
import com.cordiact.interaction.CommandDescriptor
import com.cordiact.interaction.CommandExecutionResult
import com.cordiact.interaction.INTERACTION_PLUGIN_ID
import com.cordiact.interaction.InteractionCommandExecutor

internal const val CODE_REVIEW_COMMAND_ID = "core.interaction.review"

internal fun codeReviewCommand(
    files: WorkspaceFileService,
    projectedDirectory: String?,
): CommandDescriptor {
    val defaults = WorkspaceDefaults(files)
    val source = CodeReviewSource(files, projectedDirectory)
    return CommandDescriptor(
        id = CODE_REVIEW_COMMAND_ID,
        name = "review",
        aliases = setOf("审查"),
        ownerPluginId = INTERACTION_PLUGIN_ID,
        requiredCapabilities = setOf("interaction.execute"),
        allowsEmptyBody = true,
        executor = InteractionCommandExecutor { envelope, model, submitter, onEvent ->
            val path = envelope.commandInput.trim()
            require(path.isNotEmpty()) { "请提供工作区中的补丁路径，例如 /review changes.patch" }
            require(envelope.mentions.isEmpty() && envelope.attachments.isEmpty() &&
                envelope.submittedText == envelope.originalText) { "代码审查需要直接指定补丁路径" }
            val workspaceId = envelope.context.workspaceId
            val review = source.read(workspaceId, path, defaults.reviewMaxPatchBytes(workspaceId))
            val call = submitter.submit(envelope.copy(codeReview = review), model, null, onEvent)
            CommandExecutionResult(completed = false, modelCall = call)
        },
    )
}
