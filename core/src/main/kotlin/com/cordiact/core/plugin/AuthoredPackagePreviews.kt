package com.cordiact.core.plugin

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A package review can outlive the model turn that offered it, within the same foreground session. */
class AuthoredPackagePreviews(private val foreground: AuthoredPluginForeground) {
    class Offer internal constructor(
        private val lifetime: AuthoredPluginTurn,
        internal val artifact: ExtensionPackageArtifact,
    ) {
        val manifest get() = artifact.manifest
        val workspaceId get() = lifetime.workspaceId
        val sessionId get() = lifetime.sessionId
        val isCurrent get() = lifetime.isOpen
        internal fun <T> commit(block: () -> T): T = lifetime.commit(block)
        internal fun close() = lifetime.close()
    }

    private val pending = MutableStateFlow<Offer?>(null)
    val current = pending.asStateFlow()

    internal fun offer(turn: AuthoredPluginTurn, artifact: ExtensionPackageArtifact): ExtensionPackageManifest {
        val lifetime = checkNotNull(foreground.openPackageReview(turn)) { "PACKAGE_CONFIRMATION_EXPIRED" }
        val offer = Offer(lifetime, artifact)
        lifetime.onClose { pending.compareAndSet(offer, null) }
        lifetime.commit { pending.value = offer }
        return offer.manifest
    }
}
