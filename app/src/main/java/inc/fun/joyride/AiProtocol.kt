package inc.`fun`.joyride

import org.json.JSONArray
import org.json.JSONObject

/** Pure request/response logic for custom AI — unit-tested without a phone. */
object AiProtocol {
    const val SYSTEM = """Tum Joyride AyX ho, phone assistant. User Hindi/Hinglish/English me bolega, screenshot milega.
Sirf JSON jawab do: {"reply":"छोटा सा जवाब देवनागरी हिंदी में","actions":[{"type":"tap","x":500,"y":500}]}
reply hamesha Devanagari Hindi me do kyunki voice engine Hindi bolta hai.
Coordinates 0-1000 scale par (x left->right, y top->bottom).
Action types: tap{x,y}, swipe{x,y,to_x,to_y}, type{text}, back, home, wait{ms}.
Kaam ho jaye to actions khali rakho. Ek baar me zyada se zyada 5 actions. Password/OTP/payment par action mat lo, reply me mana karo."""

    fun requestBody(model: String, history: JSONArray, userText: String, jpegBase64: String?): JSONObject {
        val content = JSONArray().put(JSONObject().put("type", "text").put("text", userText))
        if (!jpegBase64.isNullOrBlank()) {
            content.put(JSONObject().put("type", "image_url")
                .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$jpegBase64")))
        }
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", SYSTEM))
        for (i in 0 until history.length()) messages.put(history.get(i))
        messages.put(JSONObject().put("role", "user").put("content", content))
        return JSONObject().put("model", model).put("messages", messages).put("temperature", 0.3)
    }

    fun answerText(responseJson: String): String =
        JSONObject(responseJson).getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").optString("content")

    data class Parsed(val reply: String, val actions: JSONArray)

    /** Parse model reply; never throws — plain text becomes reply with no actions. */
    fun parse(raw: String): Parsed {
        val text = raw.trim()
        return runCatching {
            val start = text.indexOf('{'); val end = text.lastIndexOf('}')
            require(start >= 0 && end > start)
            val obj = JSONObject(text.substring(start, end + 1))
            val actions = obj.optJSONArray("actions") ?: JSONArray()
            val clean = JSONArray()
            for (i in 0 until minOf(actions.length(), 5)) {
                val a = actions.optJSONObject(i) ?: continue
                if (a.optString("type") in setOf("tap", "swipe", "type", "back", "home", "wait"))
                    clean.put(a)
            }
            Parsed(obj.optString("reply", text).ifBlank { text }, clean)
        }.getOrElse { Parsed(text, JSONArray()) }
    }
}
