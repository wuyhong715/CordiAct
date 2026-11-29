package com.cordiact.core.development

import com.cordiact.core.action.ApprovalGateway
import com.cordiact.core.action.ApprovalOwner
import com.cordiact.core.action.ApprovalRequest
import com.cordiact.core.development.ProjectPatchOperationStore.Companion.MAX_RECENT_OPERATIONS
import com.cordiact.core.file.WorkspaceFileException
import com.cordiact.core.file.WorkspaceFileService
import com.google.gson.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.UUID

/** Human-approved exact text replacement in one existing project file. */
class ProjectPatchService(
    private val files: WorkspaceFileService,
    private val projects: WorkspaceProjectBindings,
    private val sessions: SessionProjectBindings,
    private val store: ProjectPatchOperationStore,
    private val approval: ApprovalGateway,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val approvalTimeoutMillis: Long = 60_000L,
    private val proposalTtlMillis: Long = 15 * 60_000L,
) {
    init {
        require(approvalTimeoutMillis > 0 && proposalTtlMillis > 0)
    }

    fun prepare(
        workspaceId: String, sessionId: String, selection: SessionProjectSelection, path: String,
        expectedRevision: String, oldText: String, newText: String,
    ): ProjectPatchOperation {
        requireOwner(workspaceId, sessionId, selection)
        validateTextReplacement(oldText, newText)
        if ('\u0000' in oldText || '\u0000' in newText ||
            !Charsets.UTF_8.newEncoder().canEncode(oldText) || !Charsets.UTF_8.newEncoder().canEncode(newText)) {
            throw DevelopmentException(DevelopmentException.Code.INVALID_UTF8, "Patch text must be valid UTF-8 without NUL characters")
        }
        expirePrepared()
        return sessions.withExpected(workspaceId, sessionId, selection) { project ->
            val workspacePath = projects.resolvePatch(requireNotNull(project), path)
            val replacement = replacement(workspaceId, workspacePath, expectedRevision, oldText, newText)
            val now = clockMillis()
            ProjectPatchOperation(
                UUID.randomUUID().toString(), workspaceId, sessionId, selection.projectId, selection.selectionId,
                path, replacement.line, expectedRevision, replacement.digest, oldText, newText,
                ProjectPatchState.PREPARED, now, now,
            ).also(store::insert)
        }
    }

    fun apply(
        workspaceId: String, sessionId: String, selection: SessionProjectSelection, operationId: String,
        mayWrite: () -> Boolean, approvalCurrent: () -> Boolean = { true },
        reviewMaxBytes: Int = CodeReviewSource.DEFAULT_PATCH_BYTES,
        onAppliedReviewInput: ((CodeReviewInput) -> Unit)? = null,
    ): ProjectPatchOperation {
        requireOwner(workspaceId, sessionId, selection)
        val operation = status(workspaceId, sessionId, operationId)
        if (operation.state != ProjectPatchState.PREPARED) return operation
        if (operation.projectId != selection.projectId || operation.selectionId != selection.selectionId || remainingTtl(operation) <= 0) {
            return terminate(operation, ProjectPatchState.STALE, "Prepare the patch again for the current project and file revision")
        }
        if (!allowed(approvalCurrent)) return terminate(operation, ProjectPatchState.CANCELLED, "Patch approval is no longer current")
        if (!allowed(mayWrite)) return terminate(operation, ProjectPatchState.REJECTED, "Writing is not authorized")
        try {
            sessions.withExpected(workspaceId, sessionId, selection) { project ->
                recheckReplacement(projects.resolvePatch(requireNotNull(project), operation.path), operation)
            }
        } catch (failure: Exception) {
            return terminateBeforeWrite(operation, failure)
        }
        if (!allowed(approvalCurrent)) return terminate(operation, ProjectPatchState.CANCELLED, "Patch approval is no longer current")
        val timeout = minOf(approvalTimeoutMillis, remainingTtl(operation))
        if (timeout <= 0) return terminate(operation, ProjectPatchState.STALE, "Patch proposal expired")
        if (!store.transition(operationId, ProjectPatchState.PREPARED, ProjectPatchState.WAITING_APPROVAL, clockMillis())) {
            return status(workspaceId, sessionId, operationId)
        }
        val waiting = operation.copy(state = ProjectPatchState.WAITING_APPROVAL)
        val decision = try {
            approval.requestApproval(approvalRequest(waiting, approvalCurrent), timeout)
        } catch (failure: Exception) {
            return terminateBeforeWrite(waiting, failure)
        }
        if (!allowed(approvalCurrent)) return terminate(waiting, ProjectPatchState.CANCELLED, "Patch approval is no longer current")
        if (remainingTtl(waiting) <= 0) return terminate(waiting, ProjectPatchState.STALE, "Patch proposal expired")
        if (!decision.approved) return terminate(waiting, ProjectPatchState.REJECTED, "Patch approval was not granted")
        var applying: ProjectPatchOperation? = null
        var appliedReplacement: Replacement? = null
        val outcome = try {
            sessions.withExpected(workspaceId, sessionId, selection) { project ->
                val currentProject = requireNotNull(project)
                val workspacePath = projects.resolvePatch(currentProject, waiting.path)
                val replacement = recheckReplacement(workspacePath, waiting, retainOriginal = onAppliedReviewInput != null)
                if (remainingTtl(waiting) <= 0) return@withExpected terminate(waiting, ProjectPatchState.STALE, "Patch proposal expired")
                if (!allowed(approvalCurrent)) return@withExpected terminate(waiting, ProjectPatchState.CANCELLED, "Patch approval is no longer current")
                if (!allowed(mayWrite)) return@withExpected terminate(waiting, ProjectPatchState.REJECTED, "Writing is not authorized")
                if (!store.transition(waiting.id, waiting.state, ProjectPatchState.APPLYING, clockMillis())) {
                    return@withExpected status(workspaceId, sessionId, waiting.id)
                }
                val started = waiting.copy(state = ProjectPatchState.APPLYING)
                applying = started
                if (!allowed(approvalCurrent)) return@withExpected terminate(started, ProjectPatchState.CANCELLED, "Patch approval is no longer current")
                if (!allowed(mayWrite)) return@withExpected terminate(started, ProjectPatchState.REJECTED, "Writing is not authorized")
                if (remainingTtl(started) <= 0) return@withExpected terminate(started, ProjectPatchState.STALE, "Patch proposal expired")
                write(started, workspacePath, replacement, onOwnApplied = onAppliedReviewInput?.let {
                    { appliedReplacement = replacement }
                }) {
                    if (!allowed(mayWrite)) throw WorkspaceFileException(
                        WorkspaceFileException.Code.WRITE_AUTHORIZATION_CHANGED, "Writing is not authorized",
                    )
                    if (remainingTtl(started) <= 0) throw WorkspaceFileException(
                        WorkspaceFileException.Code.REVISION_CONFLICT, "The patch proposal expired",
                    )
                    if (!allowed(approvalCurrent)) throw WorkspaceFileException(
                        WorkspaceFileException.Code.OPERATION_CANCELLED, "Patch approval is no longer current",
                    )
                }
            }
        } catch (failure: Exception) {
            applying?.let {
                return terminate(it, ProjectPatchState.UNKNOWN, "File replacement receipt could not be confirmed")
            }
            return terminateBeforeWrite(waiting, failure)
        }
        val captured = appliedReplacement
        if (onAppliedReviewInput != null && captured != null) {
            try {
                val input = codeReviewAppliedPatchInput(outcome, checkNotNull(captured.original), captured.bytes, reviewMaxBytes)
                onAppliedReviewInput(input)
            } catch (failure: Exception) {
                if (failure is InterruptedException) Thread.currentThread().interrupt()
                // A review failure cannot change the confirmed write receipt.
            }
        }
        return outcome
    }

    fun status(workspaceId: String, sessionId: String, operationId: String): ProjectPatchOperation =
        expireIfNeeded(loadOwnedOperation(workspaceId, sessionId, operationId))

    private fun loadOwnedOperation(workspaceId: String, sessionId: String, operationId: String): ProjectPatchOperation =
        store.get(operationId)?.takeIf { it.workspaceId == workspaceId && it.sessionId == sessionId }
            ?: throw DevelopmentException(DevelopmentException.Code.INVALID_ARGUMENT, "Unknown project patch")

    fun recent(workspaceId: String, sessionId: String, limit: Int = MAX_RECENT_OPERATIONS): List<ProjectPatchOperation> {
        require(limit in 1..MAX_RECENT_OPERATIONS)
        return store.recent(workspaceId, sessionId, limit).map { expireIfNeeded(it).copy(oldText = null, newText = null) }
    }

    private fun expireIfNeeded(operation: ProjectPatchOperation): ProjectPatchOperation =
        if (operation.state == ProjectPatchState.PREPARED && remainingTtl(operation) <= 0)
            terminate(operation, ProjectPatchState.STALE, "Patch proposal expired")
        else operation

    fun recoverInterrupted() {
        expirePrepared()
        for (operation in store.interrupted()) {
            when (operation.state) {
                ProjectPatchState.WAITING_APPROVAL ->
                    terminate(operation, ProjectPatchState.CANCELLED, "Approval was interrupted by process shutdown")
                ProjectPatchState.APPLYING ->
                    terminate(operation, ProjectPatchState.UNKNOWN, "The process ended before the file replacement was confirmed")
                else -> Unit
            }
        }
    }

    private fun expirePrepared() {
        val now = clockMillis()
        store.expirePrepared(now - proposalTtlMillis, now)
    }

    private fun approvalRequest(operation: ProjectPatchOperation, approvalCurrent: () -> Boolean): ApprovalRequest =
        ApprovalRequest(
            id = "project-patch:${operation.id}",
            toolName = "workspace.development.apply_project_patch",
            summary = "替换项目文件 ${approvalText(operation.path)} 第 ${operation.line} 行起的精确文本",
            details = linkedMapOf(
                "替换前" to approvalText(checkNotNull(operation.oldText)),
                "替换后" to approvalText(checkNotNull(operation.newText)),
                "操作" to operation.id,
                "项目" to operation.projectId,
                "文件" to approvalText(operation.path),
                "原文件修订" to operation.expectedRevision,
                "新文件 SHA-256" to operation.resultDigest,
            ),
            riskLevel = ApprovalRequest.RiskLevel.HIGH,
            owner = ApprovalOwner(operation.workspaceId, operation.sessionId),
            isCurrent = approvalCurrent,
        )

    private fun write(
        operation: ProjectPatchOperation, path: String, replacement: Replacement,
        onOwnApplied: (() -> Unit)?, beforeCommit: () -> Unit,
    ): ProjectPatchOperation {
        val result = try {
            files.replaceExistingAtomically(operation.workspaceId, path, replacement.bytes, operation.expectedRevision, beforeCommit)
        } catch (failure: WorkspaceFileException) {
            return when (failure.code) {
                in STALE_FILE_ERRORS ->
                    terminate(operation, ProjectPatchState.STALE, failure.message ?: "File revision changed")
                WorkspaceFileException.Code.OPERATION_CANCELLED ->
                    terminate(operation, ProjectPatchState.CANCELLED, "Patch approval is no longer current")
                WorkspaceFileException.Code.WRITE_AUTHORIZATION_CHANGED ->
                    terminate(operation, ProjectPatchState.REJECTED, "Writing is not authorized")
                WorkspaceFileException.Code.ATOMIC_REPLACEMENT_UNAVAILABLE ->
                    terminate(operation, ProjectPatchState.FAILED, "The device could not replace the file atomically")
                else -> terminate(operation, ProjectPatchState.UNKNOWN, "File replacement could not be confirmed")
            }
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            return terminate(operation, ProjectPatchState.UNKNOWN, "File replacement could not be confirmed")
        }
        val revision = result.revision?.takeIf(String::isNotBlank)
            ?: return terminate(operation, ProjectPatchState.UNKNOWN, "The filesystem did not return a revision")
        val applied = persistTerminal(operation, ProjectPatchState.APPLIED, resultRevision = revision)
            ?: return loadOwnedOperation(operation.workspaceId, operation.sessionId, operation.id)
        onOwnApplied?.invoke()
        return applied
    }

    private fun recheckReplacement(path: String, operation: ProjectPatchOperation, retainOriginal: Boolean = false): Replacement {
        val replacement = replacement(operation.workspaceId, path, operation.expectedRevision,
            checkNotNull(operation.oldText), checkNotNull(operation.newText), retainOriginal)
        if (replacement.digest != operation.resultDigest || replacement.line != operation.line) {
            throw DevelopmentException(DevelopmentException.Code.STALE, "Patch content changed")
        }
        return replacement
    }

    private data class Replacement(val bytes: ByteArray, val line: Int, val digest: String, val original: ByteArray?)

    private fun replacement(
        workspaceId: String, path: String, revision: String, oldText: String, newText: String, retainOriginal: Boolean = false,
    ): Replacement {
        val file = files.read(workspaceId, path, maxBytes = DevelopmentService.MAX_SOURCE_BYTES + 1)
        if (revision != file.revision) throw DevelopmentException(DevelopmentException.Code.STALE, "File revision changed")
        if (file.bytes.size > DevelopmentService.MAX_SOURCE_BYTES) fileLimit()
        val source = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
        if (source == null || '\u0000' in source) {
            throw DevelopmentException(DevelopmentException.Code.INVALID_UTF8, "Patch requires UTF-8 text without NUL characters")
        }
        val start = uniqueOriginalSpan(source, oldText)
        val text = source.replaceRange(start, start + oldText.length, newText)
        val bytes = try {
            val encoded = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text))
            ByteArray(encoded.remaining()).also { encoded.get(it) }
        } catch (_: CharacterCodingException) {
            throw DevelopmentException(DevelopmentException.Code.INVALID_UTF8, "Replacement must be valid UTF-8 text")
        }
        if (bytes.size > DevelopmentService.MAX_SOURCE_BYTES) fileLimit()
        return Replacement(bytes, replacementLine(source, start),
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(), if (retainOriginal) file.bytes.copyOf() else null)
    }

    private fun fileLimit(): Nothing =
        throw DevelopmentException(DevelopmentException.Code.FILE_LIMIT, "File exceeds the project patch size limit")

    private fun requireOwner(workspaceId: String, sessionId: String, selection: SessionProjectSelection) {
        if (selection.workspaceId != workspaceId || selection.sessionId != sessionId) {
            throw DevelopmentException(DevelopmentException.Code.STALE, "Only the project-owning session can apply a patch")
        }
    }

    private fun remainingTtl(operation: ProjectPatchOperation): Long {
        val age = clockMillis() - operation.createdAtMillis
        return if (age in 0 until proposalTtlMillis) proposalTtlMillis - age else 0
    }

    private fun allowed(guard: () -> Boolean): Boolean =
        !Thread.currentThread().isInterrupted && try {
            guard()
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            false
        }

    private fun terminateBeforeWrite(operation: ProjectPatchOperation, failure: Exception): ProjectPatchOperation {
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        val state = when {
            Thread.currentThread().isInterrupted -> ProjectPatchState.CANCELLED
            failure is DevelopmentException || failure is IllegalArgumentException -> ProjectPatchState.STALE
            failure is WorkspaceFileException && failure.code in STALE_FILE_ERRORS -> ProjectPatchState.STALE
            else -> ProjectPatchState.FAILED
        }
        val reason = when (state) {
            ProjectPatchState.CANCELLED -> "Patch operation was interrupted before writing"
            ProjectPatchState.STALE -> "Project or file changed. Prepare and approve a new patch."
            else -> "Patch could not be checked before writing"
        }
        return terminate(operation, state, reason)
    }

    private fun terminate(
        operation: ProjectPatchOperation, next: ProjectPatchState, reason: String? = null, resultRevision: String? = null,
    ): ProjectPatchOperation = persistTerminal(operation, next, reason, resultRevision)
        ?: loadOwnedOperation(operation.workspaceId, operation.sessionId, operation.id)

    private fun persistTerminal(
        operation: ProjectPatchOperation, next: ProjectPatchState, reason: String? = null, resultRevision: String? = null,
    ): ProjectPatchOperation? {
        val now = clockMillis()
        if (!store.transition(operation.id, operation.state, next, now, resultRevision, reason)) {
            return null
        }
        return operation.copy(state = next, updatedAtMillis = now, resultRevision = resultRevision,
            reason = reason, oldText = null, newText = null)
    }

    private fun approvalText(text: String): String = buildString {
        for (character in JsonPrimitive(text).toString()) {
            if (character.isISOControl() || Character.getType(character) == Character.FORMAT.toInt()) {
                append("\\u").append(character.code.toString(16).padStart(4, '0'))
            } else append(character)
        }
    }

    private companion object {
        val STALE_FILE_ERRORS = setOf(
            WorkspaceFileException.Code.WORKSPACE_UNAVAILABLE, WorkspaceFileException.Code.INVALID_PATH,
            WorkspaceFileException.Code.PATH_OUTSIDE_WORKSPACE, WorkspaceFileException.Code.SYMLINK_NOT_ALLOWED,
            WorkspaceFileException.Code.FILE_NOT_FOUND, WorkspaceFileException.Code.NOT_A_REGULAR_FILE,
            WorkspaceFileException.Code.SIZE_LIMIT_EXCEEDED, WorkspaceFileException.Code.REVISION_CONFLICT,
        )
    }
}
