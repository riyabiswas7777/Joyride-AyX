package inc.`fun`.joyride

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AiProtocolTest {
    @Test fun requestFormat() {
        val body = AiProtocol.requestBody("gemini-3.5-flash-lite", JSONArray(), "WhatsApp kholo", "QUJD")
        assertEquals("gemini-3.5-flash-lite", body.getString("model"))
        val messages = body.getJSONArray("messages")
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        val content = messages.getJSONObject(1).getJSONArray("content")
        assertEquals("WhatsApp kholo", content.getJSONObject(0).getString("text"))
        assertEquals("data:image/jpeg;base64,QUJD",
            content.getJSONObject(1).getJSONObject("image_url").getString("url"))
    }

    @Test fun requestWithoutScreenshot() {
        val body = AiProtocol.requestBody("m", JSONArray(), "hi", null)
        val content = body.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals(1, content.length())
    }

    @Test fun answerText() {
        val json = """{"choices":[{"message":{"content":"{\"reply\":\"ठीक है\",\"actions\":[]}"}}]}"""
        assertTrue(AiProtocol.answerText(json).contains("ठीक है"))
    }

    @Test fun parseActions() {
        val parsed = AiProtocol.parse(
            """{"reply":"खोल रहा हूं","actions":[{"type":"tap","x":500,"y":600},{"type":"bogus"},{"type":"back"}]}""")
        assertEquals("खोल रहा हूं", parsed.reply)
        assertEquals(2, parsed.actions.length())
        assertEquals(500, parsed.actions.getJSONObject(0).getInt("x"))
    }

    @Test fun parsePlainTextNeverCrashes() {
        val parsed = AiProtocol.parse("sirf text jawab")
        assertEquals("sirf text jawab", parsed.reply)
        assertEquals(0, parsed.actions.length())
    }

    @Test fun parseCapsActionsAtThree() {
        val actions = (1..9).joinToString(",") { """{"type":"back"}""" }
        val parsed = AiProtocol.parse("""{"reply":"r","actions":[$actions]}""")
        assertEquals(3, parsed.actions.length())
    }

    @Test fun systemPromptAppKhudDhundheShortcutNahi() {
        // User order: directly app open mat krwa, app khud find karega.
        assertFalse(AiProtocol.SYSTEM.contains("open_app"))
        assertTrue(AiProtocol.SYSTEM.contains("app drawer"))
        assertTrue(AiProtocol.SYSTEM.contains("folder"))
        assertTrue(AiProtocol.SYSTEM.contains("center"))
        // Header screen par English, voice reply Hindi; mic/permission galti band.
        assertTrue(AiProtocol.SYSTEM.contains("header is a short ENGLISH status"))
        assertTrue(AiProtocol.SYSTEM.contains("Never tap a mic"))
        assertTrue(AiProtocol.SYSTEM.contains("Don't allow"))
        assertTrue(AiProtocol.SYSTEM.contains("[type-box]"))
    }

    @Test fun parseEnglishHeaderHindiReply() {
        val p = AiProtocol.parse(
            """{"header":"Searching Zack Knight on YouTube","reply":"यूट्यूब पर सर्च कर रहा हूं","done":false,"actions":[]}""")
        assertEquals("Searching Zack Knight on YouTube", p.header)
        assertEquals("यूट्यूब पर सर्च कर रहा हूं", p.reply)
        assertEquals("Working…", AiProtocol.parse("""{"reply":"ठीक है","actions":[]}""").header)
    }

    @Test fun parseOpenAppDroppedAndDone() {
        // Purana open_app action aaye bhi to drop ho jaye, tap bacha rahe.
        val p = AiProtocol.parse("""{"reply":"खोल रहा हूं","done":false,"actions":[{"type":"open_app","name":"YouTube"},{"type":"tap","x":250,"y":420}]}""")
        assertFalse(p.done)
        assertEquals(1, p.actions.length())
        assertEquals("tap", p.actions.getJSONObject(0).getString("type"))
        val d = AiProtocol.parse("""{"reply":"हो गया","done":true,"actions":[]}""")
        assertTrue(d.done)
    }

    @Test fun loopDecision() {
        val cont = AiProtocol.parse("""{"reply":"r","done":false,"actions":[{"type":"back"}]}""")
        assertEquals(AiProtocol.Loop.CONTINUE, AiProtocol.loopDecision(cont, 1))
        assertEquals(AiProtocol.Loop.STOP_MAX, AiProtocol.loopDecision(cont, 8))
        val done = AiProtocol.parse("""{"reply":"r","done":true,"actions":[]}""")
        assertEquals(AiProtocol.Loop.DONE, AiProtocol.loopDecision(done, 1))
    }

    @Test fun errorMessageSaaf() {
        val msg = AiProtocol.errorMessage(401, """{"error":{"message":"Invalid API key"}}""")
        assertTrue(msg.contains("401")); assertTrue(msg.contains("Invalid API key"))
        assertEquals("AI error: HTTP 500", AiProtocol.errorMessage(500, "oops"))
    }

    @Test fun elementsFormat() {
        val text = AiProtocol.formatElements(listOf(Triple("YouTube [clickable]", 250, 420)))
        assertEquals("- YouTube [clickable] @ 250,420", text)
        val many = (1..55).map { Triple("Item $it [clickable]", it, it) }
        assertEquals(40, AiProtocol.formatElements(many).lines().size)
    }

    @Test fun videoTaskDetection() {
        assertTrue(AiProtocol.isVideoTask("ye video dekh ke same edit karo"))
        assertTrue(AiProtocol.isVideoTask("CapCut me reel bana do"))
        assertTrue(AiProtocol.isVideoTask("video trim karke text laga do"))
        // Normal kaam single screenshot hi rahe, speed ke liye.
        assertFalse(AiProtocol.isVideoTask("YouTube par video songs search karo"))
        assertFalse(AiProtocol.isVideoTask("WhatsApp kholo"))
    }

    @Test fun multiFrameRequest() {
        val frames = (1..8).map { "RlJBTUU$it" }
        val body = AiProtocol.requestBody("m", JSONArray(), "same edit karo", frames, "Current app: CapCut")
        val content = body.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        // 1 text + max 6 frames, order me.
        assertEquals(7, content.length())
        assertTrue(content.getJSONObject(0).getString("text").contains("6 video frames"))
        assertEquals("data:image/jpeg;base64,RlJBTUU1",
            content.getJSONObject(1).getJSONObject("image_url").getString("url"))
        assertEquals(480, body.getInt("max_tokens"))
        assertTrue(AiProtocol.SYSTEM.contains("Video edit task"))
        assertTrue(AiProtocol.SYSTEM.contains("edit plan in header"))
    }

    @Test fun presets() {
        assertEquals("https://imayx.in/v1", AiSettings.presets[0].baseUrl)
        assertEquals("gemini-3.5-flash-lite", AiSettings.presets[0].model)
        assertTrue(AiSettings.presets.any { it.baseUrl.contains("openrouter") })
        assertTrue(AiSettings.presets.any { it.baseUrl.contains("generativelanguage") })
    }

    @Test fun voiceNames() {
        assertEquals("vits-piper-hi_IN-priyamvada-medium", VoiceStudio.voiceName(true))
        assertEquals("vits-piper-hi_IN-pratham-medium", VoiceStudio.voiceName(false))
    }
}
