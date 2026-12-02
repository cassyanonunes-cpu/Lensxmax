package com.lensmax.camera.core.ai.gemini

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Configuração do Gemini guardada SÓ no aparelho.
 * A chave de API é cifrada com AES-GCM usando uma chave do Android Keystore (não sai do hardware seguro).
 * Nada disso vai para o código/repositório.
 */
class GeminiSettings(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("gemini", Context.MODE_PRIVATE)

    val hasKey: Boolean get() = prefs.contains(PREF_KEY)

    fun saveKey(apiKey: String) {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ct = cipher.doFinal(apiKey.trim().toByteArray(Charsets.UTF_8))
        val blob = cipher.iv + ct
        prefs.edit().putString(PREF_KEY, Base64.encodeToString(blob, Base64.NO_WRAP)).apply()
    }

    fun loadKey(): String? {
        val b64 = prefs.getString(PREF_KEY, null) ?: return null
        return runCatching {
            val blob = Base64.decode(b64, Base64.NO_WRAP)
            val iv = blob.copyOfRange(0, IV_LEN)
            val ct = blob.copyOfRange(IV_LEN, blob.size)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }

    var model: String?
        get() = prefs.getString(PREF_MODEL, null)
        set(v) = prefs.edit().putString(PREF_MODEL, v).apply()

    var models: List<String>
        get() = prefs.getString(PREF_MODELS, null)?.split('\n')?.filter { it.isNotBlank() }.orEmpty()
        set(v) = prefs.edit().putString(PREF_MODELS, v.joinToString("\n")).apply()

    fun clear() = prefs.edit().clear().apply()

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private companion object {
        const val ALIAS = "lensmax_gemini_key"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_LEN = 12
        const val PREF_KEY = "api_key"
        const val PREF_MODEL = "model"
        const val PREF_MODELS = "models"
    }
}
