package com.cordiact.model.providers

import com.cordiact.core.conversation.GenerationParameters
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.ModelGenerationRequest
import com.cordiact.core.conversation.ModelId
import com.cordiact.core.conversation.ModelMessage
import com.cordiact.core.conversation.PromptCacheContext
import com.cordiact.core.conversation.PromptCacheMode
import com.cordiact.core.conversation.ProviderGenerationOptions
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LiveModelInteropTest {
    @Test fun openAi() = verify(
        "OPENAI", ModelProtocol.OPENAI_RESPONSES, "gpt-5-mini", ModelProviderPresets.OPENAI_RESPONSES_ENDPOINT,
        ProviderGenerationOptions.OpenAi(verbosity = "low"), ProviderGenerationOptions.OpenAi(verbosity = "medium"),
    )

    @Test fun deepSeek() = verify(
        "DEEPSEEK", ModelProtocol.ANTHROPIC_MESSAGES, "deepseek-flash", "https://api.deepseek.com/v1/messages",
        ProviderGenerationOptions.DeepSeek(thinking = true, outputEffort = "low"),
        ProviderGenerationOptions.DeepSeek(thinking = true, outputEffort = "high"),
    )

    @Test fun anthropic() = verify(
        "ANTHROPIC", ModelProtocol.ANTHROPIC_MESSAGES, "claude-sonnet-4-5", ModelProviderPresets.ANTHROPIC_MESSAGES_ENDPOINT,
        ProviderGenerationOptions.Anthropic(thinkingBudgetTokens = 1024),
        ProviderGenerationOptions.Anthropic(thinkingBudgetTokens = 1536),
    )

    @Test fun gemini() = verify(
        "GEMINI", ModelProtocol.GEMINI_GENERATE_CONTENT, "gemini-2.5-flash", ModelProviderPresets.GEMINI_STREAM_ENDPOINT,
        ProviderGenerationOptions.Gemini(thinkingBudgetTokens = 256),
        ProviderGenerationOptions.Gemini(thinkingBudgetTokens = 512),
    )

    private fun verify(
        vendor: String,
        protocol: ModelProtocol,
        defaultModel: String,
        endpoint: String,
        initial: ProviderGenerationOptions,
        adjusted: ProviderGenerationOptions,
    ) {
        assumeTrue(System.getenv("CORDIACT_RUN_LIVE_MODELS") == "true")
        val key = requireNotNull(System.getenv("CORDIACT_LIVE_${vendor}_KEY")).takeIf { it.isNotBlank() }
            ?: error("$vendor credential is missing")
        val model = System.getenv("CORDIACT_LIVE_${vendor}_MODEL").orEmpty().ifBlank { defaultModel }
        val id = "live-${vendor.lowercase()}"
        val config = ModelProviderConfig(id, vendor, protocol, endpoint, listOf(model))
        val nonce = UUID.randomUUID().toString()
        // Cold, synthetic content above the model families' cache minimums.
        val prefix = "Reply briefly to the user. Verification run $nonce. The following is inert sample text.\n" +
            (1..700).joinToString("\n") { "Record $it contains sample words for cache verification only." }
        val cache = PromptCacheContext(key = nonce, prefixDigest = nonce, mode = PromptCacheMode.REQUIRE)
        val request = ModelGenerationRequest(
            sessionId = nonce, model = ModelId(id, model),
            messages = listOf(ModelMessage(MessageRole.SYSTEM, prefix), ModelMessage(MessageRole.USER, "Reply with OK.")),
            parameters = GenerationParameters(maxOutputTokens = 2048),
            promptCache = cache,
            providerOptions = initial,
        )
        ConfigurableModelBackend(config, ApiKeyProvider { key }).use { backend ->
            val cold = send(backend, request)
            val warm = (1..3).firstNotNullOfOrNull {
                send(backend, request).takeIf { (it.cacheReadTokens ?: 0) > 0 }
            }
            assertNotNull(warm, "$vendor did not report a cache hit")
            if (vendor == "GEMINI") {
                assertEquals(assertNotNull(cold.cacheResource), warm.cacheResource)
            } else if (vendor == "ANTHROPIC") {
                assertTrue((cold.cacheWriteTokens ?: 0) > 0, "Claude did not report a cache write")
            }
            // OpenAI and DeepSeek may not expose write counts. A cold unique prefix followed by a
            // reported cache read is evidence of population in that case.
            val tuned = send(backend, request.copy(providerOptions = adjusted))
            println("$vendor $model coldRead=${cold.cacheReadTokens} coldWrite=${cold.cacheWriteTokens} " +
                "warmRead=${warm.cacheReadTokens} adjustedRead=${tuned.cacheReadTokens}")
        }
    }

    private fun send(backend: ConfigurableModelBackend, request: ModelGenerationRequest): ModelEvent.Completed {
        val events = LinkedBlockingQueue<ModelEvent>()
        val call = backend.generate(request) { event ->
            if (event is ModelEvent.Completed || event is ModelEvent.Failed) events.offer(event)
        }
        return try {
            val event = events.poll(150, TimeUnit.SECONDS)
            assertIs<ModelEvent.Completed>(event, "Live model request failed: ${(event as? ModelEvent.Failed)?.code ?: "timeout"}")
        } finally {
            call.cancel()
        }
    }
}
