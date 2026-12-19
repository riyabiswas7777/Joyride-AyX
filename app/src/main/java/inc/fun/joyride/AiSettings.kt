package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Custom-AI + Voice Studio settings. API key encrypted with AndroidKeyStore, never logged. */
object AiSettings {
    data class Preset(val name: String, val baseUrl: String, val model: String)
    val presets = listOf(
        Preset("imayx.in (Gemini)", "https://imayx.in/v1", "gemini-3.5-flash-lite"),
        Preset("Gemini (Google)", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash"),
        Preset("OpenRouter", "https://openrouter.ai/api/v1", "google/gemini-2.5-flash"),
        Preset("Custom (OpenAI-compatible)", "", ""),
    )

    private fun prefs(c: Context) = c.getSharedPreferences("ai_settings", Context.MODE_PRIVATE)

    var presetIndex: Int
        get() = prefs(app!!).getInt("preset", 0)
        set(v) = prefs(app!!).edit().putInt("preset", v).apply()
    @Volatile var app: Context? = null
    fun init(c: Context) { app = c.applicationContext }

    fun baseUrl(c: Context) = prefs(c).getString("base_url", presets[0].baseUrl) ?: presets[0].baseUrl
    fun model(c: Context) = prefs(c).getString("model", presets[0].model) ?: presets[0].model
    /** Mode: "live" = Gemini Live screen share (fast), "http" = purana custom AI. */
    fun mode(c: Context) = prefs(c).getString("mode", "http") ?: "http"
    fun liveMode(c: Context) = mode(c) == "live"
    fun liveModel(c: Context) = prefs(c).getString("live_model", DEFAULT_LIVE_MODEL)
        ?.takeIf { it.isNotBlank() } ?: DEFAULT_LIVE_MODEL
    fun saveLive(c: Context, live: Boolean, liveModel: String) {
        prefs(c).edit().putString("mode", if (live) "live" else "http")
            .putString("live_model", liveModel.trim()).apply()
    }
    fun voiceFemale(c: Context) = prefs(c).getBoolean("voice_female", true)
    fun speed(c: Context) = prefs(c).getFloat("voice_speed", 0.92f)
    fun pitch(c: Context) = prefs(c).getFloat("voice_pitch", 0f) // 0 = preset default
    /** Live mode me sirf Gemini API key + live model chahiye; HTTP mode me base+model+key. */
    fun configured(c: Context) = if (liveMode(c))
        liveModel(c).isNotBlank() && apiKey(c).isNotBlank()
    else baseUrl(c).isNotBlank() && model(c).isNotBlank() && apiKey(c).isNotBlank()

    const val DEFAULT_LIVE_MODEL = "gemini-2.5-flash-native-audio-preview-12-2025"

    fun save(c: Context, preset: Int, base: String, model: String, key: String,
             female: Boolean, speed: Float, pitch: Float) {
        prefs(c).edit().putInt("preset", preset).putString("base_url", base.trim().trimEnd('/'))
            .putString("model", model.trim()).putBoolean("voice_female", female)
            .putFloat("voice_speed", speed).putFloat("voice_pitch", pitch).apply()
        if (key.isNotBlank()) saveKey(c, key.trim())
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry("joyride_ai_key", null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder("joyride_ai_key",
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }

    private fun saveKey(c: Context, key: String) {
        runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val enc = cipher.doFinal(key.toByteArray(Charsets.UTF_8))
            prefs(c).edit()
                .putString("key_iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .putString("key_enc", Base64.encodeToString(enc, Base64.NO_WRAP)).apply()
        }
    }

    fun apiKey(c: Context): String = runCatching {
        val iv = Base64.decode(prefs(c).getString("key_iv", null) ?: return "", Base64.NO_WRAP)
        val enc = Base64.decode(prefs(c).getString("key_enc", null) ?: return "", Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(enc), Charsets.UTF_8)
    }.getOrDefault("")
}
