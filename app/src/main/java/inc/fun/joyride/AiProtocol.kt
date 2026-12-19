package inc.`fun`.joyride

import org.json.JSONArray
import org.json.JSONObject

/** Pure request/response logic for custom AI — unit-tested without a phone. */
object AiProtocol {
    const val MAX_STEPS = 8
    const val SYSTEM = """You are Joyride AyX, a phone assistant. The user may speak Hindi, Hinglish, or English. Each step gives a screenshot and screen elements.
Reply with ONLY JSON: {"header":"Searching Zack Knight on YouTube","reply":"छोटा जवाब देवनागरी हिंदी में","done":false,"actions":[{"type":"tap","x":250,"y":420}]}
header is a short ENGLISH status shown on screen. reply is spoken, so keep it in Devanagari Hindi. Coordinates are 0-1000; tap only the center coordinates from the elements list, never guess.
Find apps yourself on screen: tap the exact full app name (YouTube is not YouTube Music; WhatsAyX is not WhatsApp). If absent, go home, check a likely folder, or swipe up to the app drawer and swipe/search there. Done only when the requested app is current; if not found, say so and never open a similar app.
For search, tap the center of the text/search field marked [type-box], then use type in the focused field. Never tap a mic or voice-search icon unless the user explicitly asks for voice search. If a permission dialog appears, tap Don't allow or use back; never tap Allow, While using the app, or Only this time.
Actions: tap{x,y}, swipe{x,y,to_x,to_y}, type{text}, back, home, wait{ms}; max 3 per step. You get a fresh screen after actions. done:true with no actions only when finished. Never act on password/OTP/payment screens; refuse in reply with done:true.
Video edit task: you may receive several frames of a video in order (frame 1 first). Read them together: what happens, cuts, zoom, on-screen text, filter/color, speed. First put the edit plan in header in short English (for example "Plan: trim start, add text, warm filter"), then do that same edit step by step in the editor app open on screen, using only elements that are visible (trim, split, text, filter, transition). After each action you get a fresh editor screen; continue until the edit matches the plan. If a needed tool is not visible in the editor, say so clearly in reply with done:true; never guess-tap. If frames show a paused/static video, say the video looks paused and ask the user to play it."""

    /** Video/edit wali baat hai ya nahi — sirf tab multi-frame bhejo, warna single screenshot. */
    fun isVideoTask(userText: String): Boolean {
        val t = " ${userText.lowercase()} "
        val editor = listOf("capcut", "inshot", "kinemaster", "alight motion", "vn editor",
            "video editor", "editor app")
        if (editor.any { t.contains(it) }) return true
        val editWords = listOf("edit", "editing", "trim", "split", "transition",
            "filter laga", "text laga", "reel bana", "video bana", "video read",
            "video dekh", "video dekho", "video ko dekh", "same edit", "aisa edit",
            "jaisa edit", "waisa edit", "edit kar", "edit karo", "edit kr", "cut kar",
            "zoom kar")
        if (editWords.any { t.contains(it) }) return true
        // "video" akela (jaise "video songs search karo") video task nahi hai.
        return t.contains("video") && listOf("dekh", "read", "same", "aisa", "jaisa",
            "waisa", "bana", "edit").any { t.contains(it) }
    }

    fun requestBody(model: String, history: JSONArray, userText: String, jpegBase64: String?,
                    elements: String = ""): JSONObject =
        requestBody(model, history, userText,
            listOfNotNull(jpegBase64?.takeIf { it.isNotBlank() }), elements)

    /** Multi-frame: video ke frames order me, max 6. Single frame = normal screenshot. */
    fun requestBody(model: String, history: JSONArray, userText: String, frames: List<String>,
                    elements: String = ""): JSONObject {
        val clean = frames.filter { it.isNotBlank() }.take(6)
        val frameNote = if (clean.size > 1)
            "\n\n${clean.size} video frames follow in order (frame 1 first, ~0.7s apart). " +
                "Read the video from them, give the edit plan in header, then start the same edit."
            else ""
        val text = (if (elements.isBlank()) userText
            else "$userText\n\nElements (name @ center):\n$elements") + frameNote
        val content = JSONArray().put(JSONObject().put("type", "text").put("text", text))
        for (frame in clean) {
            content.put(JSONObject().put("type", "image_url")
                .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$frame")))
        }
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", SYSTEM))
        for (i in maxOf(0, history.length() - 4) until history.length()) messages.put(history.get(i))
        messages.put(JSONObject().put("role", "user").put("content", content))
        return JSONObject().put("model", model).put("messages", messages).put("temperature", 0)
            .put("max_tokens", if (clean.size > 1) 480 else 320)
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

    data class Parsed(val reply: String, val actions: JSONArray, val done: Boolean = false,
                      val header: String = "Working…")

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
                obj.optBoolean("done", clean.length() == 0),
                obj.optString("header").trim().ifBlank { "Working…" }.take(90))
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
    fun formatElements(elements: List<Triple<String, Int, Int>>, cap: Int = 40): String =
        elements.take(cap).joinToString("\n") { "- ${it.first} @ ${it.second},${it.third}" }
}
