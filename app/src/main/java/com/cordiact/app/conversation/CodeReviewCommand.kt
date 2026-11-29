package com.cordiact.app.conversation

import com.cordiact.core.conversation.ModelCall
import com.cordiact.core.development.CodeReviewSource
import com.cordiact.core.development.GitHubPullRequestTarget
import com.cordiact.core.development.PullRequestReviewSource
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
    pullRequestReviews: PullRequestReviewSource,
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
            require(envelope.mentions.isEmpty() && envelope.attachments.isEmpty()) { "代码审查需要直接指定目标，不接受引用或附件" }
            // A GitHub #number can match a composer fill key. Only the user's literal command activates a remote read.
            val input = envelope.literalCommandInput.trim()
            val flag = input.takeWhile { !it.isWhitespace() }
            val argument = when (flag) {
                "--project", "--pr" -> input.removePrefix(flag).trimStart()
                else -> input
            }
            require(argument.isNotEmpty()) {
                if (flag == "--pr") "请输入公开 GitHub PR 地址或 OWNER/REPO#N"
                else "请输入补丁路径，或使用 /review --pr OWNER/REPO#N 审查公开 GitHub PR"
            }
            val workspaceId = envelope.context.workspaceId
            if (flag == "--pr") {
                val target = GitHubPullRequestTarget.parse(argument)
                val review = pullRequestReviews.read(workspaceId, target, defaults.reviewMaxPatchBytes(workspaceId))
                val call = submitter.submit(envelope.copy(codeReview = review), model, null, onEvent)
                return@InteractionCommandExecutor CommandExecutionResult(completed = false, modelCall = call)
            }
            require(envelope.submittedText == envelope.originalText) { "代码审查需要直接指定补丁路径" }

            fun review(project: WorkspaceProjectBinding?): ModelCall {
                val path = project?.let { projects.resolvePatch(it, argument) } ?: argument
                val review = source.read(workspaceId, path, defaults.reviewMaxPatchBytes(workspaceId), project?.id)
                return submitter.submit(envelope.copy(codeReview = review), model, null, onEvent)
            }

            val call = sessionProjects.withCurrentScope(workspaceId, envelope.context.sessionId) { boundProject ->
                when {
                    boundProject != null -> review(boundProject)
                    flag == "--project" -> {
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
