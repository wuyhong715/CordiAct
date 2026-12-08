package com.cordiact.core.plugin

import com.cordiact.core.mcp.McpServerConfig
import com.cordiact.core.mcp.McpServerConfigCodec
import com.cordiact.core.mcp.mcpPluginSpec
import com.cordiact.core.mission.cordiCoordinatorPluginSpec
import com.cordiact.core.tool.toolManagerPluginSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PluginManifestAdaptersTest {
    @Test
    fun bundledNativeProjectionPreservesHostOwnedCapabilitiesAndDependencies() {
        for (spec in listOf(cordiCoordinatorPluginSpec(), toolManagerPluginSpec())) {
            val manifest = spec.toUnifiedPluginManifest()

            assertEquals(PluginSource.BUNDLED, manifest.provenance.source)
            assertEquals(PluginExecutionTarget.MOBILE_NATIVE, manifest.executionTarget)
            assertEquals(spec.requestedCapabilities, manifest.requestedCapabilities)
            assertEquals(spec.dependencies, manifest.dependencies)
            assertEquals(spec, manifest.toPluginSpec())
        }
    }

    @Test
    fun packageProjectionKeepsDigestAndSeparatesIsolatedScriptTarget() {
        val packageManifest = ExtensionPackageManifest(
            schemaVersion = 20,
            id = "review-kit",
            version = "1.2.0",
            title = "Review kit",
            description = "Bounded review helpers",
            hostApi = EXTENSION_PACKAGE_HOST_API,
            minHostVersion = EXTENSION_PACKAGE_HOST_VERSION,
            capabilities = setOf(
                ExtensionPackageCapability.TOOL_PUBLISH,
                ExtensionPackageCapability.TOOL_SCRIPT_EXECUTE,
                ExtensionPackageCapability.UI_COMPONENTS_PUBLISH,
                ExtensionPackageCapability.UI_COMPONENT_SCRIPT_EXECUTE,
            ),
            tools = listOf(ExtensionPackageTool("check", "Check text", "", script = "x => x")),
            commands = emptyList(),
            sha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            sizeBytes = 128,
            client = ExtensionPackageClient(
                components = listOf(
                    ExtensionPackageComponent(
                        id = "review", slot = ExtensionPackageComponentSlot.SESSION_TOOLBAR,
                        label = "Review", nodes = emptyList(), script = "() => ({})",
                    ),
                ),
            ),
        )

        val manifest = packageManifest.toUnifiedPluginManifest()

        assertEquals(PluginExecutionTarget.MOBILE_ISOLATED_SCRIPT, manifest.executionTarget)
        assertEquals(packageManifest.sha256, manifest.provenance.artifactDigest)
        assertEquals(20, manifest.packageSchemaVersion)
        assertTrue(manifest.contributions.any { it.kind == PluginContributionKind.TOOL })
        assertTrue(manifest.contributions.any { it.kind == PluginContributionKind.UI_COMPONENT })
        assertTrue(UnifiedPluginManifestValidator.validate(manifest,
            grantedCapabilities = manifest.requestedCapabilities).isEmpty())
    }

    @Test
    fun mcpProjectionReusesLegacyIdentityWithoutExposingConnectionConfig() {
        val config = McpServerConfig("9_Docs--", "https://private.example.test/mcp",
            headers = mapOf("X-Legacy" to "private-value"))
        val spec = mcpPluginSpec(config)
        val manifest = spec.toUnifiedPluginManifest()

        assertEquals("core.mcp.9_docs--", manifest.id)
        assertEquals(PluginExecutionTarget.REMOTE_MCP, manifest.executionTarget)
        assertEquals(PluginTarget.ANDROID_NATIVE, manifest.toPluginSpec().target)
        assertEquals(PluginSource.MCP, manifest.provenance.source)
        assertEquals(PluginContributionKind.MCP_CONNECTION, manifest.contributions.single().kind)
        assertEquals(config, McpServerConfigCodec.decode(spec.config))
        assertEquals(config.toUnifiedPluginManifest(), manifest)
        assertFalse(manifest.toString().contains("private"))
        assertTrue(manifest.toPluginSpec().config.isEmpty())
    }

    @Test
    fun legacyTargetProjectionDoesNotAdvertiseGeneralCordisForBoundedScripts() {
        val spec = PluginSpec("example.script", "1.0.0", PluginTarget.ANDROID_ISOLATED_JS)
        val manifest = spec.toUnifiedPluginManifest(source = PluginSource.LOCAL, artifactDigest = "a".repeat(64))

        assertEquals(PluginExecutionTarget.MOBILE_ISOLATED_SCRIPT, manifest.executionTarget)
        assertEquals(PluginSource.LOCAL, manifest.provenance.source)
    }

    @Test
    fun installedPackageProjectsVerifiedSourceAttributionAndExactArtifactDigest() {
        val artifact = ExtensionPackageArtifact.decode("""
            {
              "schemaVersion": 1, "id": "review-kit", "version": "1.0.0",
              "title": "Review", "description": "Review helpers",
              "host": {"api": 1, "minVersion": "0.1.0"},
              "capabilities": ["tool.publish"],
              "tools": [{"name": "check", "description": "Check", "kind": "static_text", "text": "ready"}],
              "commands": []
            }
        """.trimIndent().encodeToByteArray())
        val receipt = ExtensionPackageSourceReceipt("team--tools", "team-tools", "key-1", 1, 2)
        val record = ExtensionPackageRecord("workspace", artifact, "generation-1", 10, sourceReceipt = receipt)

        val manifest = record.toUnifiedPluginManifest()

        assertEquals(PluginExecutionTarget.MOBILE_NATIVE, manifest.executionTarget)
        assertEquals(PluginSource.SIGNED_CATALOG, manifest.provenance.source)
        assertEquals(receipt.sourceId, manifest.provenance.sourceId)
        assertEquals(receipt.publisherId, manifest.provenance.publisher)
        assertEquals(artifact.manifest.sha256, manifest.provenance.artifactDigest)
        assertEquals(null, manifest.signature)
    }
}
