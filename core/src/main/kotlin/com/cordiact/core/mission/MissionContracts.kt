package com.cordiact.core.mission

import java.util.UUID
import com.cordiact.core.plugin.PluginSpec
import com.cordiact.core.plugin.PluginTarget

const val CORDI_COORDINATOR_PLUGIN_ID = "core.cordi-coordinator"
const val CORDI_COORDINATOR_VERSION = "0.1.0"
const val CORDI_COORDINATOR_CAPABILITY = "core.mission.coordinate"

/** Protected native system plugin that turns a user objective into a governed Mission. */
fun cordiCoordinatorPluginSpec(): PluginSpec = PluginSpec(
    id = CORDI_COORDINATOR_PLUGIN_ID,
    version = CORDI_COORDINATOR_VERSION,
    target = PluginTarget.ANDROID_NATIVE,
    requestedCapabilities = setOf(CORDI_COORDINATOR_CAPABILITY),
    dependencies = setOf("core.session-manager", "core.plugin-manager"),
)

/** The user-visible execution shape selected by Cordi. */
enum class MissionMode {
    /** One short action or one tool chain without creating a team. */
    DIRECT,
    /** A Lead and one or more independently-contextualized specialists. */
    TEAM,
    /** Work submitted to an authenticated Harness or another remote host. */
    REMOTE,
}

enum class MissionStatus {
    DRAFT,
    PLANNED,
    RUNNING,
    REVIEW,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    BLOCKED,
}

enum class TaskStatus {
    PENDING,
    READY,
    CLAIMED,
    RUNNING,
    BLOCKED,
    REVIEW,
    SUCCEEDED,
    FAILED,
    CANCELLED,
}

enum class AgentRole { LEAD, SPECIALIST, REVIEWER }

data class MissionBudget(
    val maxAgents: Int = 4,
    val maxConcurrentTasks: Int = 4,
    val maxDurationMillis: Long = 600_000,
    val maxCostMicros: Long? = null,
) {
    init {
        require(maxAgents > 0) { "maxAgents must be positive" }
        require(maxConcurrentTasks > 0) { "maxConcurrentTasks must be positive" }
        require(maxDurationMillis > 0) { "maxDurationMillis must be positive" }
        require(maxCostMicros == null || maxCostMicros >= 0) { "maxCostMicros must not be negative" }
    }
}

data class Mission(
    val id: String,
    val workspaceId: String,
    val objective: String,
    val mode: MissionMode,
    val ownerSessionId: String,
    val status: MissionStatus,
    val budget: MissionBudget,
    val revision: Long,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
)

data class TaskDraft(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val description: String,
    val role: AgentRole = AgentRole.SPECIALIST,
    val dependencies: Set<String> = emptySet(),
    val requiredCapabilities: Set<String> = emptySet(),
    val assignedProfileId: String? = null,
) {
    init {
        require(id.isNotBlank() && id.length <= 128) { "Task id must be 1-128 characters" }
        require(title.trim().isNotEmpty() && title.length <= 240) { "Task title must be 1-240 characters" }
        require(description.length <= 16_000) { "Task description is too long" }
        require(dependencies.none { it.isBlank() }) { "Task dependencies must not be blank" }
    }
}

data class Task(
    val id: String,
    val missionId: String,
    val title: String,
    val description: String,
    val role: AgentRole,
    val dependencies: Set<String>,
    val requiredCapabilities: Set<String>,
    val assignedProfileId: String?,
    val assignedAgentSessionId: String? = null,
    val status: TaskStatus = TaskStatus.PENDING,
    val leaseId: String? = null,
    val leaseExpiresAtMillis: Long? = null,
    val artifactRefs: List<String> = emptyList(),
    val revision: Long = 1,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
)

data class TaskClaim(
    val taskId: String,
    val agentSessionId: String,
    val leaseId: String,
    val expiresAtMillis: Long,
    val taskRevision: Long,
)

enum class ArtifactType { REPORT, PATCH, TEST_RESULT, SCREENSHOT, SCHEMA, LOG, EVIDENCE_BUNDLE }

/** A bounded, immutable reference exchanged between agents instead of unbounded prompt text. */
data class ArtifactRef(
    val id: String,
    val missionId: String,
    val workspaceId: String,
    val type: ArtifactType,
    val name: String,
    val mediaType: String,
    val sha256: String,
    val sizeBytes: Long,
    val producerSessionId: String,
    val revision: Long,
    val createdAtMillis: Long,
) {
    init {
        require(id.isNotBlank()) { "Artifact id must not be blank" }
        require(name.isNotBlank() && name.length <= 240) { "Artifact name must be 1-240 characters" }
        require(mediaType.isNotBlank() && mediaType.length <= 128) { "Artifact media type must be valid" }
        require(sha256.matches(Regex("[A-Fa-f0-9]{64}"))) { "Artifact sha256 must be a 64-character hex digest" }
        require(sizeBytes >= 0) { "Artifact size must not be negative" }
        require(revision > 0) { "Artifact revision must be positive" }
    }
}

enum class MissionEventType {
    MISSION_CREATED,
    PLAN_PROPOSED,
    MISSION_STARTED,
    MISSION_REVIEW,
    MISSION_COMPLETED,
    MISSION_FAILED,
    MISSION_CANCELLED,
    TASK_READY,
    TASK_CLAIMED,
    TASK_STARTED,
    TASK_BLOCKED,
    TASK_REVIEW,
    TASK_SUCCEEDED,
    TASK_FAILED,
    TASK_CANCELLED,
    ARTIFACT_PUBLISHED,
    POLICY_CHECKED,
}

enum class MissionPolicyDecision { ALLOWED, DENIED, REQUIRES_CONSENT, UNKNOWN }

/** Common event envelope for UI projection, audit and restart reconciliation. */
data class EventEnvelope(
    val eventId: String,
    val sequence: Long,
    val workspaceId: String,
    val missionId: String,
    val eventType: MissionEventType,
    val actorId: String,
    val sessionId: String? = null,
    val causationId: String? = null,
    val revision: Long,
    val policyDecision: MissionPolicyDecision? = null,
    val payloadRef: String? = null,
    val occurredAtMillis: Long,
)

/** Complete control-plane snapshot used by Android and remote adapters for restart recovery. */
data class MissionStateSnapshot(
    val missions: List<Mission> = emptyList(),
    val tasks: List<Task> = emptyList(),
    val artifacts: List<ArtifactRef> = emptyList(),
    val events: List<EventEnvelope> = emptyList(),
    val nextEventSequence: Long = 1L,
)

/** Durable state boundary. Implementations must replace the snapshot atomically. */
interface MissionStateStore {
    fun load(): MissionStateSnapshot?
    fun save(snapshot: MissionStateSnapshot)
}

data class MissionCreateRequest(
    val workspaceId: String,
    val objective: String,
    val mode: MissionMode,
    val ownerSessionId: String,
    val budget: MissionBudget = MissionBudget(),
) {
    init {
        require(workspaceId.isNotBlank()) { "workspaceId must not be blank" }
        require(ownerSessionId.isNotBlank()) { "ownerSessionId must not be blank" }
        require(objective.trim().isNotEmpty() && objective.length <= 4_000) {
            "Mission objective must be 1-4000 characters"
        }
    }
}

interface CordiCoordinatorService {
    fun createMission(request: MissionCreateRequest): Mission
    fun getMission(missionId: String): Mission?
    fun listMissions(workspaceId: String): List<Mission>

    /** Replaces the draft plan atomically and checks all dependency edges before publishing it. */
    fun proposePlan(missionId: String, expectedRevision: Long, tasks: List<TaskDraft>): Mission
    fun listTasks(missionId: String): List<Task>
    fun getTask(taskId: String): Task?
    fun startMission(missionId: String, expectedRevision: Long): Mission
    fun transitionMission(missionId: String, expectedRevision: Long, status: MissionStatus): Mission

    fun claimTask(taskId: String, agentSessionId: String, leaseMillis: Long): TaskClaim
    fun heartbeatTask(taskId: String, claim: TaskClaim, leaseMillis: Long): Task
    fun transitionTask(taskId: String, claim: TaskClaim, status: TaskStatus): Task
    fun attachArtifact(taskId: String, claim: TaskClaim, artifactId: String): Task

    fun publishArtifact(artifact: ArtifactRef): ArtifactRef
    fun listArtifacts(missionId: String): List<ArtifactRef>
    fun appendEvent(event: EventEnvelope): EventEnvelope
    fun events(missionId: String, afterSequence: Long = 0): List<EventEnvelope>
}

fun newMissionId(): String = "mission-${UUID.randomUUID()}"

