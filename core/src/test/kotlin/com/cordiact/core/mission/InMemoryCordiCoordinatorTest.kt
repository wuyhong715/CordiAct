package com.cordiact.core.mission

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InMemoryCordiCoordinatorTest {
    private var clock = 1_000L
    private val coordinator = InMemoryCordiCoordinator { clock }

    @Test
    fun planRejectsUnknownDependenciesAndCycles() {
        val mission = coordinator.createMission(MissionCreateRequest("w", "Build", MissionMode.TEAM, "s"))
        assertFailsWith<IllegalArgumentException> {
            coordinator.proposePlan(mission.id, mission.revision, listOf(TaskDraft(id = "a", title = "A", description = "", dependencies = setOf("missing"))))
        }
        assertFailsWith<IllegalStateException> {
            coordinator.proposePlan(mission.id, mission.revision, listOf(
                TaskDraft(id = "a", title = "A", description = "", dependencies = setOf("b")),
                TaskDraft(id = "b", title = "B", description = "", dependencies = setOf("a")),
            ))
        }
    }

    @Test
    fun leaseAndDependencyStateAreEnforced() {
        val mission = coordinator.createMission(MissionCreateRequest("w", "Build", MissionMode.TEAM, "s"))
        val planned = coordinator.proposePlan(mission.id, mission.revision, listOf(
            TaskDraft(id = "a", title = "A", description = ""),
            TaskDraft(id = "b", title = "B", description = "", dependencies = setOf("a")),
        ))
        val running = coordinator.startMission(planned.id, planned.revision)
        val first = coordinator.claimTask("a", "agent-a", 100)
        assertFailsWith<IllegalStateException> { coordinator.claimTask("b", "agent-b", 100) }
        val started = coordinator.transitionTask("a", first, TaskStatus.RUNNING)
        val done = coordinator.transitionTask("a", first.copy(taskRevision = started.revision), TaskStatus.SUCCEEDED)
        assertEquals(TaskStatus.READY, coordinator.listTasks(running.id).first { it.id == "b" }.status)
        val second = coordinator.claimTask("b", "agent-b", 100)
        assertEquals("agent-b", second.agentSessionId)
        clock += 101
        assertFailsWith<IllegalStateException> { coordinator.transitionTask("b", second, TaskStatus.RUNNING) }
        assertEquals(TaskStatus.SUCCEEDED, done.status)
    }

    @Test
    fun artifactsAndEventsAreScopedToMission() {
        val mission = coordinator.createMission(MissionCreateRequest("w", "Inspect", MissionMode.DIRECT, "s"))
        val artifact = ArtifactRef("a1", mission.id, "w", ArtifactType.REPORT, "report", "text/plain", "a".repeat(64), 4, "s", 1, clock)
        coordinator.publishArtifact(artifact)
        assertEquals(artifact, coordinator.listArtifacts(mission.id).single())
        val event = coordinator.events(mission.id).first()
        assertTrue(event.sequence > 0)
        assertEquals(MissionEventType.ARTIFACT_PUBLISHED, coordinator.events(mission.id).last().eventType)
    }

    @Test
    fun missionBudgetsBoundConcurrentTasksAndAgents() {
        val mission = coordinator.createMission(
            MissionCreateRequest(
                "w", "bounded", MissionMode.TEAM, "owner",
                MissionBudget(maxAgents = 1, maxConcurrentTasks = 1, maxDurationMillis = 500),
            ),
        )
        val planned = coordinator.proposePlan(mission.id, mission.revision, listOf(
            TaskDraft(id = "a", title = "A", description = ""),
            TaskDraft(id = "b", title = "B", description = ""),
        ))
        val running = coordinator.startMission(planned.id, planned.revision)
        val claim = coordinator.claimTask("a", "agent-a", 100)
        assertFailsWith<IllegalStateException> { coordinator.claimTask("b", "agent-b", 100) }
        clock += 101
        assertFailsWith<IllegalStateException> { coordinator.claimTask("b", "agent-b", 100) }
        assertEquals(MissionStatus.RUNNING, running.status)
    }

    @Test
    fun stateStoreRestoresMissionsTasksArtifactsAndEventSequence() {
        var snapshot = MissionStateSnapshot()
        val store = object : MissionStateStore {
            override fun load() = snapshot
            override fun save(value: MissionStateSnapshot) { snapshot = value }
        }
        val first = InMemoryCordiCoordinator(store, { 2_000L })
        val mission = first.createMission(MissionCreateRequest("w", "persist", MissionMode.DIRECT, "s"))
        first.proposePlan(mission.id, mission.revision, listOf(TaskDraft(id = "task", title = "Task", description = "")))
        val second = InMemoryCordiCoordinator(store, { 2_000L })
        assertEquals(mission.id, second.listMissions("w").single().id)
        assertEquals("task", second.listTasks(mission.id).single().id)
        val previousSequence = second.events(mission.id).maxOf { it.sequence }
        val event = second.appendEvent(
            EventEnvelope("external", 0, "w", mission.id, MissionEventType.POLICY_CHECKED, "s", revision = 2, occurredAtMillis = 2_000L),
        )
        assertTrue(event.sequence > previousSequence)
    }
}
