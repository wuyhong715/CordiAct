package com.cordiact.core.development

import com.cordiact.core.action.ApprovalGateway
import com.cordiact.core.action.ApprovalOwner
import com.cordiact.core.action.ApprovalRequest
import com.cordiact.core.file.WorkspaceFileService
import com.google.gson.Gson
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import org.eclipse.jgit.diff.RawText
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectInserter

data class ProjectTextEdit(val path: String, val revision: String, val oldText: String, val newText: String)

enum class ChangeSetState { PREPARED, APPLYING, APPLIED, UNDOING, UNDONE, PARTIAL, CONFLICT }

data class ChangeSetFile(val path: String, val revision: String, val before: String, val after: String)

data class ProjectChangeSet(
    val id: String,
    val workspaceId: String,
    val sessionId: String,
    val projectId: String,
    val selectionId: String,
    val entries: List<ChangeSetFile>,
    val state: ChangeSetState = ChangeSetState.PREPARED,
    val taskId: String? = null,
) {
    fun unifiedDiff(): String = UnifiedProjectDiff(12_000).use { diff ->
        ObjectInserter.Formatter().use { ids ->
            for (entry in entries) {
                val before = entry.before.encodeToByteArray()
                val after = entry.after.encodeToByteArray()
                diff.add(entry.path, ids.idFor(Constants.OBJ_BLOB, before), ids.idFor(Constants.OBJ_BLOB, after),
                    RawText(before), RawText(after))
            }
        }
        diff.bytes().decodeToString()
    }
}

/** Private journal of a bounded change set. Phase is durable before the first file move. */
class ProjectChangeJournal(private val directory: File) {
    private val gson = Gson()

    @Synchronized
    fun save(change: ProjectChangeSet, new: Boolean = false) {
        val target = target(change.id, "json")
        if (new) {
            check(!target.exists())
            pruneOldRecords()
            require(changeFiles().size < 128) { "Project change journal is full" }
        }
        put(target, gson.toJson(change))
    }

    @Synchronized fun read(id: String): ProjectChangeSet? = readChange(target(id, "json"))

    @Synchronized fun recent(selection: SessionProjectSelection): List<ProjectChangeSet> =
        changeFiles().sortedByDescending(File::lastModified).asSequence()
            .mapNotNull { file -> runCatching { readChange(file) }.getOrNull() }
            .filter {
                it.workspaceId == selection.workspaceId && it.sessionId == selection.sessionId &&
                    it.projectId == selection.projectId && it.selectionId == selection.selectionId
            }.take(12).toList()

    @Synchronized fun task(selection: SessionProjectSelection): ProjectTaskReceipt? = target(selection.selectionId, "task")
        .takeIf(File::isFile)?.let { gson.fromJson(it.readText(), ProjectTaskReceipt::class.java) }
        ?.takeIf { it.belongsTo(selection) }

    @Synchronized fun saveTask(receipt: ProjectTaskReceipt) {
        put(target(receipt.selectionId, "task"), gson.toJson(receipt))
    }

    private fun put(target: File, value: String) {
        if (!directory.exists()) check(directory.mkdirs())
        val temporary = Files.createTempFile(directory.toPath(), ".change-", ".tmp")
        try {
            FileOutputStream(temporary.toFile()).use { output ->
                output.write(value.encodeToByteArray())
                output.fd.sync()
            }
            Files.move(temporary, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun changeFiles() = directory.listFiles()?.filter { it.extension == "json" }.orEmpty()

    private fun pruneOldRecords() {
        val cutoff = System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(30)
        for (file in changeFiles().filter { it.lastModified() < cutoff }) {
            val state = runCatching { readChange(file)?.state }.getOrNull()
            // Interrupted or partially applied operations remain available for recovery.
            if (state in setOf(ChangeSetState.PREPARED, ChangeSetState.APPLIED, ChangeSetState.UNDONE, ChangeSetState.CONFLICT)) {
                Files.deleteIfExists(file.toPath())
            }
        }
    }

    private fun readChange(file: File) = file.takeIf(File::isFile)?.let {
        gson.fromJson(it.readText(), ProjectChangeSet::class.java)
    }

    private fun target(id: String, extension: String): File {
        require(UUID.fromString(id).toString() == id) { "Invalid project operation ID" }
        return File(directory, "$id.$extension")
    }
}

class ProjectChangeSets(
    private val files: WorkspaceFileService,
    private val projects: WorkspaceProjectBindings,
    private val sessions: SessionProjectBindings,
    private val journal: ProjectChangeJournal,
    private val approval: ApprovalGateway,
) {
    private val processId = UUID.randomUUID().toString()

    @Synchronized
    fun authorizeTask(
        selection: SessionProjectSelection,
        paths: Set<String>,
        applications: Int,
        mayWrite: () -> Boolean,
        current: () -> Boolean,
        plan: String = "",
        verificationEntry: String? = null,
    ): String? {
        require(paths.size in 1..16 && applications in 1..8 && plan.length <= 800)
        require(verificationEntry == null || verificationEntry.endsWith(".js") || verificationEntry.endsWith(".cjs")) {
            "Choose a project-relative JavaScript test entry"
        }
        inProject(selection) { project ->
            paths.forEach { projects.resolvePatch(project, it) }
            verificationEntry?.let { projects.resolvePatch(project, it) }
        }
        if (!mayWrite() || !current()) return null
        val paused = inProject(selection) {
            currentTask(selection)?.takeIf {
                it.state == ProjectTaskState.PAUSED && it.paths == paths && it.verificationEntry == verificationEntry &&
                    it.applicationBudget == applications
            }
        }
        val decision = approval.requestApproval(
            ApprovalRequest(
                id = "project-task:${UUID.randomUUID()}",
                toolName = "workspace.development.authorize_project_task",
                summary = "允许本任务在指定文件内连续修改和修复",
                details = buildMap {
                    if (plan.isNotBlank()) put("计划", plan)
                    put("文件", paths.sorted().joinToString("\n"))
                    put("最大变更批次", (paused?.applicationsRemaining ?: applications).toString())
                    if (verificationEntry != null) put("验证入口", verificationEntry)
                    put("有效期", "15 分钟")
                },
                riskLevel = ApprovalRequest.RiskLevel.HIGH,
                owner = ApprovalOwner(selection.workspaceId, selection.sessionId),
                isCurrent = current,
            ), 60_000L,
        )
        if (!decision.approved) return null
        return inProject(selection) {
            if (!mayWrite() || !current()) return@inProject null
            val resume = paused?.takeIf { currentTask(selection) == it }
            if (paused != null && resume == null) return@inProject null
            val id = resume?.id ?: UUID.randomUUID().toString()
            val receipt = ProjectTaskReceipt(
                id, selection.workspaceId, selection.sessionId, selection.projectId, selection.selectionId,
                plan.ifBlank { resume?.plan.orEmpty() }, paths.toSet(), verificationEntry, applications,
                resume?.applicationsUsed ?: 0, resume?.verificationsUsed ?: 0, System.currentTimeMillis() + TASK_TTL_MS,
                processId, ProjectTaskState.ACTIVE, resume?.latestVerification,
            )
            journal.saveTask(receipt)
            id
        }
    }

    @Synchronized
    fun developmentStatus(selection: SessionProjectSelection): ProjectDevelopmentStatus =
        inProject(selection) { project ->
            ProjectDevelopmentStatus(currentTask(selection), journal.recent(selection).map { saved ->
                val change = reconcile(project, saved)
                ProjectChangeReceipt(change.id, change.entries.map { it.path }, change.state)
            })
        }

    @Synchronized
    fun closeTask(selection: SessionProjectSelection, id: String, cancel: Boolean): ProjectTaskReceipt =
        inProject(selection) {
            val task = requireTask(selection, id)
            if (task.state in setOf(ProjectTaskState.ACTIVE, ProjectTaskState.PAUSED, ProjectTaskState.BUDGET_EXHAUSTED)) {
                recordTask(task, if (cancel) ProjectTaskState.CANCELLED else ProjectTaskState.COMPLETED)
            } else task
        }

    @Synchronized
    fun beginVerification(selection: SessionProjectSelection, id: String, entry: String) {
        inProject(selection) {
            val task = requireTask(selection, id)
            require(task.state in setOf(ProjectTaskState.ACTIVE, ProjectTaskState.BUDGET_EXHAUSTED) &&
                task.verificationEntry == entry && task.verificationsUsed < task.verificationBudget) {
                "Task authorization does not cover this verification"
            }
            journal.saveTask(task.copy(verificationsUsed = task.verificationsUsed + 1))
        }
    }

    @Synchronized
    fun finishVerification(selection: SessionProjectSelection, id: String, outcome: ProjectTaskVerification) {
        inProject(selection) {
            val task = currentTask(selection)?.takeIf { it.id == id } ?: return@inProject
            journal.saveTask(task.copy(latestVerification = outcome))
        }
    }

    private fun currentTask(selection: SessionProjectSelection): ProjectTaskReceipt? {
        val task = journal.task(selection) ?: return null
        if (task.state !in setOf(ProjectTaskState.ACTIVE, ProjectTaskState.BUDGET_EXHAUSTED)) return task
        return when {
            task.processId != processId -> recordTask(task, ProjectTaskState.PAUSED)
            System.currentTimeMillis() >= task.expiresAtMillis -> recordTask(task, ProjectTaskState.EXPIRED)
            task.applicationsRemaining <= 0 -> task.takeIf { it.state == ProjectTaskState.BUDGET_EXHAUSTED }
                ?: recordTask(task, ProjectTaskState.BUDGET_EXHAUSTED)
            else -> task
        }
    }

    private fun requireTask(selection: SessionProjectSelection, id: String): ProjectTaskReceipt =
        requireNotNull(currentTask(selection)?.takeIf { it.id == id }) { "Unknown project task" }

    private fun recordTask(task: ProjectTaskReceipt, state: ProjectTaskState): ProjectTaskReceipt =
        task.copy(state = state).also(journal::saveTask)

    @Synchronized
    fun prepare(selection: SessionProjectSelection, edits: List<ProjectTextEdit>): ProjectChangeSet = inProject(selection) { project ->
        require(edits.size in 1..8 && edits.map { it.path }.distinct().size == edits.size) {
            "Supply 1–8 edits with distinct project file paths"
        }
        val entries = edits.map { edit ->
            validateTextReplacement(edit.oldText, edit.newText)
            require('\u0000' !in edit.newText && Charsets.UTF_8.newEncoder().canEncode(edit.newText))
            val file = read(project, edit.path)
            if (file.revision != edit.revision) stale("File changed: ${edit.path}")
            val before = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.bytes)).toString()
            require('\u0000' !in before) { "Project edits require UTF-8 text" }
            val start = uniqueOriginalSpan(before, edit.oldText)
            val after = before.replaceRange(start, start + edit.oldText.length, edit.newText)
            require(after.encodeToByteArray().size <= MAX_FILE_BYTES && before != after)
            ChangeSetFile(edit.path, edit.revision, before, after)
        }
        ProjectChangeSet(UUID.randomUUID().toString(), selection.workspaceId, selection.sessionId,
            selection.projectId, selection.selectionId, entries).also {
                it.unifiedDiff()
                journal.save(it, new = true)
            }
    }

    @Synchronized
    fun status(selection: SessionProjectSelection, id: String): ProjectChangeSet = inProject(selection) { project ->
        reconcile(project, owned(selection, id))
    }

    @Synchronized
    fun change(
        selection: SessionProjectSelection,
        id: String,
        undo: Boolean,
        mayWrite: () -> Boolean,
        current: () -> Boolean,
        taskId: String? = null,
    ): ProjectChangeSet {
        val initial = status(selection, id)
        if (!canChange(initial, undo)) return initial
        if (!mayWrite() || !current()) return initial
        if (taskId == null || undo) {
            val decision = approval.requestApproval(
                ApprovalRequest(
                    id = "project-changes:${UUID.randomUUID()}",
                    toolName = if (undo) "workspace.development.undo_change_set" else "workspace.development.apply_change_set",
                    summary = if (undo) "撤销一组项目修改" else "应用一组项目修改",
                    details = mapOf("文件" to initial.entries.joinToString("\n") { it.path }, "差异" to initial.unifiedDiff()),
                    riskLevel = ApprovalRequest.RiskLevel.HIGH,
                    owner = ApprovalOwner(selection.workspaceId, selection.sessionId),
                    isCurrent = current,
                ),
                60_000L,
            )
            if (!decision.approved) return initial
        }
        return inProject(selection) { project ->
            val operation = reconcile(project, owned(selection, id))
            if (operation.state != initial.state || !canChange(operation, undo) || !mayWrite() || !current()) {
                return@inProject operation
            }
            val observations = observe(project, operation)
                ?: return@inProject record(operation, ChangeSetState.CONFLICT)
            if (observations.any { (entry, file) ->
                    val original = file.bytes.contentEquals(entry.before.encodeToByteArray())
                    if (undo) !original && !file.bytes.contentEquals(entry.after.encodeToByteArray())
                    else !original || file.revision != entry.revision
                }) return@inProject record(operation, ChangeSetState.CONFLICT)

            val task = if (!undo && taskId != null) {
                requireTask(selection, taskId).also { receipt ->
                    require(receipt.state == ProjectTaskState.ACTIVE && operation.entries.all { it.path in receipt.paths }) {
                        "Task authorization has no write budget or does not cover these files"
                    }
                    journal.saveTask(receipt.copy(applicationsUsed = receipt.applicationsUsed + 1))
                }
            } else null
            val running = record(operation.copy(taskId = task?.id ?: operation.taskId),
                if (undo) ChangeSetState.UNDOING else ChangeSetState.APPLYING)
            try {
                for ((entry, file) in observations) {
                    val path = projects.resolvePatch(project, entry.path)
                    val target = (if (undo) entry.before else entry.after).encodeToByteArray()
                    if (target.contentEquals(file.bytes)) continue
                    files.replaceExistingAtomically(project.workspaceId, path, target, file.revision) {
                        check(!Thread.currentThread().isInterrupted && current() && mayWrite() &&
                            (task == null || System.currentTimeMillis() < task.expiresAtMillis)) { "Write authority expired" }
                    }
                }
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (_: Exception) {
                // A failed operation may already have changed a subset. Verify every file before reporting.
            }
            reconcile(project, running)
        }
    }

    private fun reconcile(project: WorkspaceProjectBinding, operation: ProjectChangeSet): ProjectChangeSet {
        if (operation.state !in setOf(ChangeSetState.APPLYING, ChangeSetState.UNDOING)) return operation
        val observations = observe(project, operation) ?: return record(operation, ChangeSetState.CONFLICT)
        val originals = observations.count { (entry, file) -> file.bytes.contentEquals(entry.before.encodeToByteArray()) }
        val replacements = observations.count { (entry, file) -> file.bytes.contentEquals(entry.after.encodeToByteArray()) }
        val state = when {
            originals + replacements < observations.size -> ChangeSetState.CONFLICT
            operation.state == ChangeSetState.UNDOING && originals == observations.size -> ChangeSetState.UNDONE
            operation.state == ChangeSetState.UNDOING && replacements == observations.size -> ChangeSetState.APPLIED
            operation.state == ChangeSetState.APPLYING && replacements == observations.size -> ChangeSetState.APPLIED
            operation.state == ChangeSetState.APPLYING && originals == observations.size -> ChangeSetState.PREPARED
            else -> ChangeSetState.PARTIAL
        }
        return record(operation, state)
    }

    private fun observe(project: WorkspaceProjectBinding, operation: ProjectChangeSet) = try {
        operation.entries.map { it to read(project, it.path) }
    } catch (failure: Exception) {
        if (failure is InterruptedException) throw failure
        null
    }

    private fun read(project: WorkspaceProjectBinding, path: String) =
        files.read(project.workspaceId, projects.resolvePatch(project, path), maxBytes = MAX_FILE_BYTES + 1)
            .also { require(it.bytes.size <= MAX_FILE_BYTES) { "Project change file exceeds size limit" } }

    private fun record(operation: ProjectChangeSet, state: ChangeSetState): ProjectChangeSet =
        operation.copy(state = state).also { journal.save(it) }

    private fun owned(selection: SessionProjectSelection, id: String): ProjectChangeSet =
        journal.read(id)?.takeIf {
            it.workspaceId == selection.workspaceId && it.sessionId == selection.sessionId &&
                it.projectId == selection.projectId && it.selectionId == selection.selectionId
        } ?: throw IllegalArgumentException("Unknown project change set")

    private fun <T> inProject(selection: SessionProjectSelection, use: (WorkspaceProjectBinding) -> T): T =
        sessions.withExpected(selection.workspaceId, selection.sessionId, selection) { use(requireNotNull(it)) }

    private fun canChange(operation: ProjectChangeSet, undo: Boolean) =
        if (undo) operation.state in setOf(ChangeSetState.APPLIED, ChangeSetState.PARTIAL)
        else operation.state == ChangeSetState.PREPARED

    private fun stale(message: String): Nothing = throw DevelopmentException(DevelopmentException.Code.STALE, message)

    private companion object {
        const val MAX_FILE_BYTES = 64 * 1024
        const val TASK_TTL_MS = 15 * 60_000L
    }
}
