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
    @Volatile private var generation = 0
    @Volatile private var appNotFound: String? = null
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
            if (!voice!!.modelReady(AiSettings.voiceFemale(this))) {
                Toast.makeText(this, "Voice model download nahi hua hai — download ho raha hai, jawab screen par dikhega", Toast.LENGTH_LONG).show()
                voice!!.ensureModel(AiSettings.voiceFemale(this)) { _, _ -> }
            }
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
        val w = 720
        val h = (720f * screen.height() / screen.width()).toInt().coerceAtLeast(320)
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
            cropped.compress(Bitmap.CompressFormat.JPEG, 80, out)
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
            if (text.isEmpty()) return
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

    /** Agent loop: har step naya screenshot + UI tree, jab tak done ya max 8 step. */
    private fun ask(userText: String) {
        if (stopped) return
        val gen = ++generation
        busy = true
        recognizer?.cancel()
        controls?.announce("काम कर रहा हूं…")
        main.post { controls?.thinking() }
        MainActivity.update(getString(R.string.working))
        thread(name = "joyride-ai") {
            var note = ""
            var finalReply: String? = null
            var step = 0
            while (step < AiProtocol.MAX_STEPS && !stopped && gen == generation) {
                step++
                val prompt = if (step == 1) userText
                    else "User ka kaam: $userText\nStep $step: pichla action ho gaya$note. Naya screenshot aur elements dekho — kaam pura hua to done:true actions khali, baki hai to agla action do. App kholna ho to open_app hi use karo."
                val parsed = try {
                    AiProtocol.parse(callAi(prompt, gen))
                } catch (e: Exception) {
                    if (gen != generation) break
                    Log.w("Joyride", "AI call failed", e)
                    finalReply = e.message ?: "AI error"
                    main.post { Toast.makeText(this, finalReply, Toast.LENGTH_LONG).show() }
                    break
                }
                if (gen != generation || stopped) break
                main.post { controls?.announce(parsed.reply.take(120)) }
                when (AiProtocol.loopDecision(parsed, step)) {
                    AiProtocol.Loop.DONE -> { finalReply = parsed.reply; break }
                    AiProtocol.Loop.STOP_MAX -> {
                        runActionsSync(parsed.actions, gen)
                        finalReply = parsed.reply; break
                    }
                    AiProtocol.Loop.CONTINUE -> {
                        appNotFound = null
                        runActionsSync(parsed.actions, gen)
                        appNotFound?.let { name ->
                            finalReply = "$name ऐप नहीं मिला। नाम सही बोलकर फिर कोशिश करो।"
                        }
                        if (finalReply != null) break
                        note = "."
                        Thread.sleep(350)
                    }
                }
            }
            if (gen == generation && !stopped) {
                val reply = finalReply ?: "काम पूरा नहीं हो पाया। फिर से बोलो।"
                history.put(JSONObject().put("role", "user").put("content", userText))
                history.put(JSONObject().put("role", "assistant").put("content", reply))
                while (history.length() > 8) history.remove(0)
                main.post {
                    controls?.announce(reply.take(160))
                    busy = false
                    val v = voice
                    if (v != null) v.speak(reply) { main.post { listen() } } else listen()
                }
            }
        }
    }

    private fun callAi(userText: String, gen: Int): String {
        // Type box screenshot me na aaye: capture se pehle chhupao, turant wapas.
        main.post { typeBox?.visibility = android.view.View.INVISIBLE }
        Thread.sleep(120)
        val shot = screenshotJpeg()
        main.post { typeBox?.visibility = android.view.View.VISIBLE }
        val elements = uiElements()
        val url = URL("${AiSettings.baseUrl(this)}/chat/completions")
        val body = AiProtocol.requestBody(AiSettings.model(this), history, userText, shot, elements)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000; readTimeout = 45_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer ${AiSettings.apiKey(this@SkydiveForeground)}")
            doOutput = true
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        if (code !in 200..299) throw IllegalStateException(AiProtocol.errorMessage(code, text))
        return AiProtocol.answerText(text)
    }

    /** Backend screen read: current app + har visible element text/type/clickable/bounds. */
    private fun uiElements(): String {
        val root = ax.rootInActiveWindow ?: return ""
        val out = mutableListOf<Pair<Int, Triple<String, Int, Int>>>()
        val seen = HashSet<String>()
        val sw = screen.width().coerceAtLeast(1); val sh = screen.height().coerceAtLeast(1)
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 24 || out.size >= 60) return
            val label = (node.text?.toString()?.trim().takeIf { !it.isNullOrBlank() }
                ?: node.contentDescription?.toString()?.trim().orEmpty())
            if (node.isVisibleToUser && label.isNotBlank() && label.length <= 60 &&
                node.packageName?.toString() != packageName &&
                label != "Type karo…" && label != "Bhejo") {
                val r = Rect(); node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    val cx = (r.centerX() * 1000 / sw).coerceIn(0, 1000)
                    val cy = (r.centerY() * 1000 / sh).coerceIn(0, 1000)
                    val kind = when {
                        node.isClickable -> "clickable"
                        node.isEditable -> "type-box"
                        else -> "text"
                    }
                    val line = "$label [$kind]"
                    if (seen.add("$line@$cx,$cy")) out.add((if (node.isClickable || node.isEditable) 0 else 1) to Triple(line, cx, cy))
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)
        val pkg = root.packageName?.toString().orEmpty()
        val appLabel = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        return "Current app: $appLabel ($pkg)\n" + AiProtocol.formatElements(out.sortedBy { it.first }.map { it.second })
    }

    /** Naam se seedha app kholo — icon tap ka andaza bilkul nahi, galat app kabhi nahi. */
    private fun openApp(name: String): Boolean {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != packageName }
        val labels = apps.map { it.loadLabel(packageManager).toString() }
        val idx = AiProtocol.matchApp(name, labels)
        if (idx < 0) { appNotFound = name; return false }
        val info = apps[idx].activityInfo
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(info.packageName, info.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching { startActivity(launch); true }.getOrElse { appNotFound = name; false }
    }

    private fun runActionsSync(actions: JSONArray, gen: Int) {
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post { runActions(actions, 0, gen) { latch.countDown() } }
        latch.await(20, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun runActions(actions: JSONArray, index: Int, gen: Int, done: () -> Unit) {
        if (stopped || gen != generation || index >= actions.length()) return done()
        val a = actions.optJSONObject(index) ?: return runActions(actions, index + 1, gen, done)
        val next = { main.postDelayed({ runActions(actions, index + 1, gen, done) }, 350) }
        when (a.optString("type")) {
            "open_app" -> {
                val ok = openApp(a.optString("name"))
                main.postDelayed({ runActions(actions, index + 1, gen, done) }, if (ok) 1200 else 200)
            }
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
            "wait" -> main.postDelayed({ runActions(actions, index + 1, gen, done) },
                a.optLong("ms", 800).coerceIn(100, 3000))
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
