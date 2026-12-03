package com.cordiact.model.providers

import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.ModelGenerationRequest
import com.cordiact.core.conversation.PromptCacheMode
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

data class PromptCacheResource(val name: String, val expiresAtMillis: Long)

/** Host storage for opaque provider resource handles, indexed by a scoped digest. */
interface PromptCacheResourceStore {
    fun get(digest: String): PromptCacheResource?
    fun put(digest: String, resource: PromptCacheResource)
    fun deleteResource(digest: String)
}

internal class GeminiPromptCache(
    private val config: ModelProviderConfig,
    private val promptCacheResources: PromptCacheResourceStore?,
    endpointHost: String,
) {
    val supported = config.protocol == ModelProtocol.GEMINI_GENERATE_CONTENT &&
        (endpointHost == "generativelanguage.googleapis.com" || config.allowInsecureLoopbackForTests)
    private val geminiCaches = linkedMapOf<String, GeminiCache>()
    private data class GeminiCache(val name: String?, val expiresAtMillis: Long)

    fun invalidate(request: ModelGenerationRequest, credential: String) {
        val digest = geminiCacheKey(request, credential, checkNotNull(request.promptCache))
        synchronized(geminiCaches) {
            geminiCaches.remove(digest)
            runCatching { promptCacheResources?.deleteResource(digest) }
        }
    }

    fun ensure(
        request: ModelGenerationRequest,
        credential: String,
        cache: com.cordiact.core.conversation.PromptCacheContext,
        running: RunningProviderCall,
    ): String? {
        val key = geminiCacheKey(request, credential, cache)
        val now = System.currentTimeMillis()
        synchronized(geminiCaches) {
            geminiCaches.entries.removeIf { it.value.expiresAtMillis <= now }
            geminiCaches[key]?.let {
                check(it.name != null || cache.mode != PromptCacheMode.REQUIRE) { "Gemini cached content creation failed" }
                return it.name
            }
        }
        val stored = runCatching { promptCacheResources?.get(key) }.getOrNull()
        if (stored != null && stored.expiresAtMillis > now && stored.name.matches(geminiResourceName)) {
            return stored.name
        }
        val base = URI(config.requestUrl(request.model.modelId))
        val marker = "/models/"
        val path = base.rawPath.orEmpty().substringBefore(marker).ifBlank { "/v1beta" }
        val address = URI(base.scheme, base.rawAuthority, path + "/cachedContents", null, null).toURL()
        val body = JsonObject().apply {
            addProperty("model", "models/${request.model.modelId}")
            val system = request.messages.filter { it.role == MessageRole.SYSTEM }.joinToString("\n") { it.content }
            if (system.isNotBlank()) add("systemInstruction", JsonObject().apply {
                add("parts", JsonArray().apply { add(JsonObject().apply { addProperty("text", system) }) })
            })
            if (request.tools.isNotEmpty()) add("tools", geminiToolDeclarations(request.tools))
            when (cache.retention) {
                com.cordiact.core.conversation.PromptCacheRetention.DEFAULT -> Unit
                com.cordiact.core.conversation.PromptCacheRetention.FIVE_MINUTES -> addProperty("ttl", "300s")
                com.cordiact.core.conversation.PromptCacheRetention.ONE_HOUR -> addProperty("ttl", "3600s")
                com.cordiact.core.conversation.PromptCacheRetention.TWELVE_HOURS -> addProperty("ttl", "43200s")
                com.cordiact.core.conversation.PromptCacheRetention.TWENTY_FOUR_HOURS -> addProperty("ttl", "86400s")
            }
        }
        val connection = address.openConnection() as HttpURLConnection
        check(running.attachConnection(connection))
        val result = try {
            check(!running.cancelled.get())
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = config.connectTimeoutMillis
            connection.readTimeout = config.readTimeoutMillis
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("x-goog-api-key", credential)
            connection.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            check(connection.responseCode in 200..299)
            val response = connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { readBoundedBody(it, 64 * 1024) }
            val json = JsonParser.parseString(response).asJsonObject
            val name = requireNotNull(json.string("name")).also {
                require(it.matches(geminiResourceName))
            }
            val expiry = java.time.Instant.parse(requireNotNull(json.string("expireTime"))).toEpochMilli()
            check(expiry > now)
            GeminiCache(name, expiry)
        } catch (_: Exception) {
            GeminiCache(null, now + 60_000L)
        } finally {
            connection.disconnect()
            running.connection.compareAndSet(connection, null)
        }
        if (running.cancelled.get()) return null
        val retained = synchronized(geminiCaches) {
            val concurrent = geminiCaches[key]?.takeIf { it.name != null && it.expiresAtMillis > now }
            concurrent ?: result.also {
                if (geminiCaches.size >= 64) geminiCaches.remove(geminiCaches.keys.first())
                geminiCaches[key] = it
            }
        }
        retained.name?.let { name ->
            runCatching { promptCacheResources?.put(key, PromptCacheResource(name, retained.expiresAtMillis)) }
        }
        check(retained.name != null || cache.mode != PromptCacheMode.REQUIRE) { "Gemini cached content creation failed" }
        return retained.name
    }

    private val geminiResourceName = Regex("cachedContents/[A-Za-z0-9_-]+")

    private fun geminiCacheKey(
        request: ModelGenerationRequest,
        credential: String,
        cache: com.cordiact.core.conversation.PromptCacheContext,
    ): String {
        val scope = listOf(config.endpoint, config.providerId, request.workspaceId.orEmpty(), request.sessionId,
            request.model.modelId, checkNotNull(cache.prefixDigest), cache.retention.name, credential)
        val framed = scope.joinToString("") { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256")
            .digest(framed.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
