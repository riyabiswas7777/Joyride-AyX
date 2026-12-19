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

    @Test fun parseCapsActionsAtFive() {
        val actions = (1..9).joinToString(",") { """{"type":"back"}""" }
        val parsed = AiProtocol.parse("""{"reply":"r","actions":[$actions]}""")
        assertEquals(5, parsed.actions.length())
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
