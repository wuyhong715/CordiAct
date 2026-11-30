package com.cordiact.app.conversation

import com.cordiact.core.conversation.ModelCall
import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.ModelId
import com.cordiact.core.conversation.ModelRoutePin
import com.cordiact.core.development.AppliedPatchReviewEvidence
import com.cordiact.core.development.CodeReviewInput
import com.cordiact.core.development.ProjectPatchReviewState
import com.cordiact.core.development.ProjectPatchReviewStore
import com.cordiact.core.development.SessionProjectBindings
import com.cordiact.core.development.SessionProjectSelection
import com.cordiact.model.providers.ConversationTurnService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Runs authorized review snapshots sequentially. Queued patch bytes exist only in this process. */
internal class AutomaticProjectReviewRunner(
    private val store: ProjectPatchReviewStore,
    private val settings: WorkspaceAutomaticCodeReviewSettings,
    private val projects: SessionProjectBindings,
    private val turns: ConversationTurnService,
    scope: CoroutineScope,
    private val notifyTranscript: () -> Unit,
    private val reportError: (Exception) -> Unit,
) {
    private class Request(
        val selection: SessionProjectSelection, val authorization: String, val model: ModelId,
        val route: ModelRoutePin, val sourceReplyId: String, val input: CodeReviewInput, val proof: AppliedPatchReviewEvidence,
    )

    private val queue = Channel<Request>(capacity = 8)

    init {
        scope.launch {
            try {
                for (request in queue) {
                    try { review(request) }
                    catch (failure: kotlinx.coroutines.CancellationException) { throw failure }
                    catch (failure: Exception) { reportError(failure) }
                }
            } finally {
                queue.close()
                while (true) {
                    val request = queue.tryReceive().getOrNull() ?: break
                    settle(request, ProjectPatchReviewState.QUEUED, ProjectPatchReviewState.CANCELLED)
                }
            }
        }
    }

    fun enqueue(
        selection: SessionProjectSelection, authorization: String, model: ModelId,
        route: ModelRoutePin, sourceReplyId: String, input: CodeReviewInput,
    ) {
        val evidence = input.snapshot as? AppliedPatchReviewEvidence ?: return
        if (input.workspaceId != selection.workspaceId || evidence.projectId != selection.projectId) return
        val request = Request(selection, authorization, model, route, sourceReplyId, input, evidence)
        try {
            if (!store.queueReview(selection, evidence, sourceReplyId)) return
            if (queue.trySend(request).isFailure) settle(request, ProjectPatchReviewState.QUEUED, ProjectPatchReviewState.CANCELLED)
        } catch (failure: Exception) {
            reportError(failure)
        }
    }

    private suspend fun review(request: Request) {
        val queued = ProjectPatchReviewState.QUEUED
        val running = ProjectPatchReviewState.RUNNING
        try {
            checkCurrent(request)
        } catch (_: Exception) {
            settle(request, queued, ProjectPatchReviewState.CANCELLED)
            return
        }
        if (!settle(request, queued, running)) return
        var call: ModelCall? = null
        try {
            val completed = CompletableDeferred<ModelEvent>()
            val event = withTimeoutOrNull(REVIEW_TIMEOUT_MILLIS) {
                call = turns.reviewAppliedPatch(request.selection.sessionId, request.model, request.input, request.sourceReplyId,
                    route = request.route, checkProject = { checkCurrent(request) }) { event ->
                    if (event is ModelEvent.Completed || event is ModelEvent.Failed) completed.complete(event)
                }
                completed.await()
            }
            val saved = (event as? ModelEvent.Completed)?.savedReplyId
            val outcome = when {
                saved != null -> ProjectPatchReviewState.COMPLETED
                event == null -> ProjectPatchReviewState.UNKNOWN
                event is ModelEvent.Failed && event.code in CANCELLED_EVENTS -> ProjectPatchReviewState.CANCELLED
                else -> ProjectPatchReviewState.FAILED
            }
            if (saved != null) notifyTranscript()
            settle(request, running, outcome, saved)
        } catch (failure: kotlinx.coroutines.CancellationException) {
            settle(request, running, ProjectPatchReviewState.UNKNOWN)
            throw failure
        } catch (failure: Exception) {
            settle(request, running, ProjectPatchReviewState.UNKNOWN)
            throw failure
        } finally {
            call?.cancel()
        }
    }

    private fun checkCurrent(request: Request) {
        val selection = request.selection
        check(settings.authorization(selection.workspaceId) == request.authorization) { "Automatic review authorization changed" }
        projects.withExpected(selection.workspaceId, selection.sessionId, selection) {}
    }

    private fun settle(
        request: Request, expected: ProjectPatchReviewState, next: ProjectPatchReviewState, resultMessageId: String? = null,
    ): Boolean = store.transitionReview(request.selection.workspaceId, request.selection.sessionId,
        request.proof.operationId, expected, next, resultMessageId)

    private companion object {
        const val REVIEW_TIMEOUT_MILLIS = 120_000L
        val CANCELLED_EVENTS = setOf("review_cancelled", "review_unavailable")
    }
}
