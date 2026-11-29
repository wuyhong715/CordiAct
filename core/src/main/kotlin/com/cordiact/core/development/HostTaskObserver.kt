package com.cordiact.core.development

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.TlsVersion
import java.io.IOException
import java.io.StringReader
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** The caller gets this descriptor through the host operator's authenticated handoff. */
class HostTaskObservationGrant private constructor(
    val host: String,
    val port: Int,
    val certificateSha256: String,
    val projectId: String,
    val runId: String,
    val baseline: String,
    val expiresAtMillis: Long,
    val allowDiff: Boolean,
    private val token: String,
) {
    internal fun authorize(request: Request.Builder): Request.Builder = request.header("Authorization", "Bearer " + token)

    companion object {
        fun parse(text: String): HostTaskObservationGrant {
            require(text.length in 1..4096) { INVALID_GRANT }
            try {
                val root = readObject(text)
                val data = if (root.keySet() == WRAPPER_FIELDS) {
                    root.text("grantId", GRANT_ID)
                    root.getAsJsonObject("grant")
                } else root
                require(data.keySet() == GRANT_FIELDS && data.number("version") == 1L)
                val host = canonicalHost(data.text("host"))
                val port = data.number("port").also { require(it in 1L..65535L) }.toInt()
                val expires = data.number("expiresAtMillis").also { require(it > 0L) }
                return HostTaskObservationGrant(host, port, data.text("certificateSha256", SHA256), data.text("projectId", ID),
                    data.text("runId", ID), data.text("baseline", COMMIT), expires, data.flag("allowDiff"), data.text("token", SHA256))
            } catch (_: Exception) {
                throw IllegalArgumentException(INVALID_GRANT)
            }
        }

        private val WRAPPER_FIELDS = setOf("grantId", "grant")
        private val GRANT_ID = Regex("[a-f0-9]{32}")
        private val GRANT_FIELDS = setOf("version", "host", "port", "certificateSha256", "projectId", "runId",
            "baseline", "expiresAtMillis", "allowDiff", "token")
        private val DNS_LABEL = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
        private val IPV6 = Regex("[0-9A-Fa-f:.]+")
        private val IPV4_PART = Regex("0|[1-9][0-9]{0,2}")

        private fun canonicalHost(value: String): String {
            val literal = if (value.startsWith('[') && value.endsWith(']')) value.substring(1, value.lastIndex) else value
            require(literal.length in 1..253)
            if (':' in literal) {
                require(IPV6.matches(literal))
            } else {
                require(value == literal)
                val labels = literal.split('.')
                require(labels.all(DNS_LABEL::matches))
                if (labels.all { label -> label.all(Char::isDigit) }) {
                    require(labels.size == 4 && labels.all { IPV4_PART.matches(it) && it.toInt() <= 255 })
                }
            }
            return HttpUrl.Builder().scheme("https").host(literal).build().host
        }
    }
}

data class HostTaskActiveOperation(val kind: String, val operationId: String?)
data class HostTaskFileReceipt(val path: String, val beforeSha256: String?, val afterSha256: String?, val state: String, val checkpointed: Boolean)
data class HostTaskOperation(
    val id: String, val kind: String, val state: String, val revision: String?,
    val files: List<HostTaskFileReceipt>, val preset: String?, val exitCode: Int?, val signal: String?,
    val durationMs: Long?, val truncated: Boolean?, val observedAfterRevision: String?, val requiresReconciliation: Boolean,
)
data class HostTaskStatus(
    val projectId: String, val runId: String, val baseline: String, val state: String,
    val active: HostTaskActiveOperation?, val operations: List<HostTaskOperation>,
)
data class HostTaskDiff(val projectId: String, val runId: String, val baseline: String, val revision: String, val patch: String)

/** Synchronous read-only HTTP client for an exact host task grant. Call from an I/O thread. */
class HostTaskObserver internal constructor(private val clockMillis: () -> Long) {
    constructor() : this(System::currentTimeMillis)

    fun status(grant: HostTaskObservationGrant): HostTaskStatus {
        val response = request(grant, "status", MAX_STATUS_BYTES)
        return parseResponse {
            val root = readObject(response)
            requireEnvelope(root, grant)
            val active = root.get("active")?.unlessNull()?.asJsonObject?.let {
                HostTaskActiveOperation(it.text("kind", LABEL), it.optionalText("operationId", ID))
            }
            val operations = root.getAsJsonArray("operations")
            require(operations.size() <= MAX_OPERATIONS)
            val receipts = operations.map { parseOperation(it.asJsonObject) }
            require(receipts.map { it.id }.toSet().size == receipts.size)
            HostTaskStatus(grant.projectId, grant.runId, grant.baseline, root.text("state", LABEL), active, receipts)
        }
    }

    fun diff(grant: HostTaskObservationGrant): HostTaskDiff {
        require(grant.allowDiff) { "This host grant does not allow task diffs" }
        val response = request(grant, "diff", MAX_DIFF_BYTES * 6 + 1024)
        return parseResponse {
            val root = readObject(response)
            requireEnvelope(root, grant)
            val patch = root.text("patch")
            val revision = root.text("revision", SHA256)
            val encoded = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(patch))
            require(encoded.remaining() <= MAX_DIFF_BYTES && '\u0000' !in patch)
            val digest = MessageDigest.getInstance("SHA-256").apply { update(encoded) }.digest().toHexString()
            require(digest == revision)
            HostTaskDiff(grant.projectId, grant.runId, grant.baseline, revision, patch)
        }
    }

    private fun request(grant: HostTaskObservationGrant, endpoint: String, maxBytes: Int): String {
        checkInterrupted()
        checkGrantExpiry(grant)
        val url = HttpUrl.Builder().scheme("https").host(grant.host).port(grant.port)
            .addPathSegments("v1/task").addPathSegment(endpoint).build()
        val request = grant.authorize(Request.Builder().url(url).get())
            .header("Accept", "application/json").header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-store").header("Connection", "close").build()
        val client = try {
            pinnedClient(grant)
        } catch (_: Exception) {
            throw IllegalStateException("Cannot configure the pinned host connection")
        }
        val call = client.newCall(request)
        try {
            call.execute().use { response ->
                checkGrantExpiry(grant)
                require(response.code == 200) { "Host observation request failed (HTTP " + response.code + ")" }
                require(response.protocol == Protocol.HTTP_1_1) { "Host observation requires HTTP/1.1" }
                require(response.headers.values("Content-Range").isEmpty() &&
                    response.headers.values("Location").isEmpty()) { "Host observation response was partial or redirected" }
                val encoding = response.headers.values("Content-Encoding")
                require(encoding.isEmpty() || encoding.singleOrNull()?.equals("identity", ignoreCase = true) == true) {
                    "Host observation returned an unsupported encoding"
                }
                val mediaType = response.headers.values("Content-Type").singleOrNull()?.substringBefore(';')?.trim()
                require(mediaType.equals("application/json", ignoreCase = true)) { "Host observation returned an unsupported media type" }
                val expected = response.body.contentLength()
                val lengths = response.headers.values("Content-Length")
                val transfer = response.headers.values("Transfer-Encoding")
                require(lengths.isEmpty() || (transfer.isEmpty() && lengths.singleOrNull()?.toLongOrNull() == expected && expected >= 0)) {
                    "Host observation returned an ambiguous length"
                }
                require(transfer.isEmpty() || transfer.singleOrNull()?.equals("chunked", ignoreCase = true) == true) {
                    "Host observation returned an unsupported transfer encoding"
                }
                require(expected <= maxBytes) { "Host observation response exceeds its limit" }
                val bytes = ByteArray(if (expected >= 0) expected.toInt() + 1 else maxBytes + 1)
                val body = response.body.byteStream()
                var size = 0
                while (size < bytes.size) {
                    checkInterrupted()
                    checkGrantExpiry(grant)
                    val count = body.read(bytes, size, bytes.size - size)
                    if (count < 0) break
                    require(count > 0) { "Host observation response was invalid" }
                    size += count
                }
                require(size in 1..maxBytes && (expected < 0 || expected == size.toLong())) {
                    "Host observation response was incomplete or exceeded its limit"
                }
                checkInterrupted()
                checkGrantExpiry(grant)
                return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, size)).toString()
            }
        } catch (_: IOException) {
            checkInterrupted()
            throw IllegalStateException("Could not read from the pinned host")
        } finally {
            call.cancel()
            client.connectionPool.evictAll()
        }
    }

    private fun parseOperation(data: JsonObject): HostTaskOperation {
        val files = data.get("files")?.unlessNull()?.asJsonArray
        require(files == null || files.size() <= MAX_FILES)
        val fileReceipts = files?.map {
            val item = it.asJsonObject
            val path = item.text("path").also { p ->
                require(p.length in 1..4096 && p.none(Char::isISOControl) && '\\' !in p &&
                    p.split('/').all { segment -> segment.isNotEmpty() && segment != "." && segment != ".." })
            }
            HostTaskFileReceipt(path, item.optionalText("beforeSha256", SHA256), item.optionalText("afterSha256", SHA256),
                item.text("state", LABEL), item.optionalFlag("checkpointed") ?: false)
        }.orEmpty()
        val exit = data.optionalNumber("exitCode")?.also { require(it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) }?.toInt()
        val duration = data.optionalNumber("durationMs")?.also { require(it >= 0) }
        return HostTaskOperation(data.text("id", ID), data.text("kind", LABEL), data.text("state", LABEL),
            data.optionalText("revision", SHA256), fileReceipts, data.optionalText("preset", ID), exit,
            data.optionalText("signal", LABEL), duration, data.optionalFlag("truncated"),
            data.optionalText("observedAfterRevision", SHA256), data.optionalFlag("requiresReconciliation") ?: false)
    }

    private fun requireEnvelope(data: JsonObject, grant: HostTaskObservationGrant) {
        require(data.number("version") == 1L && data.text("projectId", ID) == grant.projectId &&
            data.text("runId", ID) == grant.runId && data.text("baseline", COMMIT) == grant.baseline)
    }

    private fun checkGrantExpiry(grant: HostTaskObservationGrant) {
        require(clockMillis() < grant.expiresAtMillis) { "Host observation grant expired" }
    }

    private fun pinnedClient(grant: HostTaskObservationGrant): OkHttpClient {
        val expected = grant.certificateSha256.hexToByteArray()
        fun verifyLeaf(leaf: X509Certificate?) {
            if (leaf == null || !MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(leaf.encoded))) {
                throw CertificateException("Unapproved host certificate")
            }
            leaf.checkValidity()
        }
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String): Unit =
                throw CertificateException("Client trust is unavailable")
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = verifyLeaf(chain.firstOrNull())
        }
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        val exchange = AtomicBoolean(false)
        return OkHttpClient.Builder().proxy(Proxy.NO_PROXY).cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE).cache(null)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionSpecs(listOf(ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS).tlsVersions(TlsVersion.TLS_1_3).build()))
            .sslSocketFactory(tls.socketFactory, trust)
            // The operator-selected name and exact DER pin are the endpoint identity.
            .hostnameVerifier { name, session ->
                try {
                    verifyLeaf(session.peerCertificates.firstOrNull() as? X509Certificate)
                    name == grant.host && session.protocol == "TLSv1.3"
                } catch (_: Exception) {
                    false
                }
            }
            .addNetworkInterceptor { chain ->
                if (!exchange.compareAndSet(false, true) || chain.request().url.host != grant.host ||
                    chain.request().url.port != grant.port) throw IOException("Additional host request refused")
                if (Thread.currentThread().isInterrupted || clockMillis() >= grant.expiresAtMillis) {
                    throw IOException("Inactive host observation request")
                }
                chain.proceed(chain.request())
            }
            .callTimeout(15, TimeUnit.SECONDS).connectTimeout(5, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
    }

    companion object {
        const val MAX_DIFF_BYTES = 2 * 1024 * 1024
        private const val MAX_STATUS_BYTES = 512 * 1024
        private const val MAX_OPERATIONS = 50
        private const val MAX_FILES = 200
        private val LABEL = Regex("[A-Za-z][A-Za-z0-9_-]{0,79}")
    }
}

private const val INVALID_GRANT = "Invalid host observation grant"
private val SHA256 = Regex("[a-f0-9]{64}")
private val COMMIT = Regex("[a-f0-9]{40}|[a-f0-9]{64}")
private val ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,79}")

private fun readObject(text: String): JsonObject = JsonReader(StringReader(text)).use { reader ->
    reader.strictness = Strictness.STRICT
    val result = readObject(reader, 0)
    require(reader.peek() == JsonToken.END_DOCUMENT)
    result
}

private fun readObject(reader: JsonReader, depth: Int): JsonObject {
    require(depth <= 8)
    val result = JsonObject()
    reader.beginObject()
    while (reader.hasNext()) {
        val name = reader.nextName()
        require(!result.has(name))
        val value = if (reader.peek() == JsonToken.BEGIN_OBJECT) readObject(reader, depth + 1) else JsonParser.parseReader(reader)
        result.add(name, value)
    }
    reader.endObject()
    return result
}

private inline fun <T> parseResponse(read: () -> T): T = try {
    read()
} catch (_: Exception) {
    throw IllegalArgumentException("Invalid host task observation or mismatched scope")
}

private fun JsonElement.unlessNull(): JsonElement? = takeUnless { it.isJsonNull }
private fun JsonObject.text(key: String, pattern: Regex? = null): String =
    requireNotNull(optionalText(key, pattern))

private fun JsonObject.optionalText(key: String, pattern: Regex? = null): String? =
    get(key)?.unlessNull()?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
        it.asString.also { value -> require(pattern == null || pattern.matches(value)) }
    }

private fun JsonObject.number(key: String): Long = requireNotNull(optionalNumber(key))
private fun JsonObject.optionalNumber(key: String): Long? = get(key)?.unlessNull()?.let {
    require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber)
    requireNotNull(it.asString.toLongOrNull())
}

private fun JsonObject.flag(key: String): Boolean = requireNotNull(optionalFlag(key))
private fun JsonObject.optionalFlag(key: String): Boolean? = get(key)?.unlessNull()?.let {
    require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean)
    it.asBoolean
}

private fun checkInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("Host observation was cancelled")
}
