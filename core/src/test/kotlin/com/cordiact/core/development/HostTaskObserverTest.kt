package com.cordiact.core.development

import com.google.gson.JsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Protocol
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostTaskObserverTest {
    @Test
    fun validatesGrantWithoutDisclosingTheToken() {
        val valid = grantJson()
        val grant = HostTaskObservationGrant.parse(valid.toString())
        assertEquals("127.0.0.1", grant.host)
        assertEquals(8443, grant.port)
        assertEquals("example", grant.projectId)
        assertEquals("task-1", grant.runId)
        assertEquals(BASELINE, grant.baseline)
        assertTrue(grant.allowDiff)
        assertFalse(TOKEN in grant.toString())
        val wrapper = JsonObject().apply { addProperty("grantId", "d".repeat(32)); add("grant", valid) }
        assertEquals(grant.baseline, HostTaskObservationGrant.parse(wrapper.toString()).baseline)
        val nestedDuplicate = wrapper.toString().replace("\"host\":", "\"host\":\"localhost\",\"host\":")
        assertFailsWith<IllegalArgumentException> { HostTaskObservationGrant.parse(nestedDuplicate) }
        wrapper.addProperty("grantId", "not-hex")
        assertFailsWith<IllegalArgumentException> { HostTaskObservationGrant.parse(wrapper.toString()) }

        for ((key, replacement) in listOf(
            "host" to "https://localhost/path", "host" to "127.1",
            "certificateSha256" to "x".repeat(64), "baseline" to "abc",
            "projectId" to "../task", "token" to "short", "port" to "8443",
            "allowDiff" to "false", "expiresAtMillis" to "0",
        )) {
            val malformed = valid.deepCopy().apply { addProperty(key, replacement) }
            val rejected = assertFailsWith<IllegalArgumentException> { HostTaskObservationGrant.parse(malformed.toString()) }
            assertFalse(TOKEN in rejected.toString())
        }
        for (malformed in listOf(
            valid.toString().replace("8443", "65536"),
            valid.toString().replace("8443", "8443.2"),
            valid.toString().dropLast(1) + ",\"host\":\"localhost\"}",
            "/* comment */" + valid.toString(),
            valid.toString() + valid.toString(),
        )) {
            assertFailsWith<IllegalArgumentException> { HostTaskObservationGrant.parse(malformed) }
        }
    }

    @Test
    fun readsPinnedStatusAndUtf8DiffOverTheFixedRoutes() = withServer { server, pin ->
        val observer = HostTaskObserver { NOW }
        val grant = grant(server, pin)
        server.enqueue(response(status()).newBuilder().addHeader("Set-Cookie", "unexpected=1; Path=/").build())
        val receipt = observer.status(grant)
        assertEquals("example", receipt.projectId)
        assertEquals("task-1", receipt.runId)
        assertEquals(BASELINE, receipt.baseline)
        assertEquals("READY", receipt.state)
        val patchOperation = receipt.operations.first()
        assertEquals("APPLIED", patchOperation.state)
        assertEquals("src/evidence.txt", patchOperation.files.single().path)
        assertTrue(patchOperation.files.single().checkpointed)
        assertEquals(0, receipt.operations.last().exitCode)
        assertEquals(38L, receipt.operations.last().durationMs)
        assertNull(receipt.active)

        val patch = "diff --git a/a.txt b/a.txt\n@@ -1 +1 @@\r\n-旧\n+新\n"
        server.enqueue(response(diff(patch)))
        val exported = observer.diff(grant)
        assertEquals(patch, exported.patch)
        assertEquals(sha256(patch.encodeToByteArray()), exported.revision)

        for (path in listOf("/v1/task/status", "/v1/task/diff")) {
            val request = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("GET", request.method)
            assertEquals(path, request.target)
            assertEquals("Bearer " + TOKEN, request.headers["Authorization"])
            assertNull(request.headers["Cookie"])
            assertEquals("HTTP/1.1", request.requestLine.substringAfterLast(' '))
        }
    }

    @Test
    fun pinMismatchAndExpiredCertificateSendNoAuthorization() {
        withServer { server, _ ->
            server.enqueue(response(status()))
            val failure = assertFailsWith<IllegalStateException> { HostTaskObserver { NOW }.status(grant(server, "d".repeat(64))) }
            assertFalse(TOKEN in failure.toString())
            assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        }
        val expired = HeldCertificate.Builder().commonName("expired.example")
            .validityInterval(1_000L, 2_000L).build()
        withServer(expired) { server, pin ->
            server.enqueue(response(status()))
            assertFailsWith<IllegalStateException> { HostTaskObserver { NOW }.status(grant(server, pin)) }
            assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun deniesRedirectsAndRetriesWithoutForwardingAuthorization() = withServer { server, pin ->
        val observer = HostTaskObserver { NOW }
        val grant = grant(server, pin)
        server.enqueue(MockResponse.Builder().code(302).setHeader("Location", server.url("/redirected").toString()).build())
        server.enqueue(MockResponse.Builder().code(503).setHeader("Retry-After", "0").build())

        assertFailsWith<IllegalArgumentException> { observer.status(grant) }
        assertEquals("/v1/task/status", assertNotNull(server.takeRequest(1, TimeUnit.SECONDS)).target)
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))

        val unavailable = runCatching { observer.status(grant) }.exceptionOrNull()
        assertNotNull(unavailable)
        assertFalse(TOKEN in unavailable.toString())
        assertEquals("/v1/task/status", assertNotNull(server.takeRequest(1, TimeUnit.SECONDS)).target)
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun rejectsScopeAndDiffDigestIndependently() = withServer { server, pin ->
        val observer = HostTaskObserver { NOW }
        val grant = grant(server, pin)
        for ((key, changed) in listOf("projectId" to "another", "runId" to "another", "baseline" to "4".repeat(40))) {
            server.enqueue(response(status().apply { addProperty(key, changed) }))
            assertFailsWith<IllegalArgumentException> { observer.status(grant) }
        }
        server.enqueue(response(diff("one").apply { addProperty("patch", "two") }))
        assertFailsWith<IllegalArgumentException> { observer.diff(grant) }
        server.enqueue(response(diff("two").apply { addProperty("runId", "different") }))
        assertFailsWith<IllegalArgumentException> { observer.diff(grant) }
        server.enqueue(response(diff("")))
        assertEquals("", observer.diff(grant).patch)
    }

    @Test
    fun rejectsUnauthorizedAndExpiredReadsBeforeMakingARequest() = withServer { server, pin ->
        val observer = HostTaskObserver { NOW }
        assertFailsWith<IllegalArgumentException> { observer.diff(grant(server, pin, allowDiff = false)) }
        assertFailsWith<IllegalArgumentException> { observer.status(grant(server, pin, expires = NOW)) }
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun boundsReceiptsAndDiffBytesBeforeReturningEvidence() = withServer { server, pin ->
        val observer = HostTaskObserver { NOW }
        val grant = grant(server, pin)
        server.enqueue(response(status().apply {
            add("operations", com.google.gson.JsonArray().apply { repeat(51) { add(JsonObject()) } })
        }))
        assertFailsWith<IllegalArgumentException> { observer.status(grant) }
        server.enqueue(response(status().apply { addProperty("oversize", "x".repeat(512 * 1024)) }))
        assertFailsWith<IllegalArgumentException> { observer.status(grant) }
        server.enqueue(response(diff("x".repeat(HostTaskObserver.MAX_DIFF_BYTES + 1))))
        assertFailsWith<IllegalArgumentException> { observer.diff(grant) }
    }

    private fun withServer(
        certificate: HeldCertificate = HeldCertificate.Builder().commonName("operator.example").build(),
        block: (MockWebServer, String) -> Unit,
    ) {
        val keys = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        MockWebServer().use { server ->
            server.protocols = listOf(Protocol.HTTP_1_1)
            server.useHttps(keys.sslSocketFactory())
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            block(server, sha256(certificate.certificate.encoded))
        }
    }

    private fun grant(server: MockWebServer, pin: String, allowDiff: Boolean = true, expires: Long = NOW + 10_000L) =
        HostTaskObservationGrant.parse(grantJson().apply {
            addProperty("port", server.port)
            addProperty("certificateSha256", pin)
            addProperty("allowDiff", allowDiff)
            addProperty("expiresAtMillis", expires)
        }.toString())

    private fun grantJson() = envelope().apply {
        addProperty("host", "127.0.0.1")
        addProperty("port", 8443)
        addProperty("certificateSha256", "c".repeat(64))
        addProperty("expiresAtMillis", NOW + 10_000L)
        addProperty("allowDiff", true)
        addProperty("token", TOKEN)
    }

    private fun envelope() = JsonObject().apply {
        addProperty("version", 1)
        addProperty("projectId", "example")
        addProperty("runId", "task-1")
        addProperty("baseline", BASELINE)
    }

    private fun status() = envelope().apply {
        addProperty("state", "READY")
        add("active", com.google.gson.JsonNull.INSTANCE)
        add("operations", com.google.gson.JsonArray().apply {
            add(JsonObject().apply {
                addProperty("id", "edit-1")
                addProperty("kind", "patch")
                addProperty("state", "APPLIED")
                addProperty("revision", "f".repeat(64))
                add("files", com.google.gson.JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("path", "src/evidence.txt")
                        addProperty("beforeSha256", "a".repeat(64))
                        addProperty("afterSha256", "b".repeat(64))
                        addProperty("state", "APPLIED")
                        addProperty("checkpointed", true)
                    })
                })
            })
            add(JsonObject().apply {
                addProperty("id", "verify-1")
                addProperty("kind", "verification")
                addProperty("state", "PASSED")
                addProperty("preset", "tests")
                addProperty("exitCode", 0)
                addProperty("durationMs", 38)
                addProperty("truncated", false)
            })
        })
    }

    private fun diff(patch: String) = envelope().apply {
        addProperty("revision", sha256(patch.encodeToByteArray()))
        addProperty("patch", patch)
    }

    private fun response(data: JsonObject) = MockResponse.Builder().setHeader("Content-Type", "application/json")
        .body(data.toString()).build()

    private companion object {
        const val NOW = 1_000_000L
        val TOKEN = "a".repeat(64)
        val BASELINE = "b".repeat(40)
        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    }
}
