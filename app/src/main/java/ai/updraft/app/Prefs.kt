package ai.updraft.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import ai.updraft.app.llm.GeminiClient
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Local settings. The API key is encrypted with an Android Keystore key (AES-GCM) in
 * app-private storage and is never logged.
 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("updraft", Context.MODE_PRIVATE)

    var geminiKey: String
        get() {
            val enc = sp.getString(KEY_ENC, null)
            if (!enc.isNullOrEmpty()) return decrypt(enc).orEmpty()
            // Migrate any legacy plaintext key once and remove the old entry.
            val legacy = sp.getString(KEY_LEGACY, "").orEmpty()
            if (legacy.isNotEmpty()) {
                val sealed = encrypt(legacy)
                sp.edit().apply {
                    if (sealed != null) putString(KEY_ENC, sealed).remove(KEY_LEGACY)
                }.apply()
            }
            return legacy
        }
        set(v) {
            val clean = v.trim()
            if (clean.isEmpty()) {
                sp.edit().remove(KEY_ENC).remove(KEY_LEGACY).apply()
                return
            }
            val sealed = encrypt(clean)
            if (sealed != null) {
                sp.edit().putString(KEY_ENC, sealed).remove(KEY_LEGACY).apply()
            } else {
                sp.edit().putString(KEY_LEGACY, clean).remove(KEY_ENC).apply()
            }
        }

    var geminiModel: String
        get() = sp.getString("gemini_model", null)?.takeIf { it.isNotBlank() } ?: GeminiClient.DEFAULT_MODEL
        set(v) = sp.edit().putString("gemini_model", v.trim()).apply()

    /** Strong model for the task plan and rescue steps; "off" turns both off. */
    var plannerModel: String
        get() = sp.getString("planner_model", null)?.takeIf { it.isNotBlank() } ?: GeminiClient.DEFAULT_STRONG_MODEL
        set(v) = sp.edit().putString("planner_model", v.trim()).apply()

    /** The user turned the always-on mic off (notification / tile). Survives restarts. */
    var micMuted: Boolean
        get() = sp.getBoolean("mic_muted", false)
        set(v) = sp.edit().putBoolean("mic_muted", v).apply()

    /** Conversation mode: voice goes to Gemini Live (natural spoken replies, Hindi/English). */
    var liveVoice: Boolean
        get() = sp.getBoolean("live_voice", true)
        set(v) = sp.edit().putBoolean("live_voice", v).apply()

    fun modelClient(): GeminiClient? =
        geminiKey.takeIf { it.isNotEmpty() }?.let { GeminiClient(it, geminiModel, strongModel = plannerModel) }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val ct = Base64.encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        "$ENC_PREFIX$iv:$ct"
    }.getOrNull()

    private fun decrypt(encoded: String): String? = runCatching {
        if (!encoded.startsWith(ENC_PREFIX)) return null
        val parts = encoded.removePrefix(ENC_PREFIX).split(':', limit = 2)
        if (parts.size != 2) return null
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val ct = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "updraft_gemini_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val ENC_PREFIX = "v1:"
        const val KEY_LEGACY = "gemini_key"
        const val KEY_ENC = "gemini_key_enc"
    }
}
