package com.cordiact.app.conversation

import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cordiact.app.deepseek.FollowLoopbackTlsFixture
import com.cordiact.core.conversation.ConversationSession
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.development.CodeReviewSource
import com.cordiact.core.development.HostTaskReviewEvidence
import com.cordiact.core.development.codeReviewHostTaskInput
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HostTaskObservationInstrumentationTest {
    @Test
    fun pinnedObservationAndReviewInputSurviveReopeningEncryptedBinding() {
        assumeTrue("requires Android 10 TLS", Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val fixture = Fixture()
        val revision = MessageDigest.getInstance("SHA-256").digest(PATCH.encodeToByteArray()).toHexString()
        val sequence = AtomicInteger()
        FollowLoopbackTlsFixture.withPeer(protocol = null, connections = 3, serve = { peer ->
            val request = sequence.getAndIncrement()
            val path = if (request < 2) "status" else "diff"
            peer.acceptRequest(path)
            val response = fixture.envelope()
            if (path == "status") {
                response.put("state", "READY").put("active", JSONObject.NULL)
                    .put("operations", JSONArray().put(JSONObject()
                        .put("id", "verification-1").put("kind", "verification").put("state", "PASSED")
                        .put("preset", "check").put("revision", revision).put("observedAfterRevision", revision)
                        .put("exitCode", 0).put("durationMs", 22).put("truncated", false)))
            } else {
                response.put("revision", revision).put("patch", PATCH)
            }
            peer.respond(response)
        }) { address, pin ->
            val client = fixture.client()
            try {
                val grant = fixture.grant(address.port, pin)
                val binding = client.bind(fixture.workspaceId, fixture.sessionId, grant.toString())
                assertEquals(address.port, binding.port)
                assertEquals(PROJECT, binding.projectId)
                assertEquals(RUN, binding.runId)
                val stored = fixture.stored()
                assertNotNull(stored)
                assertFalse(stored.orEmpty().contains(TOKEN))
                assertFalse(stored.orEmpty().contains(grant.toString()))

                val reopened = fixture.client()
                val restored = requireNotNull(reopened.get(fixture.workspaceId, fixture.sessionId))
                assertEquals(binding, restored)
                val verification = reopened.status(restored).operations.single()
                assertEquals("PASSED", verification.state)
                assertEquals(0, verification.exitCode)
                assertEquals(22L, verification.durationMs)
                assertEquals(revision, verification.observedAfterRevision)

                val diff = reopened.diff(restored)
                assertEquals(PATCH, diff.patch)
                val review = codeReviewHostTaskInput(fixture.workspaceId, diff, CodeReviewSource.DEFAULT_PATCH_BYTES)
                val evidence = requireNotNull(review.snapshot as? HostTaskReviewEvidence)
                assertEquals(PROJECT, evidence.projectId)
                assertEquals(RUN, evidence.runId)
                assertEquals(BASELINE, evidence.baseCommit)
                assertEquals(revision, evidence.patchSha256)
                assertEquals(1, evidence.fileCount)
                assertEquals(listOf(MessageRole.SYSTEM, MessageRole.USER), review.messages().map { it.role })
                assertEquals(PATCH, JSONObject(review.messages().last().content).getString("patch"))
                val metadata = review.metadata()
                assertFalse(metadata.contains(TOKEN))
                assertFalse(metadata.contains("certificateSha256"))
                assertFalse(metadata.contains("127.0.0.1"))
                assertFalse(JSONObject(metadata).getJSONObject("code_review").has("patch"))

                reopened.disconnect(fixture.workspaceId, fixture.sessionId)
                assertNull(fixture.client().get(fixture.workspaceId, fixture.sessionId))
                assertThrows(IllegalStateException::class.java) { reopened.status(restored) }
            } finally {
                client.disconnect(fixture.workspaceId, fixture.sessionId)
            }
        }
        assertEquals(3, sequence.get())
    }

    @Test
    fun wrongCertificateNeverReceivesGrantAndLeavesNoSavedBinding() {
        assumeTrue("requires Android 10 TLS", Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val fixture = Fixture()
        FollowLoopbackTlsFixture.withPeer(protocol = null, serve = { peer ->
            val firstByte = try {
                peer.inputStream.read()
            } catch (failure: SocketTimeoutException) {
                throw AssertionError("Rejected TLS connection was not closed", failure)
            } catch (_: IOException) {
                -1
            }
            assertEquals(-1, firstByte)
        }) { address, pin ->
            pin[0] = (pin[0].toInt() xor 1).toByte()
            val client = fixture.client()
            try {
                assertThrows(IllegalStateException::class.java) {
                    client.bind(fixture.workspaceId, fixture.sessionId, fixture.grant(address.port, pin).toString())
                }
                assertNull(fixture.stored())
                assertNull(client.get(fixture.workspaceId, fixture.sessionId))
            } finally {
                client.disconnect(fixture.workspaceId, fixture.sessionId)
            }
        }
    }

    private class Fixture {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        val workspaceId = "workspace-${UUID.randomUUID()}"
        val sessionId = "session-${UUID.randomUUID()}"
        private val owner = ConversationSession(sessionId, workspaceId, "Host task fixture", 1L, 1L)

        fun client() = AndroidHostTaskObservations(context, session = { owner.takeIf { session -> session.id == it } },
            workspaceActive = { it == workspaceId })

        fun stored(): String? = context.getSharedPreferences("cordiact.host-observation", Context.MODE_PRIVATE)
            .getString(JSONArray().put(workspaceId).put(sessionId).toString(), null)

        fun envelope() = JSONObject().put("version", 1).put("projectId", PROJECT).put("runId", RUN).put("baseline", BASELINE)

        fun grant(port: Int, pin: ByteArray) = envelope().put("host", "127.0.0.1").put("port", port)
            .put("certificateSha256", pin.toHexString()).put("expiresAtMillis", System.currentTimeMillis() + 120_000L)
            .put("allowDiff", true).put("token", TOKEN)
    }

    private fun SSLSocket.acceptRequest(path: String) {
        startHandshake()
        assertEquals("TLSv1.3", session.protocol)
        val lines = inputStream.bufferedReader(Charsets.US_ASCII)
        assertEquals("GET /v1/task/$path HTTP/1.1", lines.readLine())
        val headers = buildMap {
            while (true) {
                val line = checkNotNull(lines.readLine()) { "Incomplete observation request" }
                if (line.isEmpty()) break
                val name = line.substringBefore(':').lowercase(Locale.ROOT)
                val value = line.substringAfter(':').trim()
                check(put(name, value) == null) { "Repeated observation header" }
            }
        }
        assertEquals("Bearer $TOKEN", headers["authorization"])
        assertEquals("application/json", headers["accept"])
        assertEquals("identity", headers["accept-encoding"])
        assertNull(headers["cookie"])
    }

    private fun SSLSocket.respond(value: JSONObject) {
        val body = value.toString().encodeToByteArray()
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        outputStream.write(headers.encodeToByteArray())
        outputStream.write(body)
        outputStream.flush()
    }

    private companion object {
        const val PROJECT = "sample-project"
        const val RUN = "sample-run"
        val BASELINE = "a".repeat(40)
        val TOKEN = "b".repeat(64)
        const val PATCH = "diff --git a/src/Main.kt b/src/Main.kt\n--- a/src/Main.kt\n+++ b/src/Main.kt\n@@ -1 +1 @@\n-old\n+new\n"
    }
}
