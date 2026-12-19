package inc.`fun`.joyride

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Voice Studio pack — open-source on-device TTS, NO Google/system TTS.
 * Engine: sherpa-onnx (k2-fsa, Apache-2.0) running Piper VITS Hindi voices:
 *  - Hindi Soft Female: hi_IN-priyamvada-medium
 *  - Hindi Soft Male:   hi_IN-pratham-medium
 * Model (~67 MB each) downloads on first use with progress, then fully offline.
 * Piper Hindi needs Devanagari text.
 */
class VoiceStudio(private val context: Context) {
    companion object {
        private const val BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models"
        fun voiceName(female: Boolean) =
            if (female) "vits-piper-hi_IN-priyamvada-medium" else "vits-piper-hi_IN-pratham-medium"
    }
    private val main = Handler(Looper.getMainLooper())
    private var tts: OfflineTts? = null
    private var loadedFor: Boolean? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile var downloading = false; private set

    private fun dir(female: Boolean) = File(context.filesDir, "voice/${voiceName(female)}")
    fun modelReady(female: Boolean): Boolean {
        val d = dir(female)
        return d.walkTopDown().any { it.extension == "onnx" && it.length() > 0 } &&
            (File(d, "tokens.txt").exists() || File(d, "${voiceName(female)}/tokens.txt").exists())
    }
    private fun modelDir(female: Boolean): File {
        val d = dir(female)
        return if (File(d, "tokens.txt").exists()) d else File(d, voiceName(female))
    }

    /** Download + extract model if needed. progress 0..100, done(ok, message) on main thread. */
    fun ensureModel(female: Boolean, progress: (Int) -> Unit = {}, done: (Boolean, String) -> Unit) {
        if (modelReady(female)) { done(true, "Voice ready hai ✓"); return }
        if (downloading) { done(false, "Voice download chal raha hai…"); return }
        downloading = true
        thread(name = "voice-download") {
            val result = runCatching {
                val url = URL("$BASE/${voiceName(female)}.tar.bz2")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 30_000; readTimeout = 120_000; instanceFollowRedirects = true
                }
                val total = conn.contentLengthLong
                val tmp = File(context.cacheDir, "${voiceName(female)}.tar.bz2")
                conn.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024); var read = 0L
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); read += n
                            if (total > 0) main.post { progress((read * 100 / total).toInt()) }
                        }
                    }
                }
                val target = dir(female).apply { mkdirs() }
                TarArchiveInputStream(BZip2CompressorInputStream(tmp.inputStream().buffered())).use { tar ->
                    var entry = tar.nextEntry
                    while (entry != null) {
                        val outFile = File(target, entry.name)
                        if (!outFile.canonicalPath.startsWith(target.canonicalPath))
                            throw IllegalStateException("bad tar entry")
                        if (entry.isDirectory) outFile.mkdirs()
                        else {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().use { tar.copyTo(it) }
                        }
                        entry = tar.nextEntry
                    }
                }
                tmp.delete()
                check(modelReady(female)) { "model extract ke baad nahi mila" }
            }
            downloading = false
            main.post {
                if (result.isSuccess) done(true, "Voice download ho gayi ✓ Ab preview suno.")
                else {
                    Log.w("Joyride", "voice download failed", result.exceptionOrNull())
                    done(false, "Voice download fail hua. Internet check karke dobara try karo.")
                }
            }
        }
    }

    private fun engine(female: Boolean): OfflineTts? {
        if (tts != null && loadedFor == female) return tts
        tts?.release(); tts = null
        if (!modelReady(female)) return null
        val d = modelDir(female)
        val onnx = d.walkTopDown().firstOrNull { it.extension == "onnx" && it.length() > 0 } ?: return null
        // Native abort catch nahi hota — model adhura ho to OfflineTts banao hi mat.
        if (!File(d, "tokens.txt").exists() || !File(d, "espeak-ng-data").isDirectory) {
            Log.w("Joyride", "voice model adhura hai, TTS nahi banaya")
            return null
        }
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = onnx.absolutePath,
                    tokens = File(d, "tokens.txt").absolutePath,
                    dataDir = File(d, "espeak-ng-data").absolutePath,
                ),
                numThreads = 2,
            ),
        )
        tts = OfflineTts(null, config)
        loadedFor = female
        return tts
    }

    /** Speak Devanagari text. Downloads model first if needed. done() on main thread. */
    fun speak(text: String, progress: (Int) -> Unit = {}, done: () -> Unit = {}) {
        val female = AiSettings.voiceFemale(context)
        ensureModel(female, progress) { ok, _ ->
            if (!ok) { done(); return@ensureModel }
            thread(name = "voice-speak") {
                runCatching {
                    val engine = engine(female) ?: error("engine load fail")
                    val audio = engine.generate(text, 0, AiSettings.speed(context))
                    play(audio.samples, audio.sampleRate)
                }.onFailure { Log.w("Joyride", "speak failed", it) }
                main.post { done() }
            }
        }
    }

    private fun play(samples: FloatArray, sampleRate: Int) {
        stop()
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(samples.size * 4)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        this.track = track
        track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
        track.play()
        Thread.sleep((samples.size * 1000L / sampleRate) + 200)
        track.stop(); track.release()
        if (this.track === track) this.track = null
    }

    fun preview(progress: (Int) -> Unit = {}, done: (Boolean, String) -> Unit = { _, _ -> }) {
        val female = AiSettings.voiceFemale(context)
        val text = if (female) "नमस्ते, मैं आपकी मदद करूंगी।"
                   else "नमस्ते, मैं आपकी मदद करूंगा।"
        ensureModel(female, progress) { ok, msg ->
            if (!ok) { done(false, msg); return@ensureModel }
            speak(text) { done(true, msg) }
        }
    }

    fun stop() { runCatching { track?.pause(); track?.flush() } }
    fun shutdown() { stop(); tts?.release(); tts = null; loadedFor = null }
}
