package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.graphics.Color
import android.view.Gravity
import android.view.WindowManager as WM
import inc.`fun`.joyride.AiProtocol
import inc.`fun`.joyride.AiSettings
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import inc.`fun`.joyride.VoiceStudio
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Joyride AyX custom-AI session (ChatGPT/Skydive removed):
 * mic speech (hi-IN STT) -> screenshot + text -> OpenAI-compatible vision
 * chat completions -> reply spoken (Voice Studio) + action JSON executed
 * through the existing accessibility gesture engine.
 */
class SkydiveForeground : Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }
    private val main = Handler(Looper.getMainLooper())
    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var recognizer: SpeechRecognizer? = null
    private var voice: VoiceStudio? = null
    @Volatile private var busy = false
    @Volatile private var stopped = false
    private var typeBox: LinearLayout? = null
    private val history = JSONArray()
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = end("Screen locked")
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end(); stopSelf(); return START_NOT_STICKY }
        if (active != null) return START_NOT_STICKY
        val data = intent?.getParcelableExtra("projection", Intent::class.java)
        val access = SkydiveWindows.instance
        if (access == null || data == null) { stopSelf(); return START_NOT_STICKY }
        if (!AiSettings.configured(this)) {
            Toast.makeText(this, "Pehle AI Settings me API key dalo", Toast.LENGTH_LONG).show()
            stopSelf(); return START_NOT_STICKY
        }
        ax = access
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("session",
            getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0,
            Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "session")
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active))
            .setContentText("Tap to stop").setContentIntent(stop).setOngoing(true).build()
        startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        current.value = this
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(ax, 4000)
            gesture = SkydiveGesture(ax, screen, controls!!, 5000)
            val mpm = getSystemService(MediaProjectionManager::class.java)!!
            projection = mpm.getMediaProjection(Activity.RESULT_OK, data)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { main.post { end("Screen sharing band ho gayi") } }
            }, main)
            startCapture()
            voice = VoiceStudio(this)
            controls?.connected(true)
            MainActivity.update(getString(R.string.listening))
            StartWidget.refresh(this)
            ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            showTypeBox()
            main.postDelayed({ listen() }, 800)
            main.postDelayed({ end(getString(R.string.pill_timeout), timedOut = true) }, 10 * 60_000L)
        } catch (e: Exception) {
            Log.w("Joyride", "start failed", e)
            end("Session start nahi hua. App access check karke dobara try karo.")
        }
        return START_NOT_STICKY
    }

    private fun startCapture() {
        val w = 540
        val h = (540f * screen.height() / screen.width()).toInt().coerceAtLeast(320)
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        display = projection?.createVirtualDisplay("joyride-ayx", w, h,
            resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, main)
    }

    private fun screenshotJpeg(): String? {
        val image = reader?.acquireLatestImage() ?: return null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val bitmap = Bitmap.createBitmap(image.width + rowPadding / pixelStride,
                image.height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
            val out = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, 70, out)
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w("Joyride", "screenshot failed", e); return null
        } finally { image.close() }
    }

    /** Type box overlay: type karke bhejo, wahi AI loop chalega jo voice wala hai. */
    private fun showTypeBox() {
        val wm = ax.getSystemService(WM::class.java) ?: return
        val input = EditText(ax).apply {
            hint = "Type karo…"; setTextColor(Color.WHITE); setHintTextColor(0xffaaaaaa.toInt())
            setBackgroundColor(0xdd222222.toInt()); setPadding(32, 24, 32, 24); textSize = 16f
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
        }
        val send = Button(ax).apply { text = "Bhejo"; isAllCaps = false }
        val row = LinearLayout(ax).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(send)
        }
        fun submit() {
            val text = input.text.toString().trim()
            if (text.isEmpty() || busy) return
            input.setText("")
            recognizer?.cancel()
            ask(text)
        }
        send.setOnClickListener { submit() }
        input.setOnEditorActionListener { _, _, _ -> submit(); true }
        val params = WM.LayoutParams(
            WM.LayoutParams.MATCH_PARENT, WM.LayoutParams.WRAP_CONTENT,
            WM.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WM.LayoutParams.FLAG_NOT_TOUCH_MODAL or WM.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            android.graphics.PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.BOTTOM
            softInputMode = WM.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WM.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        }
        runCatching { wm.addView(row, params); typeBox = row }
            .onFailure { Log.w("Joyride", "type box overlay failed", it) }
    }

    fun observe() { /* target tracking not needed for custom-AI loop */ }
    fun interruptInput() { gesture?.cancel() }

    private fun listen() {
        if (stopped || busy || active !== this) return
        main.post {
            if (stopped || busy) return@post
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                end("Is phone me speech recognition nahi hai"); return@post
            }
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onResults(results: Bundle?) {
                        val text = results?.getStringArrayList(
                            SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        if (text.isBlank()) listen() else ask(text)
                    }
                    override fun onError(error: Int) {
                        if (!stopped && !busy) main.postDelayed({ listen() }, 600)
                    }
                    override fun onReadyForSpeech(p: Bundle?) {
                        MainActivity.update(getString(R.string.listening))
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(r: Float) {}
                    override fun onBufferReceived(b: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(p: Bundle?) {}
                    override fun onEvent(t: Int, p: Bundle?) {}
                })
                startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                })
            }
        }
    }

    private fun ask(userText: String) {
        if (busy || stopped) return
        busy = true
        MainActivity.update(getString(R.string.working))
        thread(name = "joyride-ai") {
            val reply = runCatching { callAi(userText) }
                .getOrElse { e ->
                    Log.w("Joyride", "AI call failed", e)
                    "AI se jawab nahi aaya. Settings me base URL, model aur API key check karo."
                }
            main.post { handleReply(reply) }
        }
    }

    private fun callAi(userText: String): String {
        val url = URL("${AiSettings.baseUrl(this)}/chat/completions")
        val body = AiProtocol.requestBody(AiSettings.model(this), history, userText, screenshotJpeg())
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000; readTimeout = 90_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer ${AiSettings.apiKey(this@SkydiveForeground)}")
            doOutput = true
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        if (code !in 200..299) throw IllegalStateException("HTTP $code")
        val answer = AiProtocol.answerText(text)
        history.put(JSONObject().put("role", "user").put("content", userText))
        history.put(JSONObject().put("role", "assistant").put("content", answer))
        while (history.length() > 12) history.remove(0)
        return answer
    }

    private fun handleReply(raw: String) {
        if (stopped) return
        val parsed = AiProtocol.parse(raw)
        controls?.announce(parsed.reply.take(120))
        runActions(parsed.actions, 0) {
            busy = false
            if (!stopped) voice?.speak(parsed.reply) { main.post { listen() } }
        }
    }

    private fun runActions(actions: JSONArray, index: Int, done: () -> Unit) {
        if (stopped || index >= actions.length() || index >= 5) return done()
        val a = actions.optJSONObject(index) ?: return runActions(actions, index + 1, done)
        val next = { main.postDelayed({ runActions(actions, index + 1, done) }, 700) }
        when (a.optString("type")) {
            "tap" -> gesture?.apply("click",
                JSONObject().put("x", a.optInt("x")).put("y", a.optInt("y")), 1000, 1000) { next() }
                ?: next()
            "swipe" -> gesture?.apply("drag",
                JSONObject().put("x", a.optInt("x")).put("y", a.optInt("y"))
                    .put("to_x", a.optInt("to_x")).put("to_y", a.optInt("to_y")), 1000, 1000) { next() }
                ?: next()
            "type" -> { typeText(a.optString("text")); next() }
            "back" -> { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); next() }
            "home" -> { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); next() }
            "wait" -> main.postDelayed({ runActions(actions, index + 1, done) },
                a.optLong("ms", 1000).coerceIn(200, 5000))
            else -> next()
        }
    }

    private fun typeText(text: String) {
        if (text.isBlank()) return
        val root = ax.rootInActiveWindow ?: return
        val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        if (field.isPassword) return
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun end(reason: String? = null, timedOut: Boolean = false) {
        if (active !== this) return
        stopped = true
        current.value = null
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        runCatching { unregisterReceiver(locked) }
        typeBox?.let { runCatching { ax.getSystemService(WM::class.java)?.removeView(it) } }
        typeBox = null
        recognizer?.destroy(); recognizer = null
        voice?.shutdown(); voice = null
        display?.release(); display = null
        reader?.close(); reader = null
        projection?.stop(); projection = null
        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (_: RuntimeException) { false }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        MainActivity.update(reason.orEmpty())
        if (reason != null && !pillShown) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { end(); super.onDestroy() }
}
