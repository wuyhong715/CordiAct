package com.cordiact.app.conversation

import com.cordiact.core.conversation.ModelCall
import com.cordiact.core.development.CodeReviewInput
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
    reviewProjectChanges: (WorkspaceProjectBinding, Int) -> CodeReviewInput,
    reviewHostTask: ((String, String, Int, (CodeReviewInput) -> ModelCall) -> ModelCall)?,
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
            val workspaceId = envelope.context.workspaceId
            val limit = defaults.reviewMaxPatchBytes(workspaceId)
            if (flag == "--pr") {
                require(argument.isNotEmpty()) { "请输入公开 GitHub PR 地址或 OWNER/REPO#N" }
                val target = GitHubPullRequestTarget.parse(argument)
                val review = pullRequestReviews.read(workspaceId, target, limit)
                val call = submitter.submit(envelope.copy(codeReview = review), model, null, onEvent)
                return@InteractionCommandExecutor CommandExecutionResult(completed = false, modelCall = call)
            }
            require(envelope.submittedText == envelope.originalText) { "代码审查需要直接指定目标" }
            if (flag == "--host") {
                require(input == "--host") { "请直接使用 /review --host 审查宿主任务差异" }
                val review = checkNotNull(reviewHostTask) { "此客户端无法访问宿主任务。Android 客户端需要 Android 10 或更高版本。" }
                val call = review(workspaceId, envelope.context.sessionId, limit) {
                    submitter.submit(envelope.copy(codeReview = it), model, null, onEvent)
                }
                return@InteractionCommandExecutor CommandExecutionResult(completed = false, modelCall = call)
            }
            if (flag == "--changes") {
                require(input == "--changes") { "请直接使用 /review --changes 审查当前项目改动" }
                val sessionId = envelope.context.sessionId
                val selection = checkNotNull(sessionProjects.currentSelection(workspaceId, sessionId)) {
                    "请先在「会话项目」中绑定已导入的项目。"
                }
                val bound = sessionProjects.withSelectedScope(workspaceId, sessionId, selection) { checkNotNull(it) }
                val review = reviewProjectChanges(bound, limit)
                val call = sessionProjects.withSelectedScope(workspaceId, sessionId, selection) {
                    submitter.submit(envelope.copy(codeReview = review), model, null, onEvent)
                }
                return@InteractionCommandExecutor CommandExecutionResult(completed = false, modelCall = call)
            }
            require(argument.isNotEmpty()) { "请输入补丁路径，或使用 /review --pr、--changes 或 --host" }

            fun review(project: WorkspaceProjectBinding?): ModelCall {
                val path = project?.let { projects.resolvePatch(it, argument) } ?: argument
                val review = source.read(workspaceId, path, limit, project?.id)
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
