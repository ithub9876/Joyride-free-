package inc.`fun`.joyride.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import inc.`fun`.joyride.agent.config.InMemoryKeyStorage
import inc.`fun`.joyride.agent.config.ProviderConfig
import inc.`fun`.joyride.agent.config.ProviderConfigStore
import inc.`fun`.joyride.agent.config.ProviderType
import inc.`fun`.joyride.agent.config.SecretRedactor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SecretAndConfigTest {
    @Test fun redactsGoogleOpenAiAndBearerSecrets() {
        val googleKey = "AIzaSyA1234567890abcdefghijklmnopqrstuv"
        val openAiKey = "sk-proj-1234567890abcdefghijkl"
        val raw = "Failed calling with Authorization: Bearer $openAiKey and x-goog-api-key: $googleKey?key=$googleKey"
        val cleaned = SecretRedactor.redact(raw, listOf(googleKey, openAiKey))

        assertFalse(cleaned.contains(googleKey))
        assertFalse(cleaned.contains(openAiKey))
        assertTrue(cleaned.contains("[REDACTED]"))
    }

    @Test fun storesPerProviderSettingsAndClearsCleanly() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val keys = InMemoryKeyStorage()
        val store = ProviderConfigStore(ctx, keys)

        assertFalse(store.isConfigured)

        val openRouterCfg = ProviderConfig(
            providerType = ProviderType.OPENROUTER,
            modelId = "anthropic/claude-sonnet-4",
            baseUrl = "https://openrouter.ai/api/v1/",
            apiKey = "sk-or-v1-secret1234567890"
        )
        store.save(openRouterCfg)
        assertTrue(store.isConfigured)
        assertEquals(ProviderType.OPENROUTER, store.activeProviderType())
        assertEquals("https://openrouter.ai/api/v1", store.currentConfig().normalizedBaseUrl())
        assertEquals("sk-or-v1-secret1234567890", store.currentConfig().apiKey)

        // Local server allows HTTP without API key
        val localCfg = ProviderConfig(
            providerType = ProviderType.LOCAL_SERVER,
            modelId = "qwen2.5vl:7b",
            baseUrl = "http://127.0.0.1:11434/v1",
            apiKey = ""
        )
        assertTrue(localCfg.isValidUrl())
        assertTrue(localCfg.isReady())
        store.save(localCfg)
        assertEquals(ProviderType.LOCAL_SERVER, store.activeProviderType())

        // Remote provider rejects cleartext HTTP
        val remoteHttp = ProviderConfig(
            providerType = ProviderType.OPENAI_COMPATIBLE,
            modelId = "gpt-4o-mini",
            baseUrl = "http://api.example.com/v1",
            apiKey = "sk-test-1234567890abcdef"
        )
        assertFalse(remoteHttp.isValidUrl())
        assertFalse(remoteHttp.isReady())

        store.clearAll()
        assertFalse(store.isConfigured)
        assertEquals("", store.configFor(ProviderType.OPENROUTER).apiKey)
    }

    @Test fun migratesDeprecatedGemini25FlashDefaultToGemini35FlashLite() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("provider_config", Context.MODE_PRIVATE)
        prefs.edit()
            .clear()
            .putString("active_provider", "gemini")
            .putString("gemini_model", "gemini-2.5-flash")
            .putBoolean("configured", true)
            .commit()

        val key1 = "AIzaSyTestKey1234567890abcdefg"
        val key2 = "AIzaSyDifferentKey9876543210abc"
        val url = ProviderType.GEMINI.defaultBaseUrl
        val keys = InMemoryKeyStorage().apply {
            putSecret("api_key_gemini", key1)
        }
        val migrated = ProviderConfigStore(ctx, keys)
        assertEquals("gemini-3.5-flash-lite", migrated.configFor(ProviderType.GEMINI).effectiveModel())

        migrated.saveCachedModels(ProviderType.GEMINI, key1, url, listOf("gemini-4-hydrogen", "gemini-3.5-flash-lite"))
        assertEquals(
            listOf("gemini-4-hydrogen", "gemini-3.5-flash-lite"),
            migrated.cachedModelsFor(ProviderType.GEMINI, key1, url)
        )
        assertEquals(
            emptyList<String>(),
            migrated.cachedModelsFor(ProviderType.GEMINI, key2, url)
        )
    }
}
