package com.cordiact.core.plugin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class UnifiedPluginManifestTest {
    private val signature = PluginSignature(
        algorithm = "ed25519",
        keyId = "test-key",
        digest = "0123456789abcdef0123456789abcdef",
    )

    @Test
    fun convertsProductTargetToExistingHostTarget() {
        val manifest = UnifiedPluginManifest(
            id = "core.cordi-coordinator",
            version = "1.0.0",
            apiVersion = 1,
            executionTarget = PluginExecutionTarget.MOBILE_NATIVE,
            entrypoint = "core.cordi.Coordinator",
            protectedPlugin = true,
            contributions = listOf(
                PluginContributionDescriptor("core.cordi", PluginContributionKind.AGENT_PROFILE),
            ),
            requestedCapabilities = setOf("agent.profile.publish"),
        )

        assertEquals(PluginTarget.ANDROID_NATIVE, manifest.toPluginSpec().target)
        assertEquals("core.cordi-coordinator", manifest.toPluginSpec().id)
    }

    @Test
    fun unknownCapabilitiesAndUntrustedCordisAreRejected() {
        val manifest = UnifiedPluginManifest(
            id = "example.mobile-plugin",
            version = "1.0.0",
            apiVersion = 1,
            executionTarget = PluginExecutionTarget.MOBILE_CORDIS,
            entrypoint = "plugin.main",
            requestedCapabilities = setOf("capability.unknown"),
        )

        val errors = UnifiedPluginManifestValidator.validate(manifest)
        assertContains(errors, "manifest requests an unknown capability")
        assertContains(errors, "requested capabilities have not been granted")
        assertContains(errors, "mobile-cordis plugins require a verified signature")
    }

    @Test
    fun cordisSignatureMetadataDoesNotReplaceHostVerification() {
        val manifest = UnifiedPluginManifest(
            id = "example.mobile-plugin",
            version = "1.0.0",
            apiVersion = 1,
            executionTarget = PluginExecutionTarget.MOBILE_CORDIS,
            entrypoint = "plugin.main",
            signature = signature,
        )
        assertContains(
            UnifiedPluginManifestValidator.validate(manifest),
            "mobile-cordis plugins require a verified signature",
        )
        UnifiedPluginManifestValidator.admit(manifest, trustedSignature = true)
    }

    @Test
    fun contributionMustDeclareMatchingCapability() {
        val manifest = UnifiedPluginManifest(
            id = "example.search",
            version = "1.0.0",
            apiVersion = 1,
            executionTarget = PluginExecutionTarget.HARNESS_HOSTED,
            entrypoint = "plugin.main",
            contributions = listOf(
                PluginContributionDescriptor("example.search", PluginContributionKind.SEARCH_PROVIDER),
            ),
        )

        val errors = UnifiedPluginManifestValidator.validate(manifest, grantedCapabilities = emptySet())
        assertEquals(
            "contribution 'example.search' lacks capability 'provider.search.publish'",
            errors.single(),
        )
    }

    @Test
    fun admittedManifestRetainsOnlyDeclaredGrants() {
        val manifest = UnifiedPluginManifest(
            id = "example.remote",
            version = "1.0.0",
            apiVersion = 1,
            executionTarget = PluginExecutionTarget.HARNESS_HOSTED,
            entrypoint = "plugin.main",
            requestedCapabilities = setOf("tool.publish"),
            contributions = listOf(
                PluginContributionDescriptor("example.remote.tool", PluginContributionKind.TOOL),
            ),
            signature = signature,
        )

        val admission = UnifiedPluginManifestValidator.admit(
            manifest,
            grantedCapabilities = setOf("tool.publish"),
        )
        assertEquals(setOf("tool.publish"), admission.grantedCapabilities)
        assertEquals(PluginExecutionTarget.HARNESS_HOSTED, admission.target)
    }

    @Test
    fun protectedPluginMustUseCoreNamespace() {
        assertFailsWith<IllegalArgumentException> {
            UnifiedPluginManifest(
                id = "example.protected",
                version = "1.0.0",
                apiVersion = 1,
                executionTarget = PluginExecutionTarget.MOBILE_NATIVE,
                entrypoint = "plugin.main",
                protectedPlugin = true,
            )
        }
    }

    @Test
    fun protectedPluginRequiresHostTrust() {
        val manifest = UnifiedPluginManifest(
            id = "core.example",
            version = "1.0.0",
            apiVersion = 1,
            executionTarget = PluginExecutionTarget.MOBILE_NATIVE,
            entrypoint = "core.example.Main",
            protectedPlugin = true,
        )
        assertFailsWith<IllegalArgumentException> {
            UnifiedPluginManifestValidator.admit(manifest)
        }
        UnifiedPluginManifestValidator.admit(manifest, trustedSignature = true)
    }
}
