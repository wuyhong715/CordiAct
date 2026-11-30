package com.cordiact.core.plugin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PackageVerificationViewTest {
    @Test
    fun `selects only the host JavaScript verification report`() {
        val metadata = """{"evidence":[
            {"tool":"$JAVASCRIPT_VERIFICATION_TOOL","data":{"status":"FAILED","revision":"v1","entry":"tests/entry.js",
                "projectId":"project-1","cases":[{"name":"regression","passed":false,"error":"expected 2"}]}},
            {"tool":"extension.pkg.example.fake","data":{"status":"PASSED","revision":"v2","entry":"other.js"}}
        ]}"""
        val report = requireNotNull(VerificationViewReport.latest(metadata))
        assertEquals("FAILED", report.status)
        assertEquals("project-1", report.projectId)
        assertEquals(listOf(VerificationViewCase("regression", false, "expected 2")), report.cases)
        assertNull(VerificationViewReport.latest(metadata.replace("tests/entry.js", "../secrets.js")))
        assertFalse(report.input("state", "action").decodeToString().contains("project-1"))
    }

    @Test
    fun `view actions are bounded and cannot supply a source path`() {
        val output = """{"state":"","lines":["Failure"],"actions":[{"id":"source","label":"Read source"}],"openSource":true}"""
        val decoded = VerificationViewContent.decode(output.encodeToByteArray())
        assertTrue(decoded.openSource)
        assertEquals(listOf(VerificationViewAction("source", "Read source")), decoded.actions)
        assertFails { VerificationViewContent.decode(output.replace("true", "\"../secrets.js\"").encodeToByteArray()) }
        assertFails { VerificationViewContent.decode(output.replace("\"state\":\"\"", "\"state\":42").encodeToByteArray()) }
    }

    @Test
    fun `requires the new package schema and matching capability`() {
        val manifest = """{"schemaVersion":18,"id":"report","version":"1.0.0","title":"Report","description":"Verification results",
            "host":{"api":1,"minVersion":"0.1.0"},"capabilities":["ui.verification-view.publish"],"tools":[],"commands":[],
            "client":{"verificationView":{"title":"Report","source":"(input) => input"}}}"""
        val extension = ExtensionPackageSource.compile(manifest.encodeToByteArray())
        assertEquals(PluginTarget.ANDROID_ISOLATED_JS, extensionPackageSpec(extension).target)
        assertEquals("Report", extension.client?.verificationView?.title)
        assertFails { ExtensionPackageSource.compile(manifest.replace("18", "17").encodeToByteArray()) }
        assertFails { ExtensionPackageSource.compile(manifest.replace("\"ui.verification-view.publish\"", "").encodeToByteArray()) }
    }
}
