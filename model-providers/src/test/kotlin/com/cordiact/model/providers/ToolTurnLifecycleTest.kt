package com.cordiact.model.providers

import com.cordiact.core.action.ApprovalRequest
import com.cordiact.core.action.DefaultApprovalGateway
import com.cordiact.core.attachment.AttachmentId
import com.cordiact.core.attachment.Interpretation
import com.cordiact.core.attachment.MessagePart
import com.cordiact.core.context.ContextPolicy
import com.cordiact.core.conversation.*
import com.cordiact.core.development.CodeReviewInput
import com.cordiact.core.development.CodeReviewSnapshot
import com.cordiact.core.development.CodeReviewSource
import com.cordiact.core.development.ProjectPatchOperation
import com.cordiact.core.development.ProjectPatchState
import com.cordiact.core.development.SessionProjectSelection
import com.cordiact.core.development.codeReviewAppliedPatchInput
import com.cordiact.core.file.WorkspaceFileContent
import com.cordiact.core.file.WorkspaceFileService
import com.cordiact.core.inbox.DeliveredParentMessage
import com.cordiact.core.inbox.InboxItem
import com.cordiact.core.inbox.InboxItemKind
import com.cordiact.core.inbox.ParentAgentInbox
import com.cordiact.core.inbox.ParentMessageClaim
import com.cordiact.core.plugin.AuthoredPluginForeground
import com.cordiact.core.plugin.PluginState
import com.cordiact.core.plugin.ContextPlugin
import com.cordiact.core.plugin.ExtensionPackageSource
import com.cordiact.core.plugin.PackageAgentContributions
import com.cordiact.core.plugin.PackageScriptSession
import com.cordiact.core.plugin.PackageTurnPolicies
import com.cordiact.core.plugin.PluginContext
import com.cordiact.core.plugin.PluginInstanceId
import com.cordiact.core.plugin.PluginKernel
import com.cordiact.core.security.SensitivePayload
import com.cordiact.core.tool.*
import com.cordiact.core.toolloop.*
import com.cordiact.core.workspace.Workspace
import com.cordiact.core.workspace.WorkspaceManagerService
import com.google.gson.JsonParser
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

class ToolTurnLifecycleTest {
    private class Sessions : SessionManagerService {
        val stored = mutableListOf<ConversationMessage>()
        override fun createChildSession(workspaceId: String, parentSessionId: String, label: String, kind: SessionKind, depth: Int) = error("unused")
        override fun createSession(workspaceId: String, title: String) = ConversationSession("s", workspaceId, title, 0, 0)
        override fun getSession(sessionId: String) = ConversationSession(sessionId, "ws", "test", 0, 0)
        override fun listSessions(workspaceId: String) = emptyList<ConversationSession>()
        override fun listChildSessions(parentSessionId: String) = emptyList<ConversationSession>()
        override fun messages(sessionId: String) = stored.toList()
        override fun appendMessage(sessionId: String, role: MessageRole, content: String, metadataJson: String?): ConversationMessage =
            ConversationMessage("m${stored.size}", sessionId, role, content, stored.size.toLong(), metadataJson).also { stored += it }
    }
    private val spec = listOf(ModelToolSpec("read", "read", "{}"))
    private fun loop() = ToolLoopPlugin().apply { onEnable() }
    private fun toolResult(call: ModelToolCall) = ModelMessage(MessageRole.TOOL, "ok", toolCallId = call.id, toolName = call.name)

    @Test fun `bound text turns replace legacy and split workspace instructions but retain the preset`() {
        for (legacy in listOf(true, false)) {
            val sessions = Sessions()
            val workspaceRules = WORKSPACE_INSTRUCTIONS_PREFIX + "workspace rules"
            sessions.appendMessage("s", MessageRole.SYSTEM,
                if (legacy) "preset\n\n$workspaceRules" else "preset",
                if (legacy) AGENT_PRESET_SYSTEM_METADATA else AGENT_PRESET_ONLY_SYSTEM_METADATA)
            if (!legacy) sessions.appendMessage("s", MessageRole.SYSTEM, workspaceRules, WORKSPACE_INSTRUCTIONS_SYSTEM_METADATA)
            val requests = mutableListOf<ModelGenerationRequest>()
            val service = ConversationTurnService(sessions, twoRounds(emptyList(), requests))
            val model = ModelId("p", "m")
            service.submit("s", model, "Unbound") {}
            assertTrue(requests.last().messages.any { "workspace rules" in it.content })
            val project = SessionProjectSelection("ws", "s", "project", ".", false)
            service.submitWithTools("s", model, "Bound", emptyList(), loop(), ToolDispatcher { _, _ -> error("Unexpected tool") },
                ToolInvocationContext("ws", sessionId = "s", projectSelection = project), systemContext = "Project scope") {}
            assertEquals(listOf("Project scope", "preset"), requests.last().messages.filter { it.role == MessageRole.SYSTEM }.map { it.content })
            assertTrue(sessions.stored.any { "workspace rules" in it.content })
        }
    }

    @Test fun `delivered parent guidance is projected by input without a synthetic transcript entry`() {
        val sessions = Sessions()
        val original = sessions.appendMessage("s", MessageRole.USER, "first task")
        sessions.appendMessage("s", MessageRole.ASSISTANT, "first result")
        val requests = mutableListOf<ModelGenerationRequest>()
        val adapter = object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()
            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                requests += request
                onEvent(ModelEvent.Delta("follow-up result"))
                onEvent(ModelEvent.Completed())
                return ModelCall {}
            }
        }
        val inbox = object : ParentAgentInbox {
            override fun enqueue(workspaceId: String, senderSessionId: String, childSessionId: String,
                message: String, createdAtMillis: Long, maxPending: Int): Long = error("unexpected enqueue")
            override fun messageStatus(workspaceId: String, senderSessionId: String, childSessionId: String, messageId: Long) =
                error("unexpected status query")
            override fun claim(childSessionId: String, turnMessageId: String, limit: Int,
                admits: (List<InboxItem>) -> Boolean): ParentMessageClaim? {
                assertEquals(sessions.stored.last().id, turnMessageId)
                return null
            }
            override fun settle(claim: ParentMessageClaim, delivered: Boolean) = error("unexpected settlement")
            override fun release(claim: ParentMessageClaim) = error("unexpected release")
            override fun delivered(childSessionId: String) = listOf(DeliveredParentMessage(original.id,
                InboxItem(1L, InboxItemKind.PARENT_MESSAGE, childSessionId, "parent", "Guidance", "original clarification")))
            override fun recoverInterruptedClaims() = error("unexpected recovery")
        }
        val service = ConversationTurnService(sessions, adapter, parentMessages = inbox)
        val loop = ToolLoopPlugin(parentMessages = inbox).apply { onEnable() }
        service.runTurnToCompletion("s", ModelId("p", "m"), "follow up", emptyList(), loop,
            ToolDispatcher { _, _ -> error("unexpected tool") }, ToolInvocationContext("ws", sessionId = "s"))

        val history = requests.single().messages.map { it.content }
        assertEquals("first task", history[0])
        assertContains(history[1], "<parent_message source=\"parent\">")
        assertContains(history[1], "original clarification")
        assertEquals(listOf("first result", "follow up"), history.drop(2))
        assertEquals(listOf("first task", "first result", "follow up", "follow-up result"), sessions.stored.map { it.content })
    }

    @Test fun `parent guidance is admitted against the window and released only before adapter dispatch`() {
        for (failure in listOf("preset withdrawn", "turn cancelled", "worker interrupted", "adapter failure", "guidance too large")) {
            val sessions = Sessions()
            var permitted = true
            var dispatches = 0
            val receipts = mutableListOf<String>()
            val body = if (failure == "guidance too large") "指".repeat(8_000) else "check accuracy"
            lateinit var service: ConversationTurnService
            val inbox = object : ParentAgentInbox {
                override fun enqueue(workspaceId: String, senderSessionId: String, childSessionId: String,
                    message: String, createdAtMillis: Long, maxPending: Int): Long = error("unexpected enqueue")
                override fun messageStatus(workspaceId: String, senderSessionId: String, childSessionId: String, messageId: Long) =
                    error("unexpected status query")
                override fun claim(childSessionId: String, turnMessageId: String, limit: Int,
                    admits: (List<InboxItem>) -> Boolean): ParentMessageClaim? {
                    val items = listOf(InboxItem(1L, InboxItemKind.PARENT_MESSAGE, childSessionId, "parent", "Guidance", body))
                    if (!admits(items)) {
                        receipts += "deferred"
                        return null
                    }
                    when (failure) {
                        "preset withdrawn" -> permitted = false
                        "turn cancelled" -> assertTrue(service.cancelTurn(childSessionId))
                        "worker interrupted" -> Thread.currentThread().interrupt()
                    }
                    return ParentMessageClaim("claim", items)
                }
                override fun settle(claim: ParentMessageClaim, delivered: Boolean) {
                    receipts += if (delivered) "delivered" else "unknown"
                }
                override fun release(claim: ParentMessageClaim) { receipts += "released" }
                override fun delivered(childSessionId: String) = emptyList<DeliveredParentMessage>()
                override fun recoverInterruptedClaims() = error("unexpected recovery")
            }
            val adapter = object : ModelAdapterService {
                override fun models() = listOf(ModelDescriptor(ModelId("p", "m"), "fixture"))
                override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                    dispatches++
                    if (failure == "guidance too large") {
                        assertFalse(request.messages.any { "<parent_message" in it.content })
                        onEvent(ModelEvent.Delta("base request still fits"))
                        onEvent(ModelEvent.Completed())
                        return ModelCall {}
                    }
                    assertTrue(request.messages.any { "check accuracy" in it.content })
                    throw ModelRoundNotDispatched("The adapter cannot prove the host did not call it")
                }
            }
            service = ConversationTurnService(sessions, adapter, parentMessages = inbox,
                contextPolicy = ContextPolicy(contextWindowOverride = 1_024))
            val loop = ToolLoopPlugin(parentMessages = inbox).apply { onEnable() }
            try {
                val outcome = service.runTurnToCompletion(
                    "s", ModelId("p", "m"), "task", emptyList(), loop,
                    ToolDispatcher { _, _ -> error("unexpected tool") }, ToolInvocationContext("ws", sessionId = "s"),
                    maySendRound = { permitted },
                )
                if (failure == "guidance too large") assertIs<ToolLoopOutcome.Completed>(outcome)
                else assertIs<ToolLoopOutcome.Stopped>(outcome)
            } finally {
                if (failure == "worker interrupted") Thread.interrupted()
            }
            if (failure == "adapter failure") {
                assertEquals(1, dispatches, failure)
                assertEquals(listOf("unknown"), receipts, failure)
            } else if (failure == "guidance too large") {
                assertEquals(1, dispatches, failure)
                assertEquals(listOf("deferred"), receipts, failure)
            } else {
                assertEquals(0, dispatches, failure)
                assertEquals(listOf("released"), receipts, failure)
            }
        }
    }

    @Test fun `review sends only the chosen patch and stores the command and result`() {
        val sessions = Sessions().apply { appendMessage("s", MessageRole.USER, "previous private message", null) }
        val requests = mutableListOf<ModelGenerationRequest>()
        val adapter = object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()
            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                requests += request
                onEvent(ModelEvent.Delta("One actionable finding"))
                onEvent(ModelEvent.Completed())
                return ModelCall {}
            }
        }
        val notices = object : TurnNoticeSource {
            override fun pending(sessionId: String): List<TurnNotice> = error("Review must not claim conversation notices")
            override fun acknowledge(sessionId: String, ids: List<String>) = error("Review must not consume conversation notices")
        }
        val service = ConversationTurnService(sessions, adapter, notices)
        val source = codeReviewSource()
        val model = ModelId("p", "m")
        assertFailsWith<IllegalStateException> {
            service.submitCodeReview("s", model, "/review change.patch", source.read("other", "change.patch")) {}
        }
        val parameters = GenerationParameters(maxOutputTokens = 400)
        val events = mutableListOf<ModelEvent>()
        service.submitCodeReview("s", model, "/review change.patch", source.read("ws", "change.patch"), parameters) { events += it }
        val request = requests.single()
        assertEquals(parameters, request.parameters)
        assertEquals(PromptCacheMode.DISABLED, request.promptCache?.mode)
        assertTrue(request.tools.isEmpty())
        assertEquals(listOf(MessageRole.SYSTEM, MessageRole.USER), request.messages.map { it.role })
        assertTrue(request.messages.none { "previous private message" in it.content })
        assertTrue("new content" in request.messages.last().content)
        assertEquals(listOf("previous private message", "/review change.patch", "One actionable finding"), sessions.stored.map { it.content })
        assertEquals(sessions.stored.last().id, events.filterIsInstance<ModelEvent.Completed>().single().savedReplyId)
        val metadata = JsonParser.parseString(sessions.stored[1].metadataJson).asJsonObject.getAsJsonObject("code_review")
        assertEquals("observed-revision", metadata.get("revision").asString)
        assertFalse(metadata.has("patch"))
        assertFalse(service.isTurnActive("s"))
    }

    @Test fun `review fails if the provider asks to run a tool`() {
        val sessions = Sessions()
        lateinit var emit: (ModelEvent) -> Unit
        var cancelled = false
        val adapter = object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()
            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                assertTrue(request.tools.isEmpty())
                emit = onEvent
                return ModelCall { cancelled = true }
            }
        }
        val service = ConversationTurnService(sessions, adapter)
        val events = mutableListOf<ModelEvent>()
        service.submitCodeReview("s", ModelId("p", "m"), "/review change.patch", codeReviewSource().read("ws", "change.patch"),
            onEvent = events::add)
        emit(ModelEvent.ToolCallsRequested(listOf(ModelToolCall("call", "write", "{}"))))
        emit(ModelEvent.Completed())
        assertEquals("review_tool_requested", assertIs<ModelEvent.Failed>(events.single()).code)
        assertTrue(cancelled)
        assertEquals(listOf(MessageRole.USER), sessions.stored.map { it.role })
        assertFalse(service.isTurnActive("s"))
    }

    @Test fun `ordinary tool turns publish bounded applied receipts only after persisting and completing`() {
        val requests = mutableListOf<ModelGenerationRequest>()
        val sessions = Sessions()
        val adapter = twoRounds(listOf(ModelToolCall("patch", "read", "{}")), requests)
        val service = ConversationTurnService(sessions, adapter)
        val model = ModelId("p", "m")
        val selection = SessionProjectSelection("ws", "s", "project", ".", false)
        val receipts = List(5) { appliedReview() }
        val emitted = mutableListOf<CodeReviewInput>()
        var completed: ModelEvent.Completed? = null

        service.submitWithTools("s", model, "Implement change", spec, loop(), ToolDispatcher { context, call ->
            assertEquals(400, context.appliedPatchReviewMaxBytes)
            val accept = assertNotNull(context.appliedPatchReviewInput)
            accept(appliedReview(projectId = "different-project"))
            accept(appliedReview(workspaceId = "different-workspace"))
            accept(codeReviewSource().read("ws", "change.patch", projectId = "project"))
            accept(receipts.first())
            receipts.forEach(accept)
            toolResult(call)
        }, ToolInvocationContext("ws", sessionId = "s", projectSelection = selection), reviewMaxBytes = 400,
            onAppliedPatchReviewReady = { selected, sourceReplyId, review ->
                assertFalse(service.isTurnActive("s"))
                assertEquals(model, selected)
                assertEquals(sessions.stored.last().id, sourceReplyId)
                assertEquals(completed?.savedReplyId, sourceReplyId)
                emitted += review
            }) { if (it is ModelEvent.Completed) completed = it }

        assertEquals(listOf("Implement change", "answer"), sessions.stored.map { it.content })
        assertEquals(receipts.take(4), emitted)
    }

    @Test fun `unsuccessful or incomplete ordinary turns never enqueue an applied review`() {
        for (reason in listOf("truncated", "partial", "cancelled", "provider failure", "blank", "write failure", "disabled")) {
            var attempted = 0
            val sessions = Sessions()
            val storage = object : SessionManagerService by sessions {
                override fun appendMessage(sessionId: String, role: MessageRole, content: String, metadataJson: String?): ConversationMessage {
                    if (reason == "write failure" && role == MessageRole.ASSISTANT) error("write failed")
                    return sessions.appendMessage(sessionId, role, content, metadataJson)
                }
            }
            var rounds = 0
            val adapter = object : ModelAdapterService {
                override fun models() = emptyList<ModelDescriptor>()
                override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                    if (++rounds == 1) {
                        onEvent(ModelEvent.ToolCallsRequested(listOf(ModelToolCall("call", "read", "{}"))))
                    } else if (reason != "blank") {
                        onEvent(ModelEvent.Delta("reply"))
                    }
                    if (rounds > 1 && reason == "partial") {
                        onEvent(ModelEvent.ToolCallsRequested(listOf(ModelToolCall("extra", "read", "{}"))))
                    }
                    if (rounds > 1 && reason == "provider failure") onEvent(ModelEvent.Failed("offline", "unavailable"))
                    else onEvent(ModelEvent.Completed(outputLimitReached = rounds > 1 && reason == "truncated"))
                    return ModelCall {}
                }
            }
            val service = ConversationTurnService(storage, adapter)
            val selection = SessionProjectSelection("ws", "s", "project", ".", false)
            val toolLoop = if (reason == "partial") ToolLoopPlugin(ToolLoopLimits(maxRounds = 1)).apply { onEnable() } else loop()
            var dispatched = false
            val enqueue: ((ModelId, String, CodeReviewInput) -> Unit)? = if (reason == "disabled") null else { _, _, _ -> attempted++ }
            service.submitWithTools("s", ModelId("p", "m"), "Implement change", spec, toolLoop, ToolDispatcher { context, call ->
                dispatched = true
                if (reason == "disabled") assertNull(context.appliedPatchReviewInput)
                else assertNotNull(context.appliedPatchReviewInput)(appliedReview())
                if (reason == "cancelled") assertTrue(service.cancelTurn("s"))
                toolResult(call)
            }, ToolInvocationContext("ws", sessionId = "s", projectSelection = selection), onAppliedPatchReviewReady = enqueue) {}

            assertTrue(dispatched, reason)
            assertEquals(0, attempted, reason)
            assertFalse(service.isTurnActive("s"), reason)
        }
    }

    @Test fun `applied review has an independent lease, stores its own result, and stays out of future prompts`() {
        val sessions = Sessions()
        sessions.appendMessage("s", MessageRole.USER, "private prior prompt")
        val sourceReply = sessions.appendMessage("s", MessageRole.ASSISTANT, "applied change")
        val review = appliedReview()
        val requests = mutableListOf<ModelGenerationRequest>()
        lateinit var emitReview: (ModelEvent) -> Unit
        val adapter = object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()
            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                requests += request
                if (requests.size == 1) emitReview = onEvent
                else {
                    onEvent(ModelEvent.Delta("ordinary reply"))
                    onEvent(ModelEvent.Completed())
                }
                return ModelCall {}
            }
        }
        val service = ConversationTurnService(sessions, adapter)
        var foregroundCompletions = 0
        service.onTurnCompleted = { foregroundCompletions++ }
        val model = ModelId("p", "m")
        val events = mutableListOf<ModelEvent>()
        service.reviewAppliedPatch("s", model, review, sourceReply.id, onEvent = events::add)

        val request = requests.single()
        assertFalse(service.isTurnActive("s"))
        assertFalse(service.cancelTurn("s"))
        assertEquals(PromptCacheMode.DISABLED, request.promptCache?.mode)
        assertTrue(request.tools.isEmpty())
        assertEquals(review.messages(), request.messages)
        assertEquals(2, sessions.stored.size)
        val duplicate = mutableListOf<ModelEvent>()
        service.reviewAppliedPatch("s", model, review, sourceReply.id, onEvent = duplicate::add)
        assertEquals("review_unavailable", assertIs<ModelEvent.Failed>(duplicate.single()).code)
        assertEquals(1, requests.size)

        service.submit("s", model, "next prompt") {}
        emitReview(ModelEvent.Delta("isolated review finding"))
        emitReview(ModelEvent.Completed())
        val result = sessions.stored.last()
        val metadata = JsonParser.parseString(result.metadataJson).asJsonObject
        assertEquals(listOf("private prior prompt", "applied change", "next prompt", "ordinary reply", "isolated review finding"),
            sessions.stored.map { it.content })
        assertEquals(MessageRole.ASSISTANT, result.role)
        assertTrue(ConversationTurnService.isAppliedPatchReview(result.metadataJson))
        assertEquals(sourceReply.id, metadata.get("source_reply_id").asString)
        assertEquals(review.snapshot, CodeReviewSnapshot.restore(assertNotNull(result.metadataJson)))
        assertFalse(metadata.getAsJsonObject("code_review").has("patch"))
        assertEquals(result.id, assertIs<ModelEvent.Completed>(events.last()).savedReplyId)
        assertEquals(1, foregroundCompletions)

        service.submit("s", model, "continue work") {}
        assertFalse(requests.last().messages.any { "isolated review finding" in it.content || "changed source" in it.content })
        assertEquals(2, foregroundCompletions)
    }

    @Test fun `revoked truncated and cancelled applied reviews never persist a reply`() {
        for ((reason, code) in listOf("revoked" to "review_unavailable", "truncated" to "review_incomplete", "cancelled" to "review_cancelled")) {
            val sessions = Sessions()
            val source = sessions.appendMessage("s", MessageRole.ASSISTANT, "ordinary reply")
            var allowed = true
            var providerCancelled = false
            lateinit var emit: (ModelEvent) -> Unit
            val adapter = object : ModelAdapterService {
                override fun models() = emptyList<ModelDescriptor>()
                override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                    emit = onEvent
                    return ModelCall { providerCancelled = true }
                }
            }
            val service = ConversationTurnService(sessions, adapter)
            val events = mutableListOf<ModelEvent>()
            val call = service.reviewAppliedPatch("s", ModelId("p", "m"), appliedReview(), source.id,
                checkProject = { check(allowed) }, onEvent = events::add)

            if (reason == "cancelled") call.cancel()
            if (reason == "revoked") allowed = false
            emit(ModelEvent.Delta("draft review"))
            emit(ModelEvent.Completed(outputLimitReached = reason == "truncated"))
            emit(ModelEvent.Completed())

            assertEquals(listOf(source), sessions.stored, reason)
            assertEquals(code, events.filterIsInstance<ModelEvent.Failed>().single().code, reason)
            assertTrue(events.none { it is ModelEvent.Completed }, reason)
            if (reason == "cancelled") assertTrue(providerCancelled)
        }
    }

    private fun appliedReview(workspaceId: String = "ws", projectId: String = "project"): CodeReviewInput {
        val after = "changed source\n".encodeToByteArray()
        val operation = ProjectPatchOperation(
            id = UUID.randomUUID().toString(), workspaceId = workspaceId, sessionId = "s", projectId = projectId,
            selectionId = "selection", path = "src/example.kt", line = 1, expectedRevision = "old", resultRevision = "new",
            resultDigest = MessageDigest.getInstance("SHA-256").digest(after).toHexString(), oldText = null, newText = null,
            state = ProjectPatchState.APPLIED, createdAtMillis = 0L, updatedAtMillis = 1L,
        )
        return codeReviewAppliedPatchInput(operation, "original source\n".encodeToByteArray(), after, 400)
    }

    private fun codeReviewSource() = CodeReviewSource(object : WorkspaceFileService {
        override fun read(workspaceId: String, relativePath: String, offset: Long, maxBytes: Int) =
            WorkspaceFileContent("""
                diff --git a/example.txt b/example.txt
                --- a/example.txt
                +++ b/example.txt
                @@ -1 +1 @@
                -old content
                +new content
            """.trimIndent().plus("\n").encodeToByteArray(), "observed-revision")

        override fun list(workspaceId: String, relativeDirectory: String, cursor: String?, limit: Int) = error("Unexpected list")
        override fun write(workspaceId: String, relativePath: String, bytes: ByteArray, expectedRevision: String?) = error("Unexpected write")
        override fun delete(workspaceId: String, relativePath: String, expectedRevision: String) = error("Unexpected delete")
        override fun move(workspaceId: String, sourceRelativePath: String, destinationRelativePath: String, expectedRevision: String) =
            error("Unexpected move")
    })

    @Test fun `package policy vetoes both user entry paths and drops a decision from a withdrawn generation`() {
        val manifest = ExtensionPackageSource.compile("""
            {"schemaVersion":12,"id":"turn-policy","version":"1.0.0","title":"Policy","description":"Review turns",
            "host":{"api":1,"minVersion":"0.1.0"},"capabilities":["agent.turn-policy.publish"],"tools":[],"commands":[],
            "agent":{"beforeTurn":{"name":"check-turn","source":"(_) => 'block'"}}}
        """.trimIndent().encodeToByteArray())
        val kernel = PluginKernel()
        val owner = PluginInstanceId("pkg.turn-policy", "ws")
        val policies = PackageTurnPolicies()
        val frames = mutableListOf<String>()
        var withdraw = false
        kernel.register(owner, object : ContextPlugin {
            override fun start(context: PluginContext) {
                policies.register(context, manifest, {
                    object : PackageScriptSession {
                        override fun evaluate(source: ByteArray, input: ByteArray): ByteArray {
                            frames += input.decodeToString()
                            if (withdraw) kernel.disable(owner)
                            return (if (withdraw) "continue" else "block").encodeToByteArray()
                        }
                        override fun close() = Unit
                    }
                }, admitted = { true })
            }
        })
        kernel.enable(owner)
        val sessions = Sessions()
        val events = mutableListOf<ModelEvent>()
        var generated = 0
        val adapter = object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()
            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                generated++
                onEvent(ModelEvent.Delta("answer"))
                onEvent(ModelEvent.Completed())
                return ModelCall {}
            }
        }
        val service = ConversationTurnService(sessions, adapter, beforeUserTurn = policies::check)
        val model = ModelId("p", "m")
        val dispatcher = ToolDispatcher { _, _ -> error("Policy test must not run tools") }
        fun submit(tools: List<ModelToolSpec>, parts: List<MessagePart> = emptyList()) =
            service.submitWithTools("s", model, if (parts.isEmpty()) "private prompt" else "", tools, loop(), dispatcher,
                ToolInvocationContext("ws", sessionId = "s"), parts = parts, onEvent = events::add)

        policies.check("foreign", hasText = false, attachmentCount = 1)
        assertTrue(frames.isEmpty())
        submit(spec)
        submit(emptyList(), listOf(MessagePart.Attachment(AttachmentId("fixture"), Interpretation.LOCAL_ONLY)))
        withdraw = true
        submit(spec)
        assertEquals(listOf(
            """{"hasText":true,"attachmentCount":0}""", """{"hasText":false,"attachmentCount":1}""",
            """{"hasText":true,"attachmentCount":0}""",
        ), frames)
        assertEquals(List(3) { "turn_blocked" }, events.filterIsInstance<ModelEvent.Failed>().map { it.code })
        assertTrue(sessions.stored.isEmpty())
        assertEquals(0, generated)
        assertFalse(service.isTurnActive("s"))

        submit(spec)
        assertEquals(1, generated)
        assertEquals(listOf("private prompt", "answer"), sessions.stored.map { it.content })
    }

    @Test fun `retiring a text only session preset cancels the provider and rejects late events`() {
        val manifest = ExtensionPackageSource.compile("""
            {"schemaVersion":17,"id":"session-review","version":"1.0.0","title":"Review","description":"Review turns",
            "host":{"api":1,"minVersion":"0.1.0"},"capabilities":["agent.session-preset.publish"],"tools":[],"commands":[],
            "agent":{"presets":[{"name":"review","title":"Review","instructions":"Review facts.","tools":[]}]}}
        """.trimIndent().encodeToByteArray())
        val kernel = PluginKernel()
        val owner = PluginInstanceId("pkg.session-review", "ws")
        val contributions = PackageAgentContributions()
        kernel.register(owner, object : ContextPlugin {
            override fun start(context: PluginContext) {
                contributions.register(context, manifest, admitted = { true }, publicationId = "publication")
            }
        })
        kernel.enable(owner)
        val preset = contributions.sessionPresets("ws").single()
        val sessions = Sessions()
        val events = mutableListOf<ModelEvent>()
        var cancelled = false
        lateinit var providerEvent: (ModelEvent) -> Unit
        val service = ConversationTurnService(sessions, object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()
            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                providerEvent = onEvent
                assertTrue(request.tools.isEmpty())
                return ModelCall { cancelled = true }
            }
        })
        service.submitWithTools("s", ModelId("p", "m"), "review this", emptyList(), loop(),
            ToolDispatcher { _, _ -> error("No tools") }, ToolInvocationContext("ws", sessionId = "s"),
            sessionPreset = preset, onEvent = events::add)
        assertTrue(service.isTurnActive("s"))
        kernel.disable(owner)
        providerEvent(ModelEvent.Delta("late"))
        providerEvent(ModelEvent.Completed())
        assertTrue(cancelled)
        assertFalse(service.isTurnActive("s"))
        assertEquals("session_preset_withdrawn", events.filterIsInstance<ModelEvent.Failed>().single().code)
        assertEquals(listOf(MessageRole.USER), sessions.stored.map { it.role })
    }

    @Test fun `completed is emitted once after tools and persistence with summed usage`() {
        val sessions = Sessions()
        val events = mutableListOf<ModelEvent>()
        var rounds = 0
        val adapter = object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()
            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                rounds++
                if (rounds == 1) {
                    onEvent(ModelEvent.ToolCallsRequested(listOf(ModelToolCall("c", "read", "{}"))))
                    onEvent(ModelEvent.Completed(inputTokens = 10, outputTokens = 2))
                } else { onEvent(ModelEvent.Delta("answer")); onEvent(ModelEvent.Completed(inputTokens = 20, outputTokens = 3)) }
                return ModelCall {}
            }
        }
        val service = ConversationTurnService(sessions, adapter)
        val foreground = AuthoredPluginForeground().apply { resume(Any()); select("ws", "s") }
        val authoring = requireNotNull(foreground.openTurn("ws", "s"))
        service.submitWithTools("s", ModelId("p", "m"), "prompt", spec, loop(), ToolDispatcher { _, call -> toolResult(call) },
            ToolInvocationContext("ws", sessionId = "s", authoredPluginTurn = authoring)) { event ->
            if (event is ModelEvent.Completed) {
                assertEquals("answer", sessions.stored.last().content)
                assertEquals(sessions.stored.last().id, event.savedReplyId)
                assertFalse(authoring.isOpen)
                val trace = com.google.gson.JsonParser.parseString(sessions.stored.last().metadataJson).asJsonObject.getAsJsonObject("trace")
                assertEquals(30L, trace.get("inputTokens").asLong)
                assertEquals("read", trace.getAsJsonArray("tools").single().asJsonObject.get("name").asString)
            }
            events += event
        }
        assertEquals(2, rounds)
        assertEquals(1, events.filterIsInstance<ModelEvent.Completed>().size)
        assertEquals(30L, events.filterIsInstance<ModelEvent.Completed>().single().inputTokens)
        assertEquals(5L, events.filterIsInstance<ModelEvent.Completed>().single().outputTokens)
        assertTrue(events.indexOfFirst { it is ModelEvent.ToolCallCompleted } < events.indexOfFirst { it is ModelEvent.Completed })
        assertFalse(service.isTurnActive("s"))
    }

    @Test fun `both turn paths keep registration identity in the dispatcher and out of the provider request`() {
        val registry = com.cordiact.core.tool.InMemoryToolDefinitionRegistry()
        fun register(name: String) {
            registry.register(com.cordiact.core.tool.ToolDefinition(
                com.cordiact.core.tool.ToolDescriptor(name, name, name, com.cordiact.core.tool.ToolInputSchema(), "fixture"),
            ) { _, _ -> error("direct execution should not be needed") })
        }
        register("fixture.read")
        register("fixture.parent")
        val registration = requireNotNull(registry.get("fixture.read")?.registration)
        val parentRegistration = requireNotNull(registry.get("fixture.parent")?.registration)
        val specs = listOf(ModelToolSpec("fixture.read", "read", "{}", registration))
        val inherited = ToolInvocationContext("ws", sessionId = "s", toolRegistrations = mapOf("fixture.parent" to parentRegistration))
        for (delegated in listOf(false, true)) {
            val requests = mutableListOf<ModelGenerationRequest>()
            val bindings = mutableListOf<Map<String, com.cordiact.core.tool.ToolRegistration>>()
            val adapter = object : ModelAdapterService {
                override fun models() = emptyList<ModelDescriptor>()
                override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                    requests += request
                    if (requests.size == 1) onEvent(ModelEvent.ToolCallsRequested(listOf(ModelToolCall("c", "fixture.read", "{}"))))
                    else onEvent(ModelEvent.Delta("finished"))
                    onEvent(ModelEvent.Completed())
                    return ModelCall {}
                }
            }
            val service = ConversationTurnService(Sessions(), adapter)
            val dispatcher = ToolDispatcher { context, call -> bindings += context.toolRegistrations; toolResult(call) }
            if (delegated) {
                assertIs<ToolLoopOutcome.Completed>(service.runTurnToCompletion("s", ModelId("p", "m"), "prompt", specs, loop(), dispatcher, inherited))
            } else {
                val events = mutableListOf<ModelEvent>()
                service.submitWithTools("s", ModelId("p", "m"), "prompt", specs, loop(), dispatcher, inherited, onEvent = events::add)
                assertEquals(1, events.filterIsInstance<ModelEvent.Completed>().size)
            }
            assertEquals(2, requests.size)
            assertEquals(listOf(ModelToolSpec("fixture.read", "read", "{}")), requests.first().tools)
            assertEquals(listOf(mapOf("fixture.read" to registration)), bindings)
        }
    }

    private class OneWorkspace : WorkspaceManagerService {
        private val workspace = Workspace("ws", "Fixture", 0, 0)
        override fun get(workspaceId: String) = workspace.takeIf { it.id == workspaceId }
        override fun findSessionWorkspace(workspaceId: String) = get(workspaceId)
        override fun resolveSessionWorkspace(workspaceId: String) = requireNotNull(get(workspaceId))
        override fun initializeDefaultIfEligible() = error("unused")
        override fun create(name: String) = error("unused")
        override fun list(includeArchived: Boolean) = error("unused")
        override fun rename(workspaceId: String, name: String) = error("unused")
        override fun archive(workspaceId: String) = error("unused")
        override fun restore(workspaceId: String) = error("unused")
        override fun select(workspaceId: String) = error("unused")
        override fun activeWorkspace() = error("unused")
        override fun resolveRoot(workspaceId: String) = error("unused")
    }

    private fun manager(registry: InMemoryToolDefinitionRegistry) = ToolManagerPlugin(
        registry, object : MutableToolPreferenceStore {
            override fun isEnabled(workspaceId: String, toolId: String): Boolean? = null
            override fun setEnabled(workspaceId: String, toolId: String, enabled: Boolean?) = error("unused")
        }, OneWorkspace(), ToolPluginStateLookup { PluginState.ENABLED },
    ).apply { onEnable() }

    private fun fixture(registry: InMemoryToolDefinitionRegistry, id: String, owner: String = "fixture.owner",
        parameters: List<ToolParameter> = emptyList(), execute: ToolExecutor): ModelToolSpec {
        registry.register(ToolDefinition(ToolDescriptor(id, "Display name", "Description", ToolInputSchema(parameters),
            owner, defaultEnabled = true), execute))
        return ModelToolSpec(id, "Description", "{}", requireNotNull(registry.get(id)?.registration))
    }

    private fun twoRounds(calls: List<ModelToolCall>, requests: MutableList<ModelGenerationRequest>,
        forged: List<ModelEvent> = emptyList()) = object : ModelAdapterService {
        override fun models() = emptyList<ModelDescriptor>()
        override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
            requests += request
            forged.forEach(onEvent)
            if (requests.size == 1 && calls.isNotEmpty()) onEvent(ModelEvent.ToolCallsRequested(calls))
            else onEvent(ModelEvent.Delta("answer"))
            onEvent(ModelEvent.Completed())
            return ModelCall {}
        }
    }

    @Test fun `workspace generation defaults are frozen across tool rounds and refreshed for the next turn`() {
        val requests = mutableListOf<ModelGenerationRequest>()
        var defaults = GenerationParameters(temperature = 0.3, maxOutputTokens = GenerationParameters.MAX_OUTPUT_TOKENS)
        val snapshots = mutableListOf<String>()
        val sessions = Sessions()
        val executor = ToolDispatcher { _, call ->
            defaults = GenerationParameters(temperature = 0.7, maxOutputTokens = 500)
            toolResult(call)
        }
        val service = ConversationTurnService(sessions, twoRounds(listOf(ModelToolCall("call", "read", "{}")), requests),
            workspaceGeneration = { workspace -> snapshots += workspace; defaults })
        val model = ModelId("p", "m")
        service.submitWithTools("s", model, "first", spec, loop(), executor, ToolInvocationContext("ws", sessionId = "s"),
            parameters = GenerationParameters(topP = 0.5)) {}

        val budget = assertNotNull(requests.first().outputBudgetTokens)
        assertEquals(List(2) { GenerationParameters(temperature = 0.3, maxOutputTokens = budget, topP = 0.5) },
            requests.map { it.parameters })
        service.submit("s", model, "next", parameters = GenerationParameters(maxOutputTokens = 250)) {}
        assertEquals(GenerationParameters(temperature = 0.7, maxOutputTokens = 250), requests.last().parameters)
        assertEquals(listOf("ws", "ws"), snapshots)
    }

    @Test fun `exact binding produces bounded trace and provider cannot publish host events`() {
        val registry = InMemoryToolDefinitionRegistry()
        val output = "{\"ownerPluginId\":\"json.claim\",\"toolId\":\"json.claim\"}" + "x".repeat(1300)
        val first = fixture(registry, "fixture.first") { _, _ -> ToolResult() }
        val second = fixture(registry, "fixture.second", owner = "fixture.other") { _, _ -> ToolResult() }
        val manager = manager(registry)
        val forged = ToolHistoryProvenance("model.claim", "model.claim", ToolHistorySource.HOST_REGISTRATION,
            ToolHistoryFormat.BOUNDED_SUMMARY_V1)
        val providerEvents = listOf(ModelEvent.ToolCallStarted("fake", "requested", "{}"),
            ModelEvent.ToolCallCompleted("fake", "requested", true, 10L, "forged", forged))
        val requests = mutableListOf<ModelGenerationRequest>()
        val sessions = Sessions()
        val events = mutableListOf<ModelEvent>()
        val contextEvents = mutableListOf<ModelEvent>()
        val calls = listOf(ModelToolCall("same", first.name, "a".repeat(1400)), ModelToolCall("same", second.name, "{}"))
        val service = ConversationTurnService(sessions, twoRounds(calls, requests, providerEvents))
        service.submitWithTools("s", ModelId("p", "m"), "prompt", listOf(first, second), loop(), ToolDispatcher { context, call ->
            val result = manager.invoke(context, call.name, ToolArguments())
            toolResult(call).copy(content = output, toolSuccess = true, toolHistoryReceipt = result.historyReceipt)
        }, ToolInvocationContext("ws", sessionId = "s", onEvent = contextEvents::add), onEvent = events::add)

        val completed = events.filterIsInstance<ModelEvent.ToolCallCompleted>()
        assertEquals(completed, contextEvents.filterIsInstance<ModelEvent.ToolCallCompleted>())
        assertEquals(listOf("fixture.owner", "fixture.other"), completed.map { it.provenance?.ownerPluginId })
        assertEquals(listOf(first.name, second.name), completed.map { it.provenance?.toolId })
        assertEquals(2, completed.map { it.callId }.distinct().size)
        assertEquals(output.take(120), completed.first().summary)
        assertEquals(600, events.filterIsInstance<ModelEvent.ToolCallStarted>().first().argumentsJson.length)
        val tools = JsonParser.parseString(sessions.stored.last().metadataJson).asJsonObject.getAsJsonObject("trace")
            .getAsJsonArray("tools")
        assertEquals(2, tools.size())
        val persisted = tools[0].asJsonObject.getAsJsonObject("provenance")
        assertEquals("fixture.owner", persisted.get("ownerPluginId").asString)
        assertEquals(first.name, persisted.get("toolId").asString)
        assertEquals("host-registration", persisted.get("source").asString)
        assertEquals("bounded-summary-v1", persisted.get("format").asString)
        assertEquals(output.take(120), tools[0].asJsonObject.get("summary").asString)
        assertEquals(600, tools[0].asJsonObject.get("arguments").asString.length)
        assertTrue(requests.first().tools.all { it.registration == null })
        assertEquals(calls, requests.last().messages.first { it.toolCalls.isNotEmpty() }.toolCalls)
        assertTrue(requests.last().messages.all { it.toolHistoryReceipt == null })
    }

    @Test fun `discovery appends fitting tools at a model boundary and rejects stale registrations`() {
        val model = ModelId("p", "m")
        for (delegated in listOf(false, true)) {
            val registry = InMemoryToolDefinitionRegistry()
            val manager = manager(registry)
            var executions = 0
            var replacementExecutions = 0
            val direct = fixture(registry, "fixture.direct") { _, _ -> error("unexpected direct tool call") }
            val deferred = fixture(registry, "fixture.deferred") { _, _ -> executions++; ToolResult() }
                .copy(deferred = true)
            val large = ModelToolSpec("fixture.large", "Large tool",
                """{"type":"object","description":"${"large ".repeat(30_000)}"}""", deferred = true)
            val requests = mutableListOf<ModelGenerationRequest>()
            val adapter = object : ModelAdapterService {
                override fun models() = listOf(ModelDescriptor(model, "fixture", contextWindowTokens = 16_384))
                override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                    requests += request
                    val calls = when (requests.size) {
                        1 -> listOf(
                            ModelToolCall("search", TOOL_SEARCH_TOOL_ID, """{"query":"fixture"}"""),
                            ModelToolCall("premature", deferred.name, "{}"),
                        )
                        2 -> listOf(ModelToolCall("ready", deferred.name, "{}"))
                        3 -> {
                            registry.unregister(deferred.name)
                            fixture(registry, deferred.name) { _, _ -> replacementExecutions++; ToolResult() }
                            listOf(ModelToolCall("retired", deferred.name, "{}"))
                        }
                        else -> emptyList()
                    }
                    if (calls.isEmpty()) onEvent(ModelEvent.Delta("done"))
                    else onEvent(ModelEvent.ToolCallsRequested(calls))
                    onEvent(ModelEvent.Completed())
                    return ModelCall {}
                }
            }
            val service = ConversationTurnService(Sessions(), adapter, toolDiscovery = { context, query, eligible ->
                assertEquals("fixture", query)
                assertEquals(setOf(deferred.name, large.name), eligible)
                assertSame(deferred.registration, context.toolRegistrations[deferred.name])
                listOf(large.name, "fixture.outside", deferred.name)
            })
            val dispatcher = ToolDispatcher { context, call ->
                try {
                    manager.invoke(context, call.name, ToolArguments())
                    toolResult(call).copy(toolSuccess = true)
                } catch (_: ToolManagerException) {
                    toolResult(call).copy(toolSuccess = false)
                }
            }
            val context = ToolInvocationContext("ws", sessionId = "s")
            val specs = listOf(large, deferred, direct)
            if (delegated) {
                assertIs<ToolLoopOutcome.Completed>(
                    service.runTurnToCompletion("s", model, "discover", specs, loop(), dispatcher, context),
                )
            } else {
                val events = mutableListOf<ModelEvent>()
                service.submitWithTools("s", model, "discover", specs, loop(), dispatcher, context, onEvent = events::add)
                assertIs<ModelEvent.Completed>(events.last())
            }
            assertEquals(4, requests.size)
            assertEquals(listOf(direct.name, TOOL_SEARCH_TOOL_ID), requests[0].tools.map { it.name })
            val loaded = listOf(direct.name, TOOL_SEARCH_TOOL_ID, deferred.name)
            assertTrue(requests.drop(1).all { it.tools.map(ModelToolSpec::name) == loaded })
            assertTrue(requests.flatMap { it.tools }.all { it.registration == null && !it.deferred })
            val prefixDigests = requests.map { requireNotNull(it.promptCache).prefixDigest }
            assertNotEquals(prefixDigests[0], prefixDigests[1])
            assertEquals(1, prefixDigests.drop(1).toSet().size)
            val results = requests.last().messages.filter { it.role == MessageRole.TOOL }.associateBy { it.toolCallId }
            assertEquals(TOOL_SEARCH_TOOL_ID, results.getValue("search").toolName)
            assertEquals(listOf(wireName(large.name), wireName(deferred.name)),
                JsonParser.parseString(results.getValue("search").content).asJsonObject
                    .getAsJsonArray("matches").map { it.asString })
            assertEquals(false, results.getValue("premature").toolSuccess)
            assertEquals(true, results.getValue("ready").toolSuccess)
            assertEquals(false, results.getValue("retired").toolSuccess)
            assertEquals(1, executions)
            assertEquals(0, replacementExecutions)
        }
    }

    @Test fun `unbound stale relayed failed and sensitive results do not acquire provenance`() {
        val registry = InMemoryToolDefinitionRegistry()
        var staleExecutions = 0
        val good = fixture(registry, "fixture.good") { _, _ -> ToolResult() }
        val unbound = fixture(registry, "fixture.unbound") { _, _ -> ToolResult() }.copy(registration = null)
        val stale = fixture(registry, "fixture.stale") { _, _ -> staleExecutions++; ToolResult() }
        registry.unregister(stale.name)
        fixture(registry, stale.name) { _, _ -> staleExecutions++; ToolResult() }
        val failed = fixture(registry, "fixture.failed") { _, _ -> ToolResult(mapOf("ok" to ToolValue.BooleanValue(false))) }
        val secretArg = fixture(registry, "fixture.secret_arg", parameters = listOf(ToolParameter("value", ToolValueType.STRING,
            sensitive = true))) { _, arguments ->
            assertEquals(ToolValue.StringValue("secret-arg"), arguments.values["value"])
            ToolResult()
        }
        val secretOut = fixture(registry, "fixture.secret_out") { _, _ ->
            ToolResult(sensitivePayload = SensitivePayload.of("secret-result".toByteArray()))
        }
        val specs = listOf(good, unbound, stale, failed, secretArg, secretOut)
        val calls = specs.mapIndexed { index, spec -> ModelToolCall("call-$index", spec.name, "{\"value\":\"secret-arg\"}") } +
            ModelToolCall("replay", good.name, "{}")
        val manager = manager(registry)
        var held: ToolHistoryReceipt? = null
        val events = mutableListOf<ModelEvent>()
        val sessions = Sessions()
        val service = ConversationTurnService(sessions, twoRounds(calls, mutableListOf()))
        service.submitWithTools("s", ModelId("p", "m"), "prompt", specs, loop(), ToolDispatcher { context, call ->
            assertNull(context.onEvent, "The dispatcher cannot inject a lifecycle event")
            if (call.id == "replay") return@ToolDispatcher toolResult(call).copy(toolHistoryReceipt = requireNotNull(held))
            val result = try {
                manager.invoke(context, call.name, if (call.name == secretArg.name) {
                    ToolArguments(mapOf("value" to ToolValue.StringValue("secret-arg")))
                } else ToolArguments())
            } catch (refused: ToolManagerException) {
                assertEquals(ToolManagerException.Code.TOOL_NOT_REGISTERED, refused.code)
                return@ToolDispatcher toolResult(call).copy(toolSuccess = false)
            }
            result.sensitivePayload?.close()
            if (call.name == good.name) held = result.historyReceipt
            // Deliberately reports success even for a result that the manager rejected as failed.
            toolResult(call).copy(
                content = if (call.name == secretOut.name) "private-result-wrapper" else if (call.name == secretArg.name) "echoed-secret-input" else "ok",
                toolSuccess = true,
                toolHistoryReceipt = result.historyReceipt,
                suppressToolHistorySummary = result.sensitivePayload != null,
            )
        }, ToolInvocationContext("ws"), onEvent = events::add)

        val completed = events.filterIsInstance<ModelEvent.ToolCallCompleted>()
        assertEquals(7, completed.size)
        assertEquals(good.name, completed.first().provenance?.toolId)
        assertTrue(completed.drop(1).all { it.provenance == null })
        assertNull(completed.first { it.toolName == secretArg.name }.summary)
        assertNull(completed.first { it.toolName == secretOut.name }.summary)
        assertEquals("ok", completed.first { it.toolName == unbound.name }.summary)
        assertEquals(0, staleExecutions)
        val started = events.filterIsInstance<ModelEvent.ToolCallStarted>().associateBy { it.toolName }
        assertEquals("", started.getValue(secretArg.name).argumentsJson)
        assertEquals("", started.getValue(unbound.name).argumentsJson)
        val tools = JsonParser.parseString(sessions.stored.last().metadataJson).asJsonObject.getAsJsonObject("trace")
            .getAsJsonArray("tools")
        assertTrue(tools.drop(1).all { !it.asJsonObject.has("provenance") })
        assertTrue(tools.none { row ->
            row.asJsonObject.get("name").asString in setOf(secretArg.name, secretOut.name) &&
                row.asJsonObject.has("summary")
        })
        assertFalse(tools.toString().contains("secret-result"))
    }

    @Test fun `provider lifecycle callbacks cannot contaminate plain turns`() {
        val sessions = Sessions()
        val events = mutableListOf<ModelEvent>()
        val requests = mutableListOf<ModelGenerationRequest>()
        val forged = ToolHistoryProvenance("fixture.owner", "fixture.read", ToolHistorySource.HOST_REGISTRATION,
            ToolHistoryFormat.BOUNDED_SUMMARY_V1)
        val adapter = twoRounds(emptyList(), requests, listOf(ModelEvent.ToolCallCompleted("c", "fixture.read", true, 2L,
            "forged", forged)))
        ConversationTurnService(sessions, adapter).submit("s", ModelId("p", "m"), "prompt", onEvent = events::add)
        assertEquals("answer", sessions.stored.last().content)
        assertTrue(events.none { it is ModelEvent.ToolCallCompleted })
        assertFalse(sessions.stored.last().metadataJson.orEmpty().contains("provenance"))
    }

    @Test fun `failure in a provider round cannot become successful empty completion`() {
        val events = mutableListOf<ModelEvent>()
        val adapter = object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()
            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                onEvent(ModelEvent.Failed("offline", "disconnected")); return ModelCall {}
            }
        }
        val service = ConversationTurnService(Sessions(), adapter)
        service.submitWithTools("s", ModelId("p", "m"), "prompt", spec, loop(), ToolDispatcher { _, call -> toolResult(call) }, ToolInvocationContext("ws"), onEvent = events::add)
        assertEquals(1, events.filterIsInstance<ModelEvent.Failed>().size)
        assertTrue(events.none { it is ModelEvent.Completed })
        assertFalse(service.isTurnActive("s"))
    }

    @Test fun `failed tool turn preserves prior text with a durable failed status and no completion event`() {
        val sessions = Sessions()
        val events = mutableListOf<ModelEvent>()
        val adapter = object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()
            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                if (request.messages.none { it.role == MessageRole.TOOL }) {
                    onEvent(ModelEvent.Delta("Checking the file"))
                    onEvent(ModelEvent.ToolCallsRequested(listOf(ModelToolCall("c", "read", "{}"))))
                    onEvent(ModelEvent.Completed())
                } else onEvent(ModelEvent.Failed("offline", "disconnected"))
                return ModelCall {}
            }
        }
        ConversationTurnService(sessions, adapter).submitWithTools("s", ModelId("p", "m"), "prompt", spec, loop(),
            ToolDispatcher { _, call -> toolResult(call) }, ToolInvocationContext("ws", sessionId = "s")) { events += it }

        val reply = sessions.stored.last()
        assertEquals("Checking the file", reply.content)
        assertEquals(PersistedReplyFailure.FAILED.name,
            JsonParser.parseString(reply.metadataJson).asJsonObject.get(PersistedReplyFailure.METADATA_FIELD).asString)
        assertEquals("offline", events.filterIsInstance<ModelEvent.Failed>().single().code)
        assertTrue(events.none { it is ModelEvent.Completed })
    }

    @Test fun `cancel exact controller while dispatcher awaits human approval without a provider round`() {
        val gate = DefaultApprovalGateway()
        val foreground = AuthoredPluginForeground().apply { resume(Any()); select("ws", "s") }
        val authoring = requireNotNull(foreground.openTurn("ws", "s"))
        val entered = CountDownLatch(1)
        val controller = java.util.concurrent.atomic.AtomicReference<ModelCall>()
        val events = java.util.Collections.synchronizedList(mutableListOf<ModelEvent>())
        val adapter = object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()
            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                onEvent(ModelEvent.ToolCallsRequested(listOf(ModelToolCall("c", "read", "{}"))))
                onEvent(ModelEvent.Completed())
                return ModelCall { }
            }
        }
        val service = ConversationTurnService(Sessions(), adapter)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit {
                service.submitWithTools("s", ModelId("p", "m"), "prompt", spec, loop(), ToolDispatcher { context, call ->
                    assertSame(authoring, context.authoredPluginTurn)
                    entered.countDown()
                    val decision = gate.requestApproval(ApprovalRequest("once", call.name, "Approval", isCurrent = { authoring.isOpen }))
                    assertFalse(decision.approved)
                    toolResult(call)
                }, ToolInvocationContext("ws", sessionId = "s", authoredPluginTurn = authoring),
                    onModelCallStarted = controller::set, onEvent = events::add)
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            controller.get().cancel()
            assertFalse(authoring.isOpen)
            // Trigger a liveness observation even if the request registered just before cancellation.
            assertTrue(gate.pendingRequests().isEmpty())
            result.get(2, TimeUnit.SECONDS)
            assertEquals("turn_cancelled", events.filterIsInstance<ModelEvent.Failed>().single().code)
            assertFalse(service.isTurnActive("s"))
        } finally { executor.shutdownNow() }
    }

    @Test fun `cancel during in flight tool round releases wait and rejects later events`() {
        val entered = CountDownLatch(1)
        val providerCancelled = AtomicBoolean(false)
        val events = java.util.Collections.synchronizedList(mutableListOf<ModelEvent>())
        val adapter = object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()
            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                entered.countDown()
                return ModelCall { providerCancelled.set(true); onEvent(ModelEvent.Delta("late")) }
            }
        }
        val service = ConversationTurnService(Sessions(), adapter)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit {
                service.submitWithTools("s", ModelId("p", "m"), "prompt", spec, loop(), ToolDispatcher { _, call -> toolResult(call) }, ToolInvocationContext("ws"), onEvent = events::add)
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(service.cancelTurn("s"))
            result.get(2, TimeUnit.SECONDS)
            assertTrue(providerCancelled.get())
            assertEquals("turn_cancelled", events.filterIsInstance<ModelEvent.Failed>().single().code)
            assertTrue(events.none { it is ModelEvent.Delta || it is ModelEvent.Completed })
            assertFalse(service.isTurnActive("s"))
        } finally { executor.shutdownNow() }
    }
}
