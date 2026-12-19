package inc.`fun`.joyride

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/**
 * Gemini Live session: mic PCM16 16k stream + screen JPEG frame jata hai,
 * jawab audio PCM 24k bajta hai, transcript + toolCall callback se milta hai.
 * Voice Studio is mode me istemal nahi hota — Gemini apni voice bolta hai.
 */
class GeminiLive(
    private val apiKey: String,
    private val model: String,
    private val onReady: () -> Unit,
    private val onTranscript: (String, Boolean) -> Unit,
    private val onToolCall: (LiveProtocol.ToolCall) -> String,
    private val onError: (String) -> Unit,
    private val onClosed: (String) -> Unit,
) {
    @Volatile private var stopped = false
    @Volatile private var ready = false
    private var ws: WsClient? = null
    private var recorder: AudioRecord? = null
    private var track: AudioTrack? = null
    private val playQueue = LinkedBlockingQueue<ByteArray>()

    fun start() {
        val url = "${LiveProtocol.WS_URL}?key=" + java.net.URLEncoder.encode(apiKey, "UTF-8")
        ws = WsClient(url,
            onOpen = {
                ws?.send(LiveProtocol.setupMessage(model).toString())
            },
            onMessage = { raw -> handle(raw) },
            onClosed = { reason -> if (!stopped) onClosed(reason) },
        ).also { it.connect() }
    }

    private fun handle(raw: String) {
        for (event in LiveProtocol.parseServer(raw)) {
            when (event) {
                is LiveProtocol.Event.SetupComplete -> {
                    if (!ready) {
                        ready = true
                        startMic(); startPlayer()
                        onReady()
                    }
                }
                is LiveProtocol.Event.Interrupted -> {
                    // User beech me bola: purana jawab turant band.
                    playQueue.clear()
                    runCatching { track?.pause(); track?.flush(); track?.play() }
                }
                is LiveProtocol.Event.Audio -> {
                    runCatching { playQueue.put(Base64.decode(event.base64Pcm24k, Base64.DEFAULT)) }
                }
                is LiveProtocol.Event.Transcript -> onTranscript(event.text, event.fromUser)
                is LiveProtocol.Event.Calls -> {
                    // Tool alag thread par: action + cursor ka time mile, audio ruke nahi.
                    thread(name = "joyride-live-tool") {
                        for (call in event.calls) {
                            if (stopped) break
                            val result = runCatching { onToolCall(call) }
                                .getOrElse { "error: ${it.message}" }
                            send(LiveProtocol.toolResponse(call.id, call.name, result))
                        }
                    }
                }
                is LiveProtocol.Event.GoAway ->
                    onError("Live session ending soon (${event.timeLeft}) — reconnecting may be needed")
                is LiveProtocol.Event.Failure -> onError("Gemini Live error: ${event.message}")
                is LiveProtocol.Event.Other -> Unit
            }
        }
    }

    private fun send(obj: JSONObject) {
        if (!stopped) ws?.send(obj.toString())
    }

    fun sendFrame(base64Jpeg: String) {
        if (ready) send(LiveProtocol.imageChunk(base64Jpeg))
    }

    fun sendText(text: String) {
        if (ready && text.isNotBlank()) send(LiveProtocol.textInput(text))
    }

    /** Screen elements sirf badalne par bhejo — har frame ke sath bhaari padega. */
    fun sendElements(elements: String) {
        if (ready && elements.isNotBlank())
            send(LiveProtocol.contextInput("[Screen elements, name @ center 0-1000]\n$elements"))
    }

    @SuppressLint("MissingPermission")
    private fun startMic() {
        thread(name = "joyride-live-mic") {
            try {
                val minBuf = AudioRecord.getMinBufferSize(16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, 6400))
                recorder = rec
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    onError("Mic start nahi hua — RECORD_AUDIO permission check karo"); return@thread
                }
                rec.startRecording()
                val buf = ByteArray(3200) // 100ms @16k PCM16
                while (!stopped) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0 && ready) {
                        send(LiveProtocol.audioChunk(
                            Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)))
                    } else if (n < 0) break
                }
            } catch (e: Exception) {
                if (!stopped) onError("Mic error: ${e.message?.take(120)}")
            }
        }
    }

    private fun startPlayer() {
        thread(name = "joyride-live-play") {
            try {
                val minBuf = AudioTrack.getMinBufferSize(24000,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val t = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(24000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(minBuf, 9600))
                    .setTransferMode(AudioTrack.MODE_STREAM).build()
                track = t
                t.play()
                while (!stopped) {
                    val chunk = playQueue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                        ?: continue
                    t.write(chunk, 0, chunk.size)
                }
            } catch (e: Exception) {
                Log.w("Joyride", "live player failed", e)
            }
        }
    }

    fun stop() {
        stopped = true
        runCatching { recorder?.stop() }; runCatching { recorder?.release() }; recorder = null
        runCatching { track?.stop() }; runCatching { track?.release() }; track = null
        ws?.close(); ws = null
    }
}
