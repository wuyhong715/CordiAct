package com.cordiact.core.mission

import java.util.UUID

/**
 * Deterministic reference implementation for the control-plane contracts.
 *
 * Android persistence and Policy integration belong to adapters. This implementation is useful
 * for JVM contract tests and for early UI work because it enforces the same revision, dependency,
 * lease and state-machine rules without pretending to be durable storage.
 */
class InMemoryCordiCoordinator private constructor(
    private val now: () -> Long = System::currentTimeMillis,
    private val stateStore: MissionStateStore?,
) : CordiCoordinatorService {
    constructor(now: () -> Long = System::currentTimeMillis) : this(now, null)

    constructor(
        stateStore: MissionStateStore,
        now: () -> Long = System::currentTimeMillis,
    ) : this(now, stateStore)
    private val lock = Any()
    private val missions = linkedMapOf<String, Mission>()
    private val tasks = linkedMapOf<String, Task>()
    private val artifacts = linkedMapOf<String, ArtifactRef>()
    private val eventLog = mutableListOf<EventEnvelope>()
    private var nextSequence = 1L

    init {
        restore(stateStore?.load())
    }

    override fun createMission(request: MissionCreateRequest): Mission = synchronized(lock) {
        val time = now()
        val mission = Mission(
            id = newMissionId(),
            workspaceId = request.workspaceId,
            objective = request.objective.trim(),
            mode = request.mode,
            ownerSessionId = request.ownerSessionId,
            status = MissionStatus.DRAFT,
            budget = request.budget,
            revision = 1,
            createdAtMillis = time,
            updatedAtMillis = time,
        )
        missions[mission.id] = mission
        record(mission, MissionEventType.MISSION_CREATED, request.ownerSessionId)
        persist()
        mission
    }

    override fun getMission(missionId: String): Mission? = synchronized(lock) { missions[missionId] }

    override fun listMissions(workspaceId: String): List<Mission> = synchronized(lock) {
        missions.values.filter { it.workspaceId == workspaceId }.sortedByDescending { it.updatedAtMillis }
    }

    override fun proposePlan(missionId: String, expectedRevision: Long, tasks: List<TaskDraft>): Mission = synchronized(lock) {
        val mission = requireMission(missionId)
        require(mission.revision == expectedRevision) { "Mission revision is stale" }
        check(mission.status == MissionStatus.DRAFT || mission.status == MissionStatus.PLANNED) {
            "A plan can only be proposed for a draft or planned mission"
        }
        validatePlan(missionId, tasks)
        this.tasks.keys.filter { this.tasks[it]?.missionId == missionId }.forEach { taskId -> this.tasks.remove(taskId) }
        val time = now()
        tasks.forEach { draft ->
            this.tasks[draft.id] = draft.toTask(missionId, time)
        }
        val updated = mission.copy(status = MissionStatus.PLANNED, revision = mission.revision + 1, updatedAtMillis = time)
        missions[missionId] = updated
        record(updated, MissionEventType.PLAN_PROPOSED, mission.ownerSessionId)
        persist()
        updated
    }

    override fun listTasks(missionId: String): List<Task> = synchronized(lock) {
        requireMission(missionId)
        tasks.values.filter { it.missionId == missionId }.sortedBy { it.createdAtMillis }
    }

    override fun getTask(taskId: String): Task? = synchronized(lock) { tasks[taskId] }

    override fun startMission(missionId: String, expectedRevision: Long): Mission = synchronized(lock) {
        val mission = requireMission(missionId)
        require(mission.revision == expectedRevision) { "Mission revision is stale" }
        check(mission.status == MissionStatus.PLANNED) { "Only a planned mission can start" }
        check(tasks.values.any { it.missionId == missionId }) { "A mission needs at least one task" }
        val time = now()
        refreshReadyTasks(missionId, time)
        val updated = mission.copy(status = MissionStatus.RUNNING, revision = mission.revision + 1, updatedAtMillis = time)
        missions[missionId] = updated
        record(updated, MissionEventType.MISSION_STARTED, mission.ownerSessionId)
        persist()
        updated
    }

    override fun transitionMission(missionId: String, expectedRevision: Long, status: MissionStatus): Mission = synchronized(lock) {
        val current = requireMission(missionId)
        require(current.revision == expectedRevision) { "Mission revision is stale" }
        check(validMissionTransition(current.status, status)) {
            "Invalid mission transition ${current.status} -> $status"
        }
        val time = now()
        val updated = current.copy(status = status, revision = current.revision + 1, updatedAtMillis = time)
        missions[missionId] = updated
        record(updated, eventTypeFor(status), current.ownerSessionId)
        persist()
        updated
    }

    override fun claimTask(taskId: String, agentSessionId: String, leaseMillis: Long): TaskClaim = synchronized(lock) {
        require(agentSessionId.isNotBlank()) { "agentSessionId must not be blank" }
        require(leaseMillis > 0) { "leaseMillis must be positive" }
        val task = requireTask(taskId)
        val mission = requireMission(task.missionId)
        check(mission.status == MissionStatus.RUNNING) { "Task can only be claimed in a running mission" }
        val time = now()
        check(time - mission.createdAtMillis < mission.budget.maxDurationMillis) {
            "Mission duration budget has expired"
        }
        val existingLeaseActive = task.leaseExpiresAtMillis?.let { it > time } == true
        check(!existingLeaseActive) { "Task is already leased" }
        check(task.status == TaskStatus.READY || task.status == TaskStatus.PENDING || task.status == TaskStatus.CLAIMED || task.status == TaskStatus.RUNNING) {
            "Task is not claimable in state ${task.status}"
        }
        check(task.dependencies.all { dependency -> tasks[dependency]?.status == TaskStatus.SUCCEEDED }) {
            "Task dependencies are not complete"
        }
        val activeTasks = tasks.values.count {
            it.missionId == mission.id && it.id != task.id &&
                it.status in setOf(TaskStatus.CLAIMED, TaskStatus.RUNNING) &&
                it.leaseExpiresAtMillis?.let { expiry -> expiry > time } == true
        }
        check(activeTasks < mission.budget.maxConcurrentTasks) {
            "Mission concurrent task budget has been reached"
        }
        val assignedAgents = tasks.values.asSequence()
            .filter { it.missionId == mission.id }
            .mapNotNull { it.assignedAgentSessionId }
            .toSet()
        check(agentSessionId in assignedAgents || assignedAgents.size < mission.budget.maxAgents) {
            "Mission agent budget has been reached"
        }
        val claim = TaskClaim(task.id, agentSessionId, UUID.randomUUID().toString(), time + leaseMillis, task.revision + 1)
        val updated = task.copy(
            assignedAgentSessionId = agentSessionId,
            status = TaskStatus.CLAIMED,
            leaseId = claim.leaseId,
            leaseExpiresAtMillis = claim.expiresAtMillis,
            revision = task.revision + 1,
            updatedAtMillis = time,
        )
        tasks[taskId] = updated
        record(mission, MissionEventType.TASK_CLAIMED, agentSessionId, taskId)
        persist()
        claim
    }

    override fun heartbeatTask(taskId: String, claim: TaskClaim, leaseMillis: Long): Task = synchronized(lock) {
        require(leaseMillis > 0) { "leaseMillis must be positive" }
        val task = requireTask(taskId)
        verifyClaim(task, claim)
        val time = now()
        check(task.leaseExpiresAtMillis!! > time) { "Task lease has expired" }
        val updated = task.copy(leaseExpiresAtMillis = time + leaseMillis, revision = task.revision + 1, updatedAtMillis = time)
        tasks[taskId] = updated
        persist()
        updated
    }

    override fun transitionTask(taskId: String, claim: TaskClaim, status: TaskStatus): Task = synchronized(lock) {
        val task = requireTask(taskId)
        verifyClaim(task, claim)
        val time = now()
        check(task.leaseExpiresAtMillis!! > time) { "Task lease has expired" }
        check(validTaskTransition(task.status, status)) { "Invalid task transition ${task.status} -> $status" }
        val mission = requireMission(task.missionId)
        val updated = task.copy(
            status = status,
            leaseId = if (status in TERMINAL_TASK_STATES) null else task.leaseId,
            leaseExpiresAtMillis = if (status in TERMINAL_TASK_STATES) null else task.leaseExpiresAtMillis,
            revision = task.revision + 1,
            updatedAtMillis = time,
        )
        tasks[taskId] = updated
        record(mission, eventTypeFor(status), claim.agentSessionId, taskId)
        if (status == TaskStatus.SUCCEEDED) refreshReadyTasks(mission.id, time)
        persist()
        updated
    }

    override fun attachArtifact(taskId: String, claim: TaskClaim, artifactId: String): Task = synchronized(lock) {
        val task = requireTask(taskId)
        verifyClaim(task, claim)
        check(artifacts[artifactId]?.missionId == task.missionId) { "Artifact does not belong to this mission" }
        val updated = task.copy(artifactRefs = (task.artifactRefs + artifactId).distinct(), revision = task.revision + 1, updatedAtMillis = now())
        tasks[taskId] = updated
        persist()
        updated
    }

    override fun publishArtifact(artifact: ArtifactRef): ArtifactRef = synchronized(lock) {
        val mission = requireMission(artifact.missionId)
        check(mission.workspaceId == artifact.workspaceId) { "Artifact workspace does not match mission" }
        check(artifact.producerSessionId.isNotBlank()) { "Artifact producer session is required" }
        check(artifact.id !in artifacts) { "Artifact already exists" }
        artifacts[artifact.id] = artifact
        record(mission, MissionEventType.ARTIFACT_PUBLISHED, artifact.producerSessionId, artifact.id)
        persist()
        artifact
    }

    override fun listArtifacts(missionId: String): List<ArtifactRef> = synchronized(lock) {
        requireMission(missionId)
        artifacts.values.filter { it.missionId == missionId }.sortedBy { it.createdAtMillis }
    }

    override fun appendEvent(event: EventEnvelope): EventEnvelope = synchronized(lock) {
        val mission = requireMission(event.missionId)
        check(mission.workspaceId == event.workspaceId) { "Event workspace does not match mission" }
        val assigned = event.copy(sequence = nextSequence++)
        eventLog += assigned
        persist()
        assigned
    }

    override fun events(missionId: String, afterSequence: Long): List<EventEnvelope> = synchronized(lock) {
        requireMission(missionId)
        eventLog.filter { it.missionId == missionId && it.sequence > afterSequence }
    }

    private fun validatePlan(missionId: String, drafts: List<TaskDraft>) {
        require(drafts.isNotEmpty()) { "A plan needs at least one task" }
        require(drafts.map { it.id }.toSet().size == drafts.size) { "Task ids must be unique" }
        require(drafts.none { draft -> tasks[draft.id]?.let { it.missionId != missionId } == true }) {
            "Task ids must be globally unique"
        }
        val ids = drafts.mapTo(hashSetOf()) { it.id }
        drafts.forEach { draft ->
            require(draft.dependencies.all { it in ids }) { "Task ${draft.id} has an unknown dependency" }
        }
        val visiting = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        fun visit(id: String) {
            check(id !in visiting) { "Task dependency graph contains a cycle" }
            if (!visited.add(id)) return
            visiting.add(id)
            drafts.first { it.id == id }.dependencies.forEach(::visit)
            visiting.remove(id)
        }
        drafts.forEach { visit(it.id) }
    }

    private fun refreshReadyTasks(missionId: String, time: Long) {
        tasks.values.filter { it.missionId == missionId && it.status == TaskStatus.PENDING && it.dependencies.all { dependency -> tasks[dependency]?.status == TaskStatus.SUCCEEDED } }
            .forEach { task ->
                tasks[task.id] = task.copy(status = TaskStatus.READY, revision = task.revision + 1, updatedAtMillis = time)
                missions[missionId]?.let { mission -> record(mission, MissionEventType.TASK_READY, mission.ownerSessionId, task.id) }
            }
    }

    private fun verifyClaim(task: Task, claim: TaskClaim) {
        check(task.id == claim.taskId && task.leaseId == claim.leaseId && task.assignedAgentSessionId == claim.agentSessionId) {
            "Task claim is stale or belongs to another agent"
        }
        // A valid lease owner may perform several mutations (heartbeat, transition, artifact
        // attachment), each of which advances the task revision. The lease identity and expiry
        // are the authority check here, so an older claim remains usable by its same owner until
        // the lease expires or another owner replaces it.
        check(task.revision >= claim.taskRevision) { "Task revision is stale" }
    }

    private fun requireMission(id: String): Mission = checkNotNull(missions[id]) { "Unknown mission $id" }
    private fun requireTask(id: String): Task = checkNotNull(tasks[id]) { "Unknown task $id" }

    private fun record(mission: Mission, type: MissionEventType, actor: String, payloadRef: String? = null) {
        eventLog += EventEnvelope(UUID.randomUUID().toString(), nextSequence++, mission.workspaceId, mission.id, type, actor, payloadRef = payloadRef, revision = mission.revision, occurredAtMillis = now())
    }

    private fun persist() {
        stateStore?.save(
            MissionStateSnapshot(
                missions = missions.values.toList(),
                tasks = tasks.values.toList(),
                artifacts = artifacts.values.toList(),
                events = eventLog.toList(),
                nextEventSequence = nextSequence,
            ),
        )
    }

    private fun restore(snapshot: MissionStateSnapshot?) {
        if (snapshot == null) return
        require(snapshot.nextEventSequence > 0) { "Mission snapshot sequence must be positive" }
        missions.clear()
        tasks.clear()
        artifacts.clear()
        eventLog.clear()
        snapshot.missions.forEach { mission ->
            check(missions.put(mission.id, mission) == null) { "Duplicate mission in snapshot" }
        }
        snapshot.tasks.forEach { task ->
            check(missions.containsKey(task.missionId)) { "Task references an unknown mission" }
            check(tasks.put(task.id, task) == null) { "Duplicate task in snapshot" }
        }
        snapshot.artifacts.forEach { artifact ->
            check(missions.containsKey(artifact.missionId)) { "Artifact references an unknown mission" }
            check(artifacts.put(artifact.id, artifact) == null) { "Duplicate artifact in snapshot" }
        }
        snapshot.events.forEach { event ->
            check(missions[event.missionId]?.workspaceId == event.workspaceId) { "Event references an invalid mission" }
            eventLog += event
        }
        val highestSequence = eventLog.maxOfOrNull { it.sequence } ?: 0L
        nextSequence = maxOf(snapshot.nextEventSequence, highestSequence + 1)
    }

    private fun TaskDraft.toTask(missionId: String, time: Long) = Task(id, missionId, title.trim(), description, role, dependencies, requiredCapabilities, assignedProfileId, createdAtMillis = time, updatedAtMillis = time)

    private fun validMissionTransition(from: MissionStatus, to: MissionStatus): Boolean = when (from) {
        MissionStatus.DRAFT -> to == MissionStatus.PLANNED || to == MissionStatus.CANCELLED
        MissionStatus.PLANNED -> to == MissionStatus.RUNNING || to == MissionStatus.CANCELLED
        MissionStatus.RUNNING -> to in setOf(MissionStatus.REVIEW, MissionStatus.FAILED, MissionStatus.CANCELLED, MissionStatus.BLOCKED)
        MissionStatus.REVIEW -> to == MissionStatus.SUCCEEDED || to == MissionStatus.FAILED || to == MissionStatus.CANCELLED
        else -> false
    }

    private fun validTaskTransition(from: TaskStatus, to: TaskStatus): Boolean = when (from) {
        TaskStatus.PENDING -> to == TaskStatus.READY || to == TaskStatus.CANCELLED
        TaskStatus.READY -> to == TaskStatus.CLAIMED || to == TaskStatus.CANCELLED
        TaskStatus.CLAIMED -> to == TaskStatus.RUNNING || to == TaskStatus.BLOCKED || to == TaskStatus.CANCELLED
        TaskStatus.RUNNING -> to == TaskStatus.REVIEW || to == TaskStatus.SUCCEEDED || to == TaskStatus.FAILED || to == TaskStatus.BLOCKED || to == TaskStatus.CANCELLED
        TaskStatus.BLOCKED -> to == TaskStatus.READY || to == TaskStatus.CANCELLED
        TaskStatus.REVIEW -> to == TaskStatus.SUCCEEDED || to == TaskStatus.FAILED || to == TaskStatus.CANCELLED
        else -> false
    }

    private fun eventTypeFor(status: MissionStatus): MissionEventType = when (status) {
        MissionStatus.REVIEW -> MissionEventType.MISSION_REVIEW
        MissionStatus.SUCCEEDED -> MissionEventType.MISSION_COMPLETED
        MissionStatus.FAILED -> MissionEventType.MISSION_FAILED
        MissionStatus.CANCELLED -> MissionEventType.MISSION_CANCELLED
        else -> MissionEventType.POLICY_CHECKED
    }

    private fun eventTypeFor(status: TaskStatus): MissionEventType = when (status) {
        TaskStatus.READY -> MissionEventType.TASK_READY
        TaskStatus.RUNNING -> MissionEventType.TASK_STARTED
        TaskStatus.BLOCKED -> MissionEventType.TASK_BLOCKED
        TaskStatus.REVIEW -> MissionEventType.TASK_REVIEW
        TaskStatus.SUCCEEDED -> MissionEventType.TASK_SUCCEEDED
        TaskStatus.FAILED -> MissionEventType.TASK_FAILED
        TaskStatus.CANCELLED -> MissionEventType.TASK_CANCELLED
        else -> MissionEventType.POLICY_CHECKED
    }

    private companion object {
        val TERMINAL_TASK_STATES = setOf(TaskStatus.SUCCEEDED, TaskStatus.FAILED, TaskStatus.CANCELLED)
    }
}
