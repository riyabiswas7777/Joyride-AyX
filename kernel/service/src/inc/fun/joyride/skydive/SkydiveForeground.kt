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
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import android.view.Gravity
import android.view.WindowManager as WM
import inc.`fun`.joyride.AiProtocol
import inc.`fun`.joyride.AiSettings
import inc.`fun`.joyride.GeminiLive
import inc.`fun`.joyride.LiveProtocol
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
    private var live: GeminiLive? = null
    @Volatile private var liveReconnects = 0
    @Volatile private var lastElements = ""
    @Volatile private var liveTranscript = ""
    @Volatile private var busy = false
    @Volatile private var generation = 0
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
            controls?.connected(true)
            MainActivity.update(getString(R.string.listening))
            StartWidget.refresh(this)
            ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            showTypeBox()
            if (AiSettings.liveMode(this)) {
                // Gemini Live: screen share jaisa realtime, Voice Studio nahi chalega.
                controls?.announce("Connecting Gemini Live…")
                startLive()
            } else {
                voice = VoiceStudio(this)
                if (!voice!!.modelReady(AiSettings.voiceFemale(this))) {
                    Toast.makeText(this, "Voice model download nahi hua hai — download ho raha hai, jawab screen par dikhega", Toast.LENGTH_LONG).show()
                    voice!!.ensureModel(AiSettings.voiceFemale(this)) { _, _ -> }
                }
                main.postDelayed({ listen() }, 800)
            }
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

    private fun screenshotJpeg(maxWidth: Int = 540, quality: Int = 70): String? {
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
            var cropped = Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
            if (cropped.width > maxWidth) {
                val h = (cropped.height * maxWidth / cropped.width).coerceAtLeast(1)
                cropped = Bitmap.createScaledBitmap(cropped, maxWidth, h, true)
            }
            val out = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, quality, out)
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w("Joyride", "screenshot failed", e); return null
        } finally { image.close() }
    }

    /**
     * Video read: ~0.7s ke antar par 5 chhote frames, taaki AI video me
     * kya ho raha hai (cut/zoom/text/filter) samajh sake. Ek jaise frame
     * (paused video) dobara nahi bhejte, speed ke liye.
     */
    private fun captureVideoFrames(gen: Int): List<String> {
        val frames = mutableListOf<String>()
        repeat(5) { i ->
            if (stopped || gen != generation) return frames
            if (i > 0) Thread.sleep(700)
            val frame = screenshotJpeg(maxWidth = 360, quality = 55)
            if (!frame.isNullOrBlank() && frame !in frames) frames.add(frame)
        }
        return frames
    }

    /**
     * Type box side me chhota pill: screen/search box dhakta nahi, focus bhi
     * nahi leta jab tak user tap na kare. Drag karke jagah badal sakte ho;
     * tap par chhota type row khulta hai, bhejhne par wapas pill ho jata hai.
     */
    private fun showTypeBox() {
        val wm = ax.getSystemService(WM::class.java) ?: return
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        fun rounded(color: Int) = GradientDrawable().apply {
            setColor(color); cornerRadius = dp(22).toFloat()
        }
        val pill = Button(ax).apply {
            text = "Type"; isAllCaps = false; textSize = 14f
            setTextColor(Color.WHITE); background = rounded(0xe6222222.toInt())
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(dp(10), 0, dp(10), 0); isFocusable = false
        }
        val handle = TextView(ax).apply {
            text = "⋮"; textSize = 20f; gravity = Gravity.CENTER
            setTextColor(0xffaaaaaa.toInt()); isFocusable = false
        }
        val input = EditText(ax).apply {
            hint = "Type a message…"; setTextColor(Color.WHITE)
            setHintTextColor(0xffaaaaaa.toInt()); setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(6), dp(10), dp(6), dp(10)); textSize = 15f; isSingleLine = true
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
        }
        val send = Button(ax).apply {
            text = "Send"; isAllCaps = false; minWidth = 0; minimumWidth = 0
        }
        val close = Button(ax).apply {
            text = "×"; isAllCaps = false; minWidth = 0; minimumWidth = 0
            setPadding(dp(6), 0, dp(6), 0)
        }
        val expandedRow = LinearLayout(ax).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = rounded(0xe6222222.toInt()); visibility = View.GONE
            setPadding(dp(4), dp(2), dp(4), dp(2))
            addView(handle, LinearLayout.LayoutParams(dp(26), dp(44)))
            addView(input, LinearLayout.LayoutParams(dp(175), LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(send, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
            addView(close, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
        }
        val container = LinearLayout(ax).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pill, LinearLayout.LayoutParams(dp(64), dp(44)))
            addView(expandedRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val baseFlags = WM.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WM.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WM.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        val params = WM.LayoutParams(
            WM.LayoutParams.WRAP_CONTENT, WM.LayoutParams.WRAP_CONTENT,
            WM.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            baseFlags or WM.LayoutParams.FLAG_NOT_FOCUSABLE,
            android.graphics.PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screen.width() - dp(72)).coerceAtLeast(0)
            y = (screen.height() * 0.35f).toInt()
            softInputMode = WM.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                WM.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        }
        var pillX = params.x
        var pillY = params.y
        var expanded = false
        fun update() = runCatching { wm.updateViewLayout(container, params) }
        fun collapse() {
            expanded = false
            expandedRow.visibility = View.GONE; pill.visibility = View.VISIBLE
            // Band pill focus nahi lega, taaki AI target app ke field me type kare.
            params.flags = baseFlags or WM.LayoutParams.FLAG_NOT_FOCUSABLE
            params.x = pillX; params.y = pillY
            runCatching {
                ax.getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(input.windowToken, 0)
            }
            input.clearFocus(); update()
        }
        fun expand() {
            expanded = true
            pill.visibility = View.GONE; expandedRow.visibility = View.VISIBLE
            params.flags = baseFlags
            params.x = minOf(pillX, (screen.width() - dp(330)).coerceAtLeast(0))
            params.y = pillY
            update()
            input.requestFocus()
            main.postDelayed({
                runCatching {
                    ax.getSystemService(InputMethodManager::class.java)
                        ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                }
            }, 80)
        }
        fun submit() {
            val text = input.text.toString().trim()
            if (text.isEmpty()) return
            input.setText("")
            collapse()
            recognizer?.cancel()
            if (live != null) live?.sendText(text) else ask(text)
        }
        send.setOnClickListener { submit() }
        close.setOnClickListener { collapse() }
        input.setOnEditorActionListener { _, _, _ -> submit(); true }
        container.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE && expanded &&
                input.text.isNullOrBlank()) collapse()
            false
        }
        // Pill/handle drag: thoda move = jagah badlo, bina move tap = kholo.
        fun dragListener(openOnTap: Boolean): View.OnTouchListener {
            var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
            return View.OnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX; downY = event.rawY
                        startX = params.x; startY = params.y; moved = false; true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downX; val dy = event.rawY - downY
                        if (kotlin.math.abs(dx) > dp(8) || kotlin.math.abs(dy) > dp(8)) {
                            moved = true
                            val width = if (expanded) dp(330) else dp(64)
                            params.x = (startX + dx.toInt())
                                .coerceIn(0, (screen.width() - width).coerceAtLeast(0))
                            params.y = (startY + dy.toInt())
                                .coerceIn(0, (screen.height() - dp(52)).coerceAtLeast(0))
                            pillX = params.x; pillY = params.y
                            update()
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> { if (openOnTap && !moved) expand(); true }
                    MotionEvent.ACTION_CANCEL -> true
                    else -> false
                }
            }
        }
        pill.setOnTouchListener(dragListener(openOnTap = true))
        handle.setOnTouchListener(dragListener(openOnTap = false))
        runCatching { wm.addView(container, params); typeBox = container }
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

    /**
     * Gemini Live session: mic + screen frame ~1fps realtime jata hai,
     * jawab voice me aata hai, toolCall par cursor dikha ke action hota hai.
     * Socket band ho to ek baar khud reconnect, error header me English me.
     */
    private fun startLive() {
        if (stopped) return
        val session = GeminiLive(
            apiKey = AiSettings.apiKey(this),
            model = AiSettings.liveModel(this),
            onReady = {
                main.post { controls?.announce("Gemini Live connected — speak now") }
                lastElements = ""
                liveFrameLoop()
            },
            onTranscript = { text, fromUser ->
                if (!fromUser && text.isNotBlank()) {
                    // Transcript tukdo me aata hai: jod ke header me dikhao.
                    liveTranscript = (liveTranscript + text).takeLast(160)
                    val shown = liveTranscript.trim().takeLast(90)
                    main.post { controls?.announce(shown) }
                }
            },
            onToolCall = { call -> executeLiveTool(call) },
            onError = { msg -> main.post { controls?.announce(msg.take(90)) } },
            onClosed = { reason ->
                if (!stopped && liveReconnects < 1) {
                    liveReconnects++
                    // Purana session pura band karo, warna mic/player thread ladenge.
                    val old = live; live = null; old?.stop()
                    main.post {
                        controls?.announce("Live disconnected — reconnecting…")
                        main.postDelayed({ if (!stopped) startLive() }, 1000)
                    }
                } else if (!stopped) {
                    main.post {
                        controls?.announce(reason.take(90))
                        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
        live = session
        session.start()
    }

    /** Screen frame ~1fps; elements sirf screen badalne par (bhaari na pade). */
    private fun liveFrameLoop() {
        val session = live ?: return
        thread(name = "joyride-live-frames") {
            while (!stopped && live === session) {
                // Side pill chhota hai, har frame chhupane se flicker hoga — rehne do.
                val frame = screenshotJpeg(maxWidth = 540, quality = 70)
                if (!frame.isNullOrBlank()) session.sendFrame(frame)
                val elements = runCatching { uiElements("") }.getOrDefault("")
                if (elements.isNotBlank() && elements != lastElements) {
                    lastElements = elements
                    session.sendElements(elements)
                }
                Thread.sleep(940)
            }
        }
    }

    /** Tool call -> wahi cursor/gesture engine, fir toolResponse ke liye result. */
    private fun executeLiveTool(call: LiveProtocol.ToolCall): String {
        val action = LiveProtocol.actionJson(call)
            ?: return "unknown tool ${call.name}"
        main.post { controls?.announce("Doing: ${call.name}") }
        runActionsSync(JSONArray().put(action), generation)
        Thread.sleep(350)
        // Action ke baad fresh elements turant bhejo taaki agla step sahi ho.
        val elements = runCatching { uiElements("") }.getOrDefault("")
        if (elements.isNotBlank() && elements != lastElements) {
            lastElements = elements
            live?.sendElements(elements)
        }
        return "done"
    }

    /** Agent loop: har step naya screenshot + UI tree, jab tak done ya max 8 step. */
    private fun ask(userText: String) {
        if (stopped) return
        val gen = ++generation
        busy = true
        recognizer?.cancel()
        controls?.announce("Working…")
        main.post { controls?.thinking() }
        MainActivity.update(getString(R.string.working))
        val videoTask = AiProtocol.isVideoTask(userText)
        thread(name = "joyride-ai") {
            var note = ""
            var finalReply: String? = null
            var finalHeader = "Working…"
            var step = 0
            while (step < AiProtocol.MAX_STEPS && !stopped && gen == generation) {
                step++
                val prompt = if (step == 1) userText
                    else "Task: $userText\nStep $step$note. Check the fresh screen and elements. " +
                        (if (videoTask) "Continue the same video edit plan in the editor on screen; " +
                            "if a needed tool is not visible, say so with done:true, never guess-tap. " else "") +
                        "If complete, done:true with no actions; otherwise give only the next action."
                val parsed = try {
                    // Video frames sirf pehle step par; baad ke step editor screen single shot.
                    AiProtocol.parse(callAi(prompt, gen, videoFrames = videoTask && step == 1))
                } catch (e: Exception) {
                    if (gen != generation) break
                    Log.w("Joyride", "AI call failed", e)
                    finalReply = e.message ?: "AI error"
                    finalHeader = "Something went wrong"
                    main.post { Toast.makeText(this, finalReply, Toast.LENGTH_LONG).show() }
                    break
                }
                if (gen != generation || stopped) break
                main.post { controls?.announce(parsed.header) }
                when (AiProtocol.loopDecision(parsed, step)) {
                    AiProtocol.Loop.DONE -> { finalReply = parsed.reply; finalHeader = parsed.header; break }
                    AiProtocol.Loop.STOP_MAX -> {
                        runActionsSync(parsed.actions, gen)
                        finalReply = parsed.reply; finalHeader = parsed.header; break
                    }
                    AiProtocol.Loop.CONTINUE -> {
                        runActionsSync(parsed.actions, gen)
                        note = "."
                        Thread.sleep(200)
                    }
                }
            }
            if (gen == generation && !stopped) {
                val reply = finalReply ?: "काम पूरा नहीं हो पाया। फिर से बोलो।"
                history.put(JSONObject().put("role", "user").put("content", userText))
                history.put(JSONObject().put("role", "assistant").put("content", reply))
                while (history.length() > 4) history.remove(0)
                main.post {
                    controls?.announce(finalHeader)
                    busy = false
                    val v = voice
                    if (v != null) v.speak(reply) { main.post { listen() } } else listen()
                }
            }
        }
    }

    private fun callAi(userText: String, gen: Int, videoFrames: Boolean = false): String {
        // Type box screenshot me na aaye: capture se pehle chhupao, turant wapas.
        if (videoFrames) main.post { controls?.announce("Reading video…") }
        main.post { typeBox?.visibility = android.view.View.INVISIBLE }
        Thread.sleep(80)
        val frames = if (videoFrames) captureVideoFrames(gen)
            else listOfNotNull(screenshotJpeg())
        main.post { typeBox?.visibility = android.view.View.VISIBLE }
        if (gen != generation || stopped) throw IllegalStateException("cancelled")
        val elements = uiElements(userText)
        val url = URL("${AiSettings.baseUrl(this)}/chat/completions")
        val body = AiProtocol.requestBody(AiSettings.model(this), history, userText, frames, elements)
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
    private fun uiElements(userText: String): String {
        val root = ax.rootInActiveWindow ?: return ""
        val out = mutableListOf<Pair<Int, Triple<String, Int, Int>>>()
        val seen = HashSet<String>()
        var visited = 0
        // Mic galti rokne ke liye mic element prompt me hi mat do, jab tak user khud na bole.
        val micAllowed = Regex("\\b(mic|microphone|voice search)\\b")
            .containsMatchIn(userText.lowercase())
        val sw = screen.width().coerceAtLeast(1); val sh = screen.height().coerceAtLeast(1)
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 24 || out.size >= 160 || ++visited > 600) return
            val label = (node.text?.toString()?.trim().takeIf { !it.isNullOrBlank() }
                ?: node.contentDescription?.toString()?.trim().orEmpty())
            val lower = label.lowercase()
            val isMic = lower.contains("voice search") || lower.contains("microphone") ||
                Regex("\\bmic\\b").containsMatchIn(lower)
            if (node.isVisibleToUser && label.isNotBlank() && label.length <= 48 &&
                node.packageName?.toString() != packageName && (micAllowed || !isMic) &&
                label !in setOf("Type", "Send", "Type a message…", "×", "⋮")) {
                val r = Rect(); node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    val cx = (r.centerX() * 1000 / sw).coerceIn(0, 1000)
                    val cy = (r.centerY() * 1000 / sh).coerceIn(0, 1000)
                    val kind = when {
                        node.isEditable -> "type-box"
                        node.isClickable -> "clickable"
                        else -> "text"
                    }
                    val line = "$label [$kind]"
                    if (seen.add("$line@$cx,$cy")) out.add((when { node.isEditable -> 0; node.isClickable -> 1; else -> 2 }) to Triple(line, cx, cy))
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

    private fun runActionsSync(actions: JSONArray, gen: Int) {
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post { runActions(actions, 0, gen) { latch.countDown() } }
        latch.await(20, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun runActions(actions: JSONArray, index: Int, gen: Int, done: () -> Unit) {
        if (stopped || gen != generation || index >= actions.length()) return done()
        val a = actions.optJSONObject(index) ?: return runActions(actions, index + 1, gen, done)
        val next = { main.postDelayed({ runActions(actions, index + 1, gen, done) }, 250) }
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
        live?.stop(); live = null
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
