package inc.`fun`.joyride.agent.config

import android.content.Context
import android.content.SharedPreferences
import inc.`fun`.joyride.BuildConfig

/**
 * Persists selected AI provider, endpoint URL, model ID, and encrypted API keys.
 */
class ProviderConfigStore(
    context: Context,
    private val keyStorage: KeyStorage = createDefaultKeyStorage(context)
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        migrateIfNeeded()
    }

    val isConfigured: Boolean
        get() = prefs.getBoolean(KEY_CONFIGURED, false) && currentConfig().isReady()

    fun activeProviderType(): ProviderType =
        ProviderType.fromId(prefs.getString(KEY_ACTIVE_PROVIDER, null))

    fun configFor(type: ProviderType): ProviderConfig {
        val model = prefs.getString("${type.id}_model", null)?.takeIf { it.isNotBlank() } ?: type.defaultModel
        val baseUrl = prefs.getString("${type.id}_url", null)?.takeIf { it.isNotBlank() } ?: type.defaultBaseUrl
        val savedKey = keyStorage.getSecret(secretAlias(type)).orEmpty()
        val effectiveKey = savedKey.ifEmpty {
            if (type == ProviderType.GEMINI && !prefs.getBoolean(KEY_CREDENTIALS_CLEARED, false)) {
                optionalBuildGeminiKey()
            } else {
                ""
            }
        }
        return ProviderConfig(
            providerType = type,
            modelId = model,
            baseUrl = baseUrl,
            apiKey = effectiveKey
        )
    }

    fun currentConfig(): ProviderConfig = configFor(activeProviderType())

    fun cachedModelsFor(type: ProviderType, apiKey: String, baseUrl: String): List<String> {
        val expectedFingerprint = cacheFingerprint(apiKey, baseUrl)
        val savedFingerprint = prefs.getString("${type.id}_cached_models_fp", null)
        if (savedFingerprint != expectedFingerprint) return emptyList()
        return prefs.getString("${type.id}_cached_models", null)
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            .orEmpty()
    }

    fun saveCachedModels(type: ProviderType, apiKey: String, baseUrl: String, modelIds: List<String>) {
        val cleaned = modelIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        prefs.edit()
            .putString("${type.id}_cached_models_fp", cacheFingerprint(apiKey, baseUrl))
            .putString("${type.id}_cached_models", cleaned.joinToString("\n"))
            .apply()
    }

    private fun cacheFingerprint(apiKey: String, baseUrl: String): String {
        val material = "${apiKey.trim()}|${baseUrl.trim().trimEnd('/')}"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun save(config: ProviderConfig, markConfigured: Boolean = true) {
        val type = config.providerType
        val cleanModel = config.effectiveModel()
        val cleanUrl = config.normalizedBaseUrl()
        val cleanKey = config.apiKey.trim()
        if (cleanKey.isNotEmpty()) {
            keyStorage.putSecret(secretAlias(type), cleanKey)
        } else {
            keyStorage.removeSecret(secretAlias(type))
        }
        prefs.edit()
            .putInt(KEY_CONFIG_VERSION, CURRENT_CONFIG_VERSION)
            .putString(KEY_ACTIVE_PROVIDER, type.id)
            .putString("${type.id}_model", cleanModel)
            .putString("${type.id}_url", cleanUrl)
            .putBoolean(KEY_CONFIGURED, markConfigured && config.copy(modelId = cleanModel, baseUrl = cleanUrl, apiKey = cleanKey).isReady())
            .putBoolean(KEY_CREDENTIALS_CLEARED, false)
            .apply()
    }

    fun clearAll() {
        keyStorage.clearAll()
        prefs.edit()
            .clear()
            .putInt(KEY_CONFIG_VERSION, CURRENT_CONFIG_VERSION)
            .putBoolean(KEY_CREDENTIALS_CLEARED, true)
            .apply()
    }

    fun allKnownSecrets(): List<String> =
        ProviderType.entries.mapNotNull { keyStorage.getSecret(secretAlias(it)) }.filter { it.isNotBlank() }

    private fun migrateIfNeeded() {
        val storedVersion = prefs.getInt(KEY_CONFIG_VERSION, 1)
        if (storedVersion >= CURRENT_CONFIG_VERSION) return
        val editor = prefs.edit()
        val legacyGeminiModel = prefs.getString("${ProviderType.GEMINI.id}_model", null)
        if (legacyGeminiModel == DEPRECATED_GEMINI_DEFAULT) {
            editor.putString("${ProviderType.GEMINI.id}_model", ProviderType.GEMINI.defaultModel)
        }
        editor.putInt(KEY_CONFIG_VERSION, CURRENT_CONFIG_VERSION).apply()
    }

    private fun secretAlias(type: ProviderType) = "api_key_${type.id}"

    companion object {
        private const val PREFS_NAME = "provider_config"
        private const val KEY_ACTIVE_PROVIDER = "active_provider"
        private const val KEY_CONFIGURED = "configured"
        private const val KEY_CREDENTIALS_CLEARED = "credentials_cleared"
        private const val KEY_CONFIG_VERSION = "config_version"
        private const val CURRENT_CONFIG_VERSION = 2
        private const val DEPRECATED_GEMINI_DEFAULT = "gemini-2.5-flash"

        private fun createDefaultKeyStorage(context: Context): KeyStorage =
            runCatching { AndroidKeyStoreStorage(context) }.getOrElse { InMemoryKeyStorage() }

        internal fun optionalBuildGeminiKey(): String =
            runCatching {
                val field = BuildConfig::class.java.getField("GEMINI_API_KEY")
                val value = (field.get(null) as? String)?.trim().orEmpty()
                if (value == "MY_GEMINI_API_KEY") "" else value
            }.getOrDefault("")
    }
}
