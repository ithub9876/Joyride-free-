package inc.`fun`.joyride.agent.config

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface KeyStorage {
    fun putSecret(alias: String, secret: String)
    fun getSecret(alias: String): String?
    fun removeSecret(alias: String)
    fun clearAll()
}

/**
 * Encrypts API keys at rest using AndroidKeyStore AES-256-GCM.
 * Ciphertext and IV are stored in MODE_PRIVATE SharedPreferences excluded from cloud backup.
 */
class AndroidKeyStoreStorage(context: Context) : KeyStorage {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val lock = Any()
    private val memoryCache = HashMap<String, String>()
    private var cachedSecretKey: SecretKey? = null

    override fun putSecret(alias: String, secret: String) {
        val trimmed = secret.trim()
        if (trimmed.isEmpty()) {
            removeSecret(alias)
            return
        }
        synchronized(lock) {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val encrypted = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
            val packed = ByteBuffer.allocate(4 + iv.size + encrypted.size)
                .putInt(iv.size)
                .put(iv)
                .put(encrypted)
                .array()
            memoryCache[alias] = trimmed
            prefs.edit().putString(alias, Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
        }
    }

    override fun getSecret(alias: String): String? {
        synchronized(lock) {
            memoryCache[alias]?.let { return it }
            val encoded = prefs.getString(alias, null) ?: return null
            return runCatching {
                val packed = Base64.decode(encoded, Base64.NO_WRAP)
                val buffer = ByteBuffer.wrap(packed)
                val ivLength = buffer.int
                if (ivLength !in 12..16 || ivLength > buffer.remaining()) {
                    removeSecret(alias)
                    return null
                }
                val iv = ByteArray(ivLength)
                buffer.get(iv)
                val ciphertext = ByteArray(buffer.remaining())
                buffer.get(ciphertext)
                val key = existingKey() ?: return null
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                val plaintext = String(cipher.doFinal(ciphertext), Charsets.UTF_8)
                memoryCache[alias] = plaintext
                plaintext
            }.getOrElse {
                removeSecret(alias)
                null
            }
        }
    }

    override fun removeSecret(alias: String) {
        synchronized(lock) {
            memoryCache.remove(alias)
            prefs.edit().remove(alias).apply()
        }
    }

    override fun clearAll() {
        synchronized(lock) {
            memoryCache.clear()
            prefs.edit().clear().apply()
        }
    }

    private fun existingKey(): SecretKey? {
        cachedSecretKey?.let { return it }
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val key = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (key != null) cachedSecretKey = key
        return key
    }

    private fun getOrCreateKey(): SecretKey {
        existingKey()?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey().also { cachedSecretKey = it }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "joyride_provider_secret_v1"
        private const val PREFS_NAME = "provider_secrets"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}

class InMemoryKeyStorage : KeyStorage {
    private val map = linkedMapOf<String, String>()
    override fun putSecret(alias: String, secret: String) {
        val trimmed = secret.trim()
        if (trimmed.isEmpty()) map.remove(alias) else map[alias] = trimmed
    }

    override fun getSecret(alias: String): String? = map[alias]
    override fun removeSecret(alias: String) {
        map.remove(alias)
    }

    override fun clearAll() {
        map.clear()
    }
}
