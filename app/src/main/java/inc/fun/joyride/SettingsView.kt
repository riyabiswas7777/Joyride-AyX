package inc.`fun`.joyride

import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*

/** Custom AI settings + Voice Studio pack screen (programmatic, dark). */
class SettingsView(context: Context, private val back: () -> Unit) : ScrollView(context) {
    private val voice = VoiceStudio(context)
    private val base = field("Base URL", AiSettings.baseUrl(context))
    private val model = field("Model", AiSettings.model(context))
    private val key = field("API key (device par secure save hogi)",
        if (AiSettings.apiKey(context).isBlank()) "" else "•••••••• saved — badalne ke liye naya dalo").apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        if (AiSettings.apiKey(context).isNotBlank()) setText("")
    }
    private var live = AiSettings.liveMode(context)
    private val liveModel = field("Gemini Live model", AiSettings.liveModel(context))
    private var female = AiSettings.voiceFemale(context)
    private var speed = AiSettings.speed(context)
    private var pitch = AiSettings.pitch(context).takeIf { it > 0f } ?: if (female) 1.15f else 0.85f
    private val status = label("")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun label(text: String, size: Float = 16f, bold: Boolean = false) = TextView(context).apply {
        this.text = text; textSize = size; setTextColor(Color.WHITE)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, dp(14), 0, dp(6))
    }
    private fun field(hint: String, value: String) = EditText(context).apply {
        this.hint = hint; setText(value); setTextColor(Color.WHITE)
        setHintTextColor(0xff888888.toInt()); textSize = 16f
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        setSingleLine(true)
    }
    private fun button(text: String, click: () -> Unit) = Button(context).apply {
        this.text = text; isAllCaps = false; textSize = 17f
        setOnClickListener { click() }
    }

    init {
        AiSettings.init(context)
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(40))
        }
        addView(col, MATCH_PARENT, WRAP_CONTENT)
        col.addView(label("Custom AI Settings", 26f, true))
        col.addView(label("ChatGPT nahi chahiye. Gemini, OpenRouter, imayx.in ya koi bhi OpenAI-compatible AI chalega.", 15f))

        col.addView(label("Mode", 18f, true))
        val modeGroup = RadioGroup(context).apply { orientation = RadioGroup.VERTICAL }
        val liveBtn = RadioButton(context).apply {
            text = "Gemini Live (fast screen share) — sirf Gemini API key chahiye"
            setTextColor(Color.WHITE); isChecked = live
        }
        val httpBtn = RadioButton(context).apply {
            text = "Custom AI HTTP (purana mode)"
            setTextColor(Color.WHITE); isChecked = !live
        }
        modeGroup.addView(liveBtn); modeGroup.addView(httpBtn)
        modeGroup.setOnCheckedChangeListener { _, id -> live = id == liveBtn.id }
        col.addView(modeGroup, MATCH_PARENT, WRAP_CONTENT)
        col.addView(label("Gemini Live model (galat ho to yaha badal do)"))
        col.addView(liveModel, MATCH_PARENT, WRAP_CONTENT)
        col.addView(label("Live mode me Gemini apni voice bolega — Voice Studio istemal nahi hoga. " +
            "Screen frame + mic realtime jayega, isliye jawab fast aayega. " +
            "Live session ki time limit hoti hai; band ho to ek baar khud reconnect hoga.", 13f))

        col.addView(label("Provider", 18f, true))
        val spinner = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                AiSettings.presets.map { it.name })
            setSelection(AiSettings.presetIndex)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                    val preset = AiSettings.presets[pos]
                    if (preset.baseUrl.isNotBlank()) base.setText(preset.baseUrl)
                    if (preset.model.isNotBlank()) model.setText(preset.model)
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        col.addView(spinner, MATCH_PARENT, WRAP_CONTENT)
        col.addView(label("Base URL")); col.addView(base, MATCH_PARENT, WRAP_CONTENT)
        col.addView(label("Model")); col.addView(model, MATCH_PARENT, WRAP_CONTENT)
        col.addView(label("API key")); col.addView(key, MATCH_PARENT, WRAP_CONTENT)

        col.addView(label("Voice Studio — Hindi", 22f, true))
        val group = RadioGroup(context).apply { orientation = RadioGroup.HORIZONTAL }
        val femaleBtn = RadioButton(context).apply {
            text = "Hindi Soft Female"; setTextColor(Color.WHITE); isChecked = female
        }
        val maleBtn = RadioButton(context).apply {
            text = "Hindi Soft Male"; setTextColor(Color.WHITE); isChecked = !female
        }
        group.addView(femaleBtn); group.addView(maleBtn)
        group.setOnCheckedChangeListener { _, id ->
            female = id == femaleBtn.id
            pitch = if (female) 1.15f else 0.85f
        }
        col.addView(group, MATCH_PARENT, WRAP_CONTENT)

        col.addView(label("Speed"))
        col.addView(SeekBar(context).apply {
            max = 60; progress = ((speed - 0.7f) * 100).toInt().coerceIn(0, 60)
            setOnSeekBarChangeListener(simple { speed = 0.7f + it / 100f })
        }, MATCH_PARENT, WRAP_CONTENT)

        col.addView(button("▶  Voice preview suno (pehli baar ~67MB download)") {
            save(spinner.selectedItemPosition)
            status.text = "Voice taiyaar ho rahi hai…"
            voice.preview(progress = { pct -> status.text = "Voice download ho rahi hai… $pct%" }) { ok, msg ->
                status.text = msg
            }
        }, MATCH_PARENT, WRAP_CONTENT)
        col.addView(label("Voice engine: sherpa-onnx + Piper Hindi (open-source, phone par offline). Google TTS use nahi hota.", 13f))
        col.addView(button("AI Test karo (key/model check)") {
            save(spinner.selectedItemPosition)
            status.setTextColor(Color.WHITE); status.text = "AI test ho raha hai…"
            kotlin.concurrent.thread {
                val result = runCatching {
                    if (live) {
                        // Live test: Gemini key sahi hai + model list me hai ya nahi.
                        val url = java.net.URL("https://generativelanguage.googleapis.com" +
                            "/v1beta/models?key=${AiSettings.apiKey(context)}")
                        val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                            connectTimeout = 10_000; readTimeout = 20_000
                        }
                        val code = conn.responseCode
                        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                            ?.bufferedReader()?.readText().orEmpty()
                        return@runCatching when {
                            code !in 200..299 -> AiProtocol.errorMessage(code, text)
                            text.contains(AiSettings.liveModel(context)) ->
                                "Gemini Live taiyaar hai ✓ key + model dono sahi"
                            else -> "Key sahi hai ✓ par model list me nahi mila: " +
                                "${AiSettings.liveModel(context)} — naam check karo"
                        }
                    }
                    val url = java.net.URL("${AiSettings.baseUrl(context)}/chat/completions")
                    val body = org.json.JSONObject()
                        .put("model", AiSettings.model(context))
                        .put("messages", org.json.JSONArray().put(
                            org.json.JSONObject().put("role", "user").put("content", "hi")))
                    val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = "POST"; connectTimeout = 10_000; readTimeout = 30_000
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("Authorization", "Bearer ${AiSettings.apiKey(context)}")
                        doOutput = true
                    }
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader()?.readText().orEmpty()
                    if (code in 200..299) "AI chal raha hai ✓ (HTTP $code)"
                    else AiProtocol.errorMessage(code, text)
                }.getOrElse { "AI test fail: ${it.message}" }
                post {
                    status.text = result
                    status.setTextColor(if (result.contains("✓")) 0xff4caf50.toInt() else 0xfff44336.toInt())
                }
            }
        }, MATCH_PARENT, WRAP_CONTENT)
        col.addView(button("Save karo") {
            save(spinner.selectedItemPosition)
            status.text = if (AiSettings.configured(context)) "Save ho gaya ✓ Ab Start dabao."
                else if (live) "Gemini API key aur Live model dalo."
                else "Base URL, model aur API key teeno dalo."
        }, MATCH_PARENT, WRAP_CONTENT)
        col.addView(button("← Wapas") { back() }, MATCH_PARENT, WRAP_CONTENT)
        col.addView(status)
        col.addView(label("Original Joyride by fun.inc (MIT). Joyride AyX — custom AI fork, OpenAI se affiliated nahi.", 13f))
    }

    private fun simple(change: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = change(p)
        override fun onStartTrackingTouch(s: SeekBar?) {}
        override fun onStopTrackingTouch(s: SeekBar?) {}
    }

    private fun save(preset: Int) {
        AiSettings.save(context, preset,
            base.text.toString(), model.text.toString(), key.text.toString(), female, speed, pitch)
        AiSettings.saveLive(context, live, liveModel.text.toString())
    }

    override fun onDetachedFromWindow() { voice.shutdown(); super.onDetachedFromWindow() }
}
