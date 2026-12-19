package inc.`fun`.joyride

import org.json.JSONArray
import org.json.JSONObject

/**
 * Gemini Live API (BidiGenerateContent) ke pure message builder/parser —
 * phone ke bina unit-test hote hain. Screen share jaisa realtime:
 * mic PCM 16k + JPEG frame ~1fps jata hai, audio 24k + transcript aata hai,
 * toolCall par phone action hota hai.
 */
object LiveProtocol {
    const val WS_URL = "wss://generativelanguage.googleapis.com/ws/" +
        "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    val SYSTEM = """You are Joyride AyX, a phone assistant sharing the user's screen live.
The user may speak Hindi, Hinglish, or English. Reply in the same language, short and natural.
You see the screen as video frames about once per second, and sometimes a text list of screen
elements with center coordinates on a 0-1000 scale (x left to right, y top to bottom).
To act on the phone you MUST call the tools: tap, swipe, type_text, back, home. Never claim you
tapped something without calling the tool. Tap only the center coordinates from the elements
list when available; otherwise estimate carefully from the frame.
Find apps yourself on screen: tap the exact full app name (YouTube is not YouTube Music;
WhatsAyX is not WhatsApp). If absent, go home, check a likely folder, or swipe up to the app
drawer and swipe/search there. Never open a similar app.
For search, tap the center of the text/search field, then type_text. Never tap a mic or
voice-search icon unless the user explicitly asks for voice search. If a permission dialog
appears, tap Don't allow or use back; never tap Allow.
After a tool result, look at the fresh screen before the next step. Keep going step by step
until the task is done, then say so briefly. Never act on password, OTP, or payment screens;
refuse politely."""

    private fun tool(name: String, description: String, props: JSONObject, required: JSONArray) =
        JSONObject().put("name", name).put("description", description)
            .put("parameters", JSONObject().put("type", "OBJECT")
                .put("properties", props).put("required", required))

    private fun num(desc: String) = JSONObject().put("type", "INTEGER").put("description", desc)

    fun tools(): JSONArray = JSONArray()
        .put(tool("tap", "Tap at screen coordinates (0-1000 scale)",
            JSONObject().put("x", num("x, 0 left to 1000 right"))
                .put("y", num("y, 0 top to 1000 bottom")),
            JSONArray().put("x").put("y")))
        .put(tool("swipe", "Swipe from one point to another (0-1000 scale)",
            JSONObject().put("x", num("start x")).put("y", num("start y"))
                .put("to_x", num("end x")).put("to_y", num("end y")),
            JSONArray().put("x").put("y").put("to_x").put("to_y")))
        .put(tool("type_text", "Type text into the currently focused text field",
            JSONObject().put("text", JSONObject().put("type", "STRING")
                .put("description", "text to type")),
            JSONArray().put("text")))
        .put(tool("back", "Press the Android Back button", JSONObject(), JSONArray()))
        .put(tool("home", "Press the Android Home button", JSONObject(), JSONArray()))

    fun setupMessage(model: String): JSONObject {
        val m = model.trim().let { if (it.startsWith("models/")) it else "models/$it" }
        return JSONObject().put("setup", JSONObject()
            .put("model", m)
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO")))
            .put("systemInstruction", JSONObject().put("parts",
                JSONArray().put(JSONObject().put("text", SYSTEM))))
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", tools())))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject()))
    }

    /** realtimeInput media chunk: audio PCM16 16kHz ya JPEG frame. */
    fun mediaChunk(mimeType: String, base64: String): JSONObject =
        JSONObject().put("realtimeInput", JSONObject().put("mediaChunks", JSONArray()
            .put(JSONObject().put("mimeType", mimeType).put("data", base64))))

    fun audioChunk(base64Pcm16k: String) = mediaChunk("audio/pcm;rate=16000", base64Pcm16k)
    fun imageChunk(base64Jpeg: String) = mediaChunk("image/jpeg", base64Jpeg)

    fun textInput(text: String): JSONObject =
        JSONObject().put("realtimeInput", JSONObject().put("text", text))

    /** Elements context: turnComplete=false, taaki har screen-change par model bole nahi. */
    fun contextInput(text: String): JSONObject =
        JSONObject().put("clientContent", JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", text)))))
            .put("turnComplete", false))

    fun toolResponse(id: String?, name: String, result: String): JSONObject {
        val fr = JSONObject().put("name", name)
            .put("response", JSONObject().put("result", result))
        if (!id.isNullOrBlank()) fr.put("id", id)
        return JSONObject().put("toolResponse", JSONObject()
            .put("functionResponses", JSONArray().put(fr)))
    }

    data class ToolCall(val id: String?, val name: String, val args: JSONObject)

    sealed interface Event {
        data object SetupComplete : Event
        data class Audio(val base64Pcm24k: String) : Event
        data class Transcript(val text: String, val fromUser: Boolean) : Event
        data class Calls(val calls: List<ToolCall>) : Event
        data class GoAway(val timeLeft: String) : Event
        data class Failure(val message: String) : Event
        data object Interrupted : Event
        data object Other : Event
    }

    /** Ek server message ko events me todo; kabhi throw nahi karta. */
    fun parseServer(raw: String): List<Event> = runCatching {
        val obj = JSONObject(raw)
        val out = mutableListOf<Event>()
        if (obj.has("setupComplete")) out.add(Event.SetupComplete)
        obj.optJSONObject("error")?.let {
            out.add(Event.Failure(it.optString("message", "Live error").take(180)))
        }
        obj.optJSONObject("goAway")?.let {
            out.add(Event.GoAway(it.optString("timeLeft", "")))
        }
        obj.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { arr ->
            val calls = (0 until arr.length()).mapNotNull { i ->
                val c = arr.optJSONObject(i) ?: return@mapNotNull null
                ToolCall(c.optString("id").takeIf { it.isNotBlank() },
                    c.optString("name"), c.optJSONObject("args") ?: JSONObject())
            }
            if (calls.isNotEmpty()) out.add(Event.Calls(calls))
        }
        obj.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted")) out.add(Event.Interrupted)
            sc.optJSONObject("inputTranscription")?.optString("text")
                ?.takeIf { it.isNotBlank() }?.let { out.add(Event.Transcript(it, true)) }
            sc.optJSONObject("outputTranscription")?.optString("text")
                ?.takeIf { it.isNotBlank() }?.let { out.add(Event.Transcript(it, false)) }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    if (inline.optString("mimeType").startsWith("audio")) {
                        inline.optString("data").takeIf { it.isNotBlank() }
                            ?.let { out.add(Event.Audio(it)) }
                    }
                }
            }
        }
        if (out.isEmpty()) out.add(Event.Other)
        out
    }.getOrElse { listOf(Event.Other) }

    /** Tool call ko purane action JSON me badlo taaki wahi gesture engine chale. */
    fun actionJson(call: ToolCall): JSONObject? = when (call.name) {
        "tap" -> JSONObject().put("type", "tap")
            .put("x", call.args.optInt("x").coerceIn(0, 1000))
            .put("y", call.args.optInt("y").coerceIn(0, 1000))
        "swipe" -> JSONObject().put("type", "swipe")
            .put("x", call.args.optInt("x").coerceIn(0, 1000))
            .put("y", call.args.optInt("y").coerceIn(0, 1000))
            .put("to_x", call.args.optInt("to_x").coerceIn(0, 1000))
            .put("to_y", call.args.optInt("to_y").coerceIn(0, 1000))
        "type_text" -> JSONObject().put("type", "type").put("text", call.args.optString("text"))
        "back" -> JSONObject().put("type", "back")
        "home" -> JSONObject().put("type", "home")
        else -> null
    }
}
