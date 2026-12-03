package com.cordiact.model.providers

import com.cordiact.core.attachment.AttachmentAuditAction
import com.cordiact.core.attachment.AttachmentAuditDecision
import com.cordiact.core.attachment.AttachmentAuditEvent
import com.cordiact.core.attachment.AttachmentAuditSink
import com.cordiact.core.attachment.AttachmentErrorCode
import com.cordiact.core.attachment.AttachmentException
import com.cordiact.core.attachment.AttachmentInputCapability
import com.cordiact.core.attachment.AttachmentLimits
import com.cordiact.core.attachment.AttachmentPlanner
import com.cordiact.core.attachment.AttachmentReader
import com.cordiact.core.attachment.MessagePart
import com.cordiact.core.attachment.MessageParts
import com.cordiact.core.attachment.TransmissionPlan
import com.cordiact.core.attachment.TransmissionRequest
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.ModelGenerationRequest
import com.cordiact.core.conversation.ModelMessage
import com.cordiact.model.providers.attachment.AttachmentWireEncoder
import com.google.gson.JsonArray
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

internal class ProviderAttachmentTransmission(
    private val config: ModelProviderConfig,
    private val attachmentReader: AttachmentReader?,
    private val attachmentLimits: AttachmentLimits,
    private val attachmentPolicy: com.cordiact.core.attachment.AttachmentPolicyProvider?,
    private val attachmentAudit: AttachmentAuditSink,
) {
    /**
     * Validates every message that carries attachment parts, before any network work.
     *
     * Returns one immutable plan per attachment message, keyed by the message itself so the body
     * builder can attach the exact plan that was approved.
     */
    fun preflightAttachments(request: ModelGenerationRequest): Map<ModelMessage, TransmissionPlan> {
        val withAttachments = request.messages.filter { hasAttachmentParts(it) }
        if (withAttachments.isEmpty()) return emptyMap()

        val workspaceId = request.workspaceId ?: throw AttachmentException(
            AttachmentErrorCode.CROSS_WORKSPACE,
            "Attachment messages need a Workspace context",
        )
        val reader = attachmentReader ?: throw AttachmentException(
            AttachmentErrorCode.STORAGE_FAILURE,
            "No attachment store is wired into ${config.providerId}",
        )
        val capability = config.attachmentCapabilities[request.model.modelId]
            ?: AttachmentInputCapability.UNSUPPORTED
        val planner = AttachmentPlanner(reader, com.cordiact.core.attachment.AttachmentPolicy.validate(attachmentPolicy?.limits() ?: attachmentLimits))
        val plans = LinkedHashMap<ModelMessage, TransmissionPlan>(withAttachments.size)
        for (message in withAttachments) {
            val plan = try {
                if (message.role != MessageRole.USER) {
                    throw AttachmentException(
                        AttachmentErrorCode.UNSUPPORTED_INTERPRETATION,
                        "Only user messages may carry attachments",
                    )
                }
                // `content` is only a projection of the parts. If it says something the parts do
                // not, sending the parts would silently drop the user's words.
                val projection = MessageParts.plainText(message.parts)
                if (message.content.isNotBlank() && message.content != projection) {
                    throw AttachmentException(
                        AttachmentErrorCode.EMPTY_MESSAGE,
                        "The message text is not represented in its parts; rebuild the message before sending",
                    )
                }
                planner.plan(
                    TransmissionRequest(
                        workspaceId = workspaceId,
                        sessionId = request.sessionId,
                        providerId = config.providerId,
                        modelId = request.model.modelId,
                        protocol = config.protocol.name,
                        endpointRevision = endpointRevision(),
                        policyRevision = ATTACHMENT_POLICY_REVISION,
                        capability = capability,
                        parts = message.parts,
                    ),
                )
            } catch (failure: AttachmentException) {
                recordDenied(
                    workspaceId = workspaceId,
                    request = request,
                    attachmentId = message.parts.filterIsInstance<MessagePart.Attachment>().firstOrNull()?.id?.value,
                    reasonCode = failure.code.name,
                )
                throw failure
            }

            for (attachment in plan.attachments) {
                try {
                    attachmentAudit.record(
                        AttachmentAuditEvent(
                            action = AttachmentAuditAction.SEND,
                            decision = AttachmentAuditDecision.ALLOWED,
                            workspaceId = workspaceId,
                            sessionId = request.sessionId,
                            attachmentId = attachment.attachmentId.value,
                            renditionId = attachment.renditionId,
                            mimeType = attachment.mimeType,
                            byteSize = attachment.byteSize,
                            sha256 = attachment.sha256,
                            endpointFingerprint = plan.fingerprint.take(16),
                            interpretation = attachment.interpretation,
                            policyRevision = plan.policyRevision,
                        ),
                    )
                } catch (failure: Exception) {
                    throw AttachmentException(
                        AttachmentErrorCode.STORAGE_FAILURE,
                        "The attachment audit log is unavailable; the request was not sent",
                        failure,
                    )
                }
            }
            plans[message] = plan
        }
        return plans
    }

    /** A denied send is refused regardless of whether the audit sink itself is healthy. */
    private fun recordDenied(
        workspaceId: String,
        request: ModelGenerationRequest,
        attachmentId: String?,
        reasonCode: String,
    ) {
        runCatching {
            attachmentAudit.record(
                AttachmentAuditEvent(
                    action = AttachmentAuditAction.SEND,
                    decision = AttachmentAuditDecision.DENIED,
                    workspaceId = workspaceId,
                    sessionId = request.sessionId,
                    attachmentId = attachmentId,
                    reasonCode = reasonCode,
                    policyRevision = ATTACHMENT_POLICY_REVISION,
                ),
            )
        }
    }

    fun hasAttachmentParts(message: ModelMessage): Boolean =
        message.parts.any { part -> part is MessagePart.Attachment }

    /**
     * Returns the approved plan for [message], or null for a text-only message.
     *
     * A message that carries attachment parts but has no plan is a bug in the caller, and is
     * refused here rather than encoded as text: dropping media silently is the one outcome this
     * feature must never produce.
     */
    fun planFor(
        plans: Map<ModelMessage, TransmissionPlan>,
        message: ModelMessage,
    ): TransmissionPlan? {
        val plan = plans[message]
        if (plan == null && hasAttachmentParts(message)) {
            throw AttachmentException(
                AttachmentErrorCode.UNSUPPORTED_CAPABILITY,
                "An attachment message reached the request body without an approved plan",
            )
        }
        return plan
    }

    /** Content blocks for one planned message, in the order the user selected them. */
    fun attachmentBlocks(request: ModelGenerationRequest, plan: TransmissionPlan): JsonArray {
        val workspaceId = request.workspaceId ?: throw AttachmentException(
            AttachmentErrorCode.CROSS_WORKSPACE,
            "Attachment messages need a Workspace context",
        )
        val reader = attachmentReader ?: throw AttachmentException(
            AttachmentErrorCode.STORAGE_FAILURE,
            "No attachment store is wired into ${config.providerId}",
        )
        val encoder = AttachmentWireEncoder { planned ->
            reader.open(workspaceId, planned.attachmentId, planned.renditionId).use { it.readBytes() }
        }
        return JsonArray().apply {
            encoder.encodeOrdered(config.protocol, plan).forEach(::add)
        }
    }

    /** Stable identifier for the endpoint, so a plan cannot be reused after the URL changes. */
    private fun endpointRevision(): String = MessageDigest.getInstance("SHA-256")
        .digest(config.endpoint.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
        .take(16)

    private companion object {
        /** Bumped when the attachment policy (limits, interpretations) changes materially. */
        private const val ATTACHMENT_POLICY_REVISION = "p0-1"
    }
}
