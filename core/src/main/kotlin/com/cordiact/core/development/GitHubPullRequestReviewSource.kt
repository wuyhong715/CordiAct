package com.cordiact.core.development

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.Authenticator
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

data class GitHubPullRequestTarget(val owner: String, val repository: String, val number: Int) {
    init {
        require(gitHubOwner.matches(owner) && gitHubRepository.matches(repository) && repository !in setOf(".", "..") && number > 0) {
            "Choose a valid GitHub owner, repository and pull request number"
        }
    }

    companion object {
        private val url = Regex("https://github\\.com/([^/]+)/([^/]+)/pull/([1-9][0-9]{0,9})/?")
        private val shorthand = Regex("([^/]+)/([^/#]+)#([1-9][0-9]{0,9})")

        fun parse(input: String): GitHubPullRequestTarget {
            val value = input.trim()
            val match = url.matchEntire(value) ?: shorthand.matchEntire(value)
                ?: throw IllegalArgumentException("Enter an https://github.com pull request URL or owner/repository#number")
            val (owner, repository, number) = match.destructured
            return GitHubPullRequestTarget(owner, repository, requireNotNull(number.toIntOrNull()) {
                "Pull request number is out of range"
            })
        }
    }
}

fun interface PullRequestReviewSource {
    fun read(workspaceId: String, target: GitHubPullRequestTarget, maxBytes: Int): CodeReviewInput
}

/** Fetches public GitHub PR evidence for an explicit local review command. */
class GitHubPullRequestReviewSource internal constructor(private val calls: Call.Factory) : PullRequestReviewSource {
    constructor() : this(anonymousClient)

    override fun read(workspaceId: String, target: GitHubPullRequestTarget, maxBytes: Int): CodeReviewInput {
        require(maxBytes in 1..CodeReviewSource.MAX_PATCH_BYTES)
        val metadataUrl = repositoryUrl(target).addPathSegment("pulls").addPathSegment(target.number.toString()).build()
        val before = readPullRequest(target, metadataUrl)
        val revisions = if (before.base.repository.equals(before.head.repository, ignoreCase = true)) {
            "${before.base.commit}...${before.head.commit}"
        } else {
            "${before.base.owner}:${before.base.commit}...${before.head.owner}:${before.head.commit}"
        }
        val compare = repositoryUrl(target).addPathSegment("compare").addPathSegment(revisions).build()
        val patch = read(compare, DIFF, maxBytes, "diff")
        check(readPullRequest(target, metadataUrl) == before) { "The GitHub pull request changed during capture. Review it again." }
        return codeReviewPullRequestInput(workspaceId, before.base.repository, target.number, before.base.commit,
            before.head.commit, patch, maxBytes, before.changedFiles, before.additions, before.deletions)
    }

    private fun repositoryUrl(target: GitHubPullRequestTarget): HttpUrl.Builder = HttpUrl.Builder()
        .scheme("https").host("api.github.com")
        .addPathSegment("repos").addPathSegment(target.owner).addPathSegment(target.repository)

    private data class Revision(val repository: String, val commit: String) {
        val owner: String get() = repository.substringBefore('/')
    }

    private data class PullRequestRevision(
        val base: Revision, val head: Revision, val changedFiles: Int, val additions: Int, val deletions: Int,
    )

    private fun readPullRequest(target: GitHubPullRequestTarget, url: HttpUrl): PullRequestRevision {
        val bytes = read(url, JSON, MAX_METADATA_BYTES, "metadata")
        val document = try {
            JsonParser.parseString(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()).asJsonObject
        } catch (_: Exception) {
            error("GitHub returned invalid pull request metadata")
        }
        check(document.integer("number") == target.number) { "GitHub returned a different pull request" }
        val base = document.revision("base")
        val head = document.revision("head")
        check(base.repository.equals("${target.owner}/${target.repository}", ignoreCase = true)) {
            "GitHub returned a different pull request repository"
        }
        val changedFiles = document.integer("changed_files") ?: error("GitHub omitted the pull request's changed-file count")
        check(changedFiles in 1..MAX_CHANGED_FILES) { "GitHub pull request needs 1 to $MAX_CHANGED_FILES changed files for review" }
        val additions = document.changeCount("additions")
        val deletions = document.changeCount("deletions")
        return PullRequestRevision(base, head, changedFiles, additions, deletions)
    }

    private fun JsonObject.revision(name: String): Revision {
        val revision = child(name) ?: error("GitHub omitted the pull request $name revision")
        val commit = revision.string("sha")?.takeIf(gitCommit::matches)
            ?: error("GitHub returned an invalid pull request $name commit")
        val repository = revision.child("repo") ?: error("The pull request $name repository is unavailable")
        val parts = repository.string("full_name").orEmpty().split('/')
        check(parts.size == 2 && gitHubOwner.matches(parts[0]) && gitHubRepository.matches(parts[1]) && parts[1] !in setOf(".", "..")) {
            "GitHub returned an invalid pull request repository identity"
        }
        val privacy = repository.get("private")
        check(privacy != null && privacy.isJsonPrimitive && privacy.asJsonPrimitive.isBoolean && !privacy.asBoolean) {
            "Only public GitHub pull request repositories can be reviewed"
        }
        return Revision(parts.joinToString("/"), commit.lowercase())
    }

    private fun JsonObject.child(name: String): JsonObject? = get(name)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun JsonObject.string(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    private fun JsonObject.integer(name: String): Int? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toIntOrNull()
    private fun JsonObject.changeCount(name: String): Int =
        integer(name)?.takeIf { it >= 0 } ?: error("GitHub returned an invalid pull request $name count")

    private fun read(url: HttpUrl, accept: String, limit: Int, kind: String): ByteArray {
        fun checkInterrupted() {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("GitHub review capture was cancelled")
        }
        checkInterrupted()
        val request = Request.Builder().url(url).get()
            .cacheControl(CacheControl.Builder().noCache().noStore().build())
            .header("Accept", accept)
            .header("Accept-Encoding", "identity")
            .header("User-Agent", "CordiAct-Review/1")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .build()
        val call = calls.newCall(request)
        try {
            val response = call.execute()
            try {
                checkInterrupted()
                check(response.code == 200) { responseFailure(response.code) }
                check(response.headers.values("Content-Range").isEmpty()) { "GitHub returned a partial $kind response" }
                val encodings = response.headers.values("Content-Encoding")
                check(encodings.isEmpty() || encodings.singleOrNull()?.equals("identity", ignoreCase = true) == true) {
                    "GitHub returned unsupported $kind encoding"
                }
                val body = response.body
                val mediaHeaders = response.headers.values("Content-Type")
                check(mediaHeaders.size <= 1) { "GitHub returned an ambiguous $kind media type" }
                val media = mediaHeaders.singleOrNull()?.substringBefore(';')?.trim()?.lowercase()
                    ?: body.contentType()?.toString()?.substringBefore(';')?.trim()?.lowercase()
                check(if (accept == JSON) media == JSON || media == "application/json" else media == DIFF) {
                    "GitHub returned an unsupported $kind response"
                }
                val expected = body.contentLength()
                val lengths = response.headers.values("Content-Length")
                val transfer = response.headers.values("Transfer-Encoding")
                check(lengths.isEmpty() || (transfer.isEmpty() && lengths.singleOrNull()?.toLongOrNull() == expected && expected >= 0)) {
                    "GitHub returned an ambiguous $kind length"
                }
                check(transfer.isEmpty() || transfer.singleOrNull()?.equals("chunked", ignoreCase = true) == true) {
                    "GitHub returned unsupported $kind transfer encoding"
                }
                require(expected <= limit) { "GitHub $kind exceeds the review limit of $limit bytes" }
                val bounded = ByteArray(limit + 1)
                val input = body.byteStream()
                var size = 0
                while (size < bounded.size) {
                    checkInterrupted()
                    val count = input.read(bounded, size, bounded.size - size)
                    if (count < 0) break
                    check(count > 0) { "GitHub returned an invalid $kind response" }
                    size += count
                }
                checkInterrupted()
                require(size <= limit) { "GitHub $kind exceeds the review limit of $limit bytes" }
                check(size > 0 && (expected < 0 || expected == size.toLong())) { "GitHub returned an incomplete $kind response" }
                return bounded.copyOf(size)
            } finally {
                call.cancel()
                response.close()
            }
        } catch (_: IOException) {
            error("Could not read GitHub pull request $kind")
        } finally {
            call.cancel()
        }
    }

    private fun responseFailure(status: Int): String = when (status) {
        403, 429 -> "GitHub limited or denied the public review request (HTTP $status)"
        404 -> "The GitHub pull request or pinned commits are unavailable (HTTP 404)"
        in 300..399 -> "GitHub redirected the review request (HTTP $status)"
        else -> "GitHub could not provide the review snapshot (HTTP $status)"
    }

    private companion object {
        const val JSON = "application/vnd.github+json"
        const val DIFF = "application/vnd.github.diff"
        const val MAX_METADATA_BYTES = 256 * 1024
        const val MAX_CHANGED_FILES = 300
        val anonymousClient: Call.Factory by lazy {
            OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .cookieJar(CookieJar.NO_COOKIES)
                .authenticator(Authenticator.NONE)
                .proxyAuthenticator(Authenticator.NONE)
                .cache(null)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .callTimeout(15, TimeUnit.SECONDS)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .build()
        }
    }
}

private val gitHubOwner = Regex("[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}")
private val gitHubRepository = Regex("[A-Za-z0-9_.-]{1,100}")
private val gitCommit = Regex("[0-9A-Fa-f]{40}")
