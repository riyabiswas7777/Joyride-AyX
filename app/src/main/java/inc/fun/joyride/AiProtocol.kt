package inc.`fun`.joyride

import org.json.JSONArray
import org.json.JSONObject

/** Pure request/response logic for custom AI — unit-tested without a phone. */
object AiProtocol {
    const val MAX_STEPS = 8
    const val SYSTEM = """Tum Joyride AyX ho, phone assistant. User Hindi/Hinglish/English me bolega. Har step par screenshot aur screen ke elements ki list milegi.
Sirf JSON jawab do: {"reply":"छोटा सा जवाब देवनागरी हिंदी में","done":false,"actions":[{"type":"tap","x":250,"y":420}]}
reply hamesha Devanagari Hindi me do kyunki voice engine Hindi bolta hai.
SABSE ZAROORI: app kholna ho to khud screen par dhundho, koi shortcut nahi hai. Elements list me app ka pura naam dikhe to usi element ke center coordinate par tap karo. Milta-julta galat app mat kholo (YouTube aur YouTube Music alag hai, WhatsAyX aur WhatsApp alag hai) — pura naam match karo.
App na dikhe to step-by-step dhundho: dusre app me ho to pehle home jao, home screen par folder dikhe aur app usme ho sakta hai to folder tap karke andar dekho, warna swipe up ({"type":"swipe","x":500,"y":800,"to_x":500,"to_y":300}) karke app drawer kholo aur swipe karke list me dhundho. Drawer me search box dikhe to use tap karke agle step me app ka naam type bhi kar sakte ho.
Har step ke baad nayi screen milegi, dekh ke agla step lo. App khul jaye aur current app wahi ho tabhi done:true rakho. Dhundhne par bhi na mile to done:true aur reply me bolo ki app nahi mila — galat app kabhi mat kholo.
Tap hamesha elements list me diye gaye center coordinate (x,y) par hi karo, apna andaza nahi.
Coordinates 0-1000 scale par (x left->right, y top->bottom).
Action types: tap{x,y}, swipe{x,y,to_x,to_y}, type{text}, back, home, wait{ms}.
Ye agent loop hai: action ke baad naya screenshot milega. Kaam pura ho jaye tabhi "done":true aur actions khali rakho. Kaam baki ho to done:false aur agla action do. Ek step me zyada se zyada 3 actions.
Password/OTP/payment par action mat lo, reply me mana karo aur done:true rakho."""

    fun requestBody(model: String, history: JSONArray, userText: String, jpegBase64: String?,
                    elements: String = ""): JSONObject {
        val text = if (elements.isBlank()) userText
            else "$userText\n\nScreen elements (naam @ center x,y — tap ke liye yahi coordinate use karo):\n$elements"
        val content = JSONArray().put(JSONObject().put("type", "text").put("text", text))
        if (!jpegBase64.isNullOrBlank()) {
            content.put(JSONObject().put("type", "image_url")
                .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$jpegBase64")))
        }
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", SYSTEM))
        for (i in 0 until history.length()) messages.put(history.get(i))
        messages.put(JSONObject().put("role", "user").put("content", content))
        return JSONObject().put("model", model).put("messages", messages).put("temperature", 0.2)
    }

    fun answerText(responseJson: String): String =
        JSONObject(responseJson).getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").optString("content")

    /** Saaf error: HTTP code + provider ka asal message (chhota). */
    fun errorMessage(code: Int, body: String): String {
        val detail = runCatching {
            val obj = JSONObject(body)
            obj.optJSONObject("error")?.optString("message")
                ?: obj.optString("message").ifBlank { null }
        }.getOrNull()?.take(160)
        return if (detail.isNullOrBlank()) "AI error: HTTP $code"
               else "AI error: HTTP $code — $detail"
    }

    data class Parsed(val reply: String, val actions: JSONArray, val done: Boolean = false)

    /** Parse model reply; never throws — plain text becomes reply with no actions. */
    fun parse(raw: String): Parsed {
        val text = raw.trim()
        return runCatching {
            val start = text.indexOf('{'); val end = text.lastIndexOf('}')
            require(start >= 0 && end > start)
            val obj = JSONObject(text.substring(start, end + 1))
            val actions = obj.optJSONArray("actions") ?: JSONArray()
            val clean = JSONArray()
            for (i in 0 until minOf(actions.length(), 3)) {
                val a = actions.optJSONObject(i) ?: continue
                if (a.optString("type") in setOf("tap", "swipe", "type", "back", "home", "wait"))
                    clean.put(a)
            }
            Parsed(obj.optString("reply", text).ifBlank { text }, clean,
                obj.optBoolean("done", clean.length() == 0))
        }.getOrElse { Parsed(text, JSONArray(), true) }
    }

    enum class Loop { CONTINUE, DONE, STOP_MAX }

    /** Agent loop ka faisla: done ya khali action = rukho, max step = rukho, warna agla step. */
    fun loopDecision(parsed: Parsed, step: Int, maxSteps: Int = MAX_STEPS): Loop = when {
        parsed.done || parsed.actions.length() == 0 -> Loop.DONE
        step >= maxSteps -> Loop.STOP_MAX
        else -> Loop.CONTINUE
    }

    /** UI elements ko prompt line me badlo: "- YouTube @ 250,420" */
    fun formatElements(elements: List<Triple<String, Int, Int>>, cap: Int = 60): String =
        elements.take(cap).joinToString("\n") { "- ${it.first} @ ${it.second},${it.third}" }
}
