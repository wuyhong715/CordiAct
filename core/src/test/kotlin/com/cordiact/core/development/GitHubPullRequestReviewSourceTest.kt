package com.cordiact.core.development

import com.cordiact.core.conversation.MessageRole
import com.google.gson.JsonParser
import java.net.Proxy
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

class GitHubPullRequestReviewSourceTest {
    @Test
    fun `parses a GitHub pull request and rejects ambiguous targets`() {
        assertEquals(target(), GitHubPullRequestTarget.parse("octo-org/project.repo#42"))
        val invalid = listOf(
            "http://github.com/octo-org/project.repo/pull/42",
            "https://github.com.example.test/octo-org/project.repo/pull/42",
            "https://login@github.com/octo-org/project.repo/pull/42",
            "https://github.com@elsewhere.test/octo-org/project.repo/pull/42",
            "https://github.com:444/octo-org/project.repo/pull/42",
            "https://github.com./octo-org/project.repo/pull/42",
            "https://github.com/octo-org/project.repo/pull/42?redirect=https://elsewhere.test",
            "https://github.com/octo-org/project.repo/pull/42#discussion",
            "https://github.com/octo-org/project.repo/pull/42/files",
            "https://github.com/octo-org%2fother/project.repo/pull/42",
            "https://github.com/octo-org/project.repo/pull/%34%32",
            "https://github.com/octo-org/project.repo/issues/42",
            "octo-org/../project.repo#42",
            "octo-org/project.repo#0",
            "octo-org/project.repo#042",
            "octo-org/project.repo#2147483648",
            "octo-org/project.repo#42 octo-org/project.repo#43",
        )
        for (input in invalid) assertFailsWith<IllegalArgumentException>(input) { GitHubPullRequestTarget.parse(input) }
    }

    @Test
    fun `requests a pinned comparison anonymously and sends verified GitHub evidence`() = withFixture { fixture ->
        fixture.server.enqueue(metadata().newBuilder().addHeader("Set-Cookie", "test=discard; Path=/").build())
        fixture.server.enqueue(diff())
        fixture.server.enqueue(metadata())

        val review = fixture.read()

        fixture.assertPaths("/repos/$REPOSITORY/pulls/$NUMBER", "/repos/$REPOSITORY/compare/$BASE...$HEAD",
            "/repos/$REPOSITORY/pulls/$NUMBER")
        assertEquals("workspace", review.workspaceId)
        assertNull(review.projectId)
        assertEquals(listOf(MessageRole.SYSTEM, MessageRole.USER), review.messages().map { it.role })
        val receipt = JsonParser.parseString(review.metadata()).asJsonObject.getAsJsonObject("code_review")
        val evidence = JsonParser.parseString(review.messages().last().content).asJsonObject
        assertEquals(PATCH, evidence.get("patch").asString)
        assertFalse(receipt.has("patch"))
        val digest = MessageDigest.getInstance("SHA-256").digest(PATCH.encodeToByteArray()).toHexString()
        assertEquals(digest, review.revision)
        for (attribution in listOf(receipt, evidence)) {
            assertEquals("github_pull_request", attribution.get("source").asString)
            assertEquals(REPOSITORY, attribution.get("repository").asString)
            assertEquals(NUMBER, attribution.get("pull_request").asInt)
            assertEquals(BASE, attribution.get("base_commit").asString)
            assertEquals(HEAD, attribution.get("head_commit").asString)
            assertEquals(digest, attribution.get("revision").asString)
        }
    }

    @Test
    fun `includes the public fork owner in the pinned comparison`() = withFixture { fixture ->
        fixture.server.enqueue(metadata(headRepository = "fork-owner/project.repo"))
        fixture.server.enqueue(diff())
        fixture.server.enqueue(metadata(headRepository = "fork-owner/project.repo"))

        fixture.read()

        assertEquals("octo-org:$BASE...fork-owner:$HEAD", fixture.requests[1].url.pathSegments.last())
        assertEquals(3, fixture.server.requestCount)
    }

    @Test
    fun `refuses a comparison when either pinned commit changes during download`() {
        for (changed in listOf(metadata(base = OTHER), metadata(head = OTHER))) withFixture { fixture ->
            fixture.server.enqueue(metadata())
            fixture.server.enqueue(diff())
            fixture.server.enqueue(changed)
            assertFailsWith<IllegalStateException> { fixture.read() }
            assertEquals(3, fixture.server.requestCount)
        }
    }

    @Test
    fun `refuses private or different repositories before requesting comparison`() {
        for (invalid in listOf(metadata(basePrivate = true), metadata(headPrivate = true),
            metadata(baseRepository = "other/project.repo"), metadata(number = NUMBER + 1))) withFixture { fixture ->
            fixture.server.enqueue(invalid)
            assertFailsWith<IllegalStateException> { fixture.read() }
            assertEquals(1, fixture.server.requestCount)
        }
    }

    @Test
    fun `refuses incomplete and oversized comparisons without returning a partial patch`() {
        val partialResponses = listOf(
            diff().newBuilder().code(206).addHeader("Content-Range", "bytes 0-49/100").build(),
            diff().newBuilder().setHeader("Content-Range", "bytes 0-49/100").build(),
            diff().newBuilder().setHeader("Content-Type", "text/html").build(),
            diff().newBuilder().setHeader("Content-Length", (PATCH.length + 30).toString())
                .setHeader("Connection", "close").build(),
            diff(PATCH.substringBefore("+new fixture value")),
        )
        for (incomplete in partialResponses) withFixture { fixture ->
            fixture.server.enqueue(metadata())
            fixture.server.enqueue(incomplete)
            fixture.server.enqueue(metadata())
            assertFails { fixture.read() }
        }
        withFixture { fixture ->
            fixture.server.enqueue(metadata())
            fixture.server.enqueue(diff())
            fixture.server.enqueue(metadata())
            assertFailsWith<IllegalArgumentException> { fixture.read(maxBytes = PATCH.encodeToByteArray().size - 1) }
        }
        withFixture { fixture ->
            fixture.server.enqueue(metadata(changedFiles = 2))
            fixture.server.enqueue(diff())
            fixture.server.enqueue(metadata(changedFiles = 2))
            assertFailsWith<IllegalArgumentException> { fixture.read() }
        }
    }

    @Test
    fun `refuses a syntactically complete file patch missing changed lines`() {
        val expectedTotals = listOf(metadata(additions = 2), metadata(deletions = 2))
        for (expected in expectedTotals) withFixture { fixture ->
            fixture.server.enqueue(expected)
            fixture.server.enqueue(diff())
            fixture.server.enqueue(expected)

            assertFailsWith<IllegalArgumentException> { fixture.read() }
            assertEquals(3, fixture.server.requestCount)
        }
    }

    private class Fixture(val server: MockWebServer) {
        val requests = mutableListOf<Request>()
        private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(3, TimeUnit.SECONDS).build()
        private val source = GitHubPullRequestReviewSource(Call.Factory { request ->
            requests += request
            client.newCall(request.newBuilder().url(server.url(request.url.encodedPath)).build())
        })

        fun read(maxBytes: Int = CodeReviewSource.DEFAULT_PATCH_BYTES): CodeReviewInput = source.read("workspace", target(), maxBytes)

        fun assertPaths(vararg expected: String) {
            assertEquals(expected.toList(), requests.map { it.url.encodedPath })
            assertEquals(expected.size, server.requestCount)
            for ((index, sent) in requests.withIndex()) {
                val received = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("https", sent.url.scheme)
                assertEquals("api.github.com", sent.url.host)
                assertNull(sent.url.query)
                assertEquals(expected[index], received.target)
                assertEquals("GET", received.method)
                assertEquals(0L, received.bodySize)
                for (header in listOf("Authorization", "Proxy-Authorization", "Cookie", "Referer", "Range")) {
                    assertNull(sent.header(header), header)
                    assertNull(received.headers[header], header)
                }
            }
        }
    }

    private fun withFixture(body: (Fixture) -> Unit) {
        MockWebServer().use { server ->
            server.start()
            body(Fixture(server))
        }
    }

    private companion object {
        const val REPOSITORY = "octo-org/project.repo"
        const val NUMBER = 42
        val BASE = "a".repeat(40)
        val HEAD = "b".repeat(40)
        val OTHER = "c".repeat(40)
        val PATCH = """
            diff --git a/example.txt b/example.txt
            index 0011223..4455667 100644
            --- a/example.txt
            +++ b/example.txt
            @@ -1 +1 @@
            -old fixture value
            +new fixture value
        """.trimIndent() + "\n"

        fun target(): GitHubPullRequestTarget = GitHubPullRequestTarget.parse("https://github.com/$REPOSITORY/pull/$NUMBER")

        fun metadata(
            base: String = BASE,
            head: String = HEAD,
            number: Int = NUMBER,
            changedFiles: Int = 1,
            additions: Int = 1,
            deletions: Int = 1,
            baseRepository: String = REPOSITORY,
            headRepository: String = REPOSITORY,
            basePrivate: Boolean = false,
            headPrivate: Boolean = false,
        ): MockResponse = MockResponse.Builder().setHeader("Content-Type", "application/json; charset=utf-8").body("""
            {"number":$number,"changed_files":$changedFiles,"additions":$additions,"deletions":$deletions,
             "base":{"sha":"$base","repo":{"full_name":"$baseRepository","private":$basePrivate}},
             "head":{"sha":"$head","repo":{"full_name":"$headRepository","private":$headPrivate}}}
        """.trimIndent()).build()

        fun diff(patch: String = PATCH): MockResponse = MockResponse.Builder()
            .setHeader("Content-Type", "application/vnd.github.diff; charset=utf-8").body(patch).build()
    }
}
