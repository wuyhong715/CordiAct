package com.cordiact.app.conversation

import com.cordiact.core.conversation.ModelCall
import com.cordiact.core.development.CodeReviewSource
import com.cordiact.core.development.SessionProjectBindings
import com.cordiact.core.development.WorkspaceProjectBinding
import com.cordiact.core.development.WorkspaceProjectBindings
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
    projects: WorkspaceProjectBindings,
    sessionProjects: SessionProjectBindings,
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
            val input = envelope.commandInput.trim()
            val projectFlag = input.takeWhile { !it.isWhitespace() } == "--project"
            val argument = if (projectFlag) input.removePrefix("--project").trimStart() else input
            require(argument.isNotEmpty()) { "请输入补丁路径，例如 /review changes.patch，也可用 /review --project changes.patch" }
            require(envelope.mentions.isEmpty() && envelope.attachments.isEmpty() &&
                envelope.submittedText == envelope.originalText) { "代码审查需要直接指定补丁路径" }
            val workspaceId = envelope.context.workspaceId
            fun review(project: WorkspaceProjectBinding?): ModelCall {
                val path = project?.let { projects.resolvePatch(it, argument) } ?: argument
                val review = source.read(workspaceId, path, defaults.reviewMaxPatchBytes(workspaceId), project?.id)
                return submitter.submit(envelope.copy(codeReview = review), model, null, onEvent)
            }

            val call = sessionProjects.withCurrentScope(workspaceId, envelope.context.sessionId) { boundProject ->
                when {
                    boundProject != null -> review(boundProject)
                    projectFlag -> {
                        val project = checkNotNull(projects.current(workspaceId)) { "请先在工作区设置中登记项目目录" }
                        projects.withCurrent(project) { review(project) }
                    }
                    else -> review(null)
                }
            }
            CommandExecutionResult(completed = false, modelCall = call)
        },
    )
}
