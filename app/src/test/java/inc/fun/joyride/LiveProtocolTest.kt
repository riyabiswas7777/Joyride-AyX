package inc.`fun`.joyride

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveProtocolTest {
    @Test fun setupHasAudioToolsAndModel() {
        val s = LiveProtocol.setupMessage("gemini-2.5-flash-native-audio-preview-12-2025")
            .getJSONObject("setup")
        assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", s.getString("model"))
        assertEquals("AUDIO", s.getJSONObject("generationConfig")
            .getJSONArray("responseModalities").getString(0))
        val names = s.getJSONArray("tools").getJSONObject(0)
            .getJSONArray("functionDeclarations")
        val all = (0 until names.length()).map { names.getJSONObject(it).getString("name") }
        assertEquals(listOf("tap", "swipe", "type_text", "back", "home"), all)
    }

    @Test fun chunksAndText() {
        val audio = LiveProtocol.audioChunk("AA==").getJSONObject("realtimeInput")
            .getJSONArray("mediaChunks").getJSONObject(0)
        assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
        val img = LiveProtocol.imageChunk("BB==").getJSONObject("realtimeInput")
            .getJSONArray("mediaChunks").getJSONObject(0)
        assertEquals("image/jpeg", img.getString("mimeType"))
        assertEquals("hello", LiveProtocol.textInput("hello")
            .getJSONObject("realtimeInput").getString("text"))
    }

    @Test fun parseToolCallAudioTranscript() {
        val raw = JSONObject()
            .put("toolCall", JSONObject().put("functionCalls", org.json.JSONArray()
                .put(JSONObject().put("id", "c1").put("name", "tap")
                    .put("args", JSONObject().put("x", 250).put("y", 420)))))
            .put("serverContent", JSONObject()
                .put("outputTranscription", JSONObject().put("text", "Opening YouTube"))
                .put("modelTurn", JSONObject().put("parts", org.json.JSONArray()
                    .put(JSONObject().put("inlineData", JSONObject()
                        .put("mimeType", "audio/pcm;rate=24000").put("data", "AA=="))))))
            .toString()
        val events = LiveProtocol.parseServer(raw)
        val call = events.filterIsInstance<LiveProtocol.Event.Calls>().single().calls.single()
        assertEquals("tap", call.name)
        val action = LiveProtocol.actionJson(call)!!
        assertEquals(250, action.getInt("x")); assertEquals(420, action.getInt("y"))
        assertTrue(events.any { it is LiveProtocol.Event.Audio })
        assertTrue(events.any { it is LiveProtocol.Event.Transcript && !it.fromUser })
        val resp = LiveProtocol.toolResponse(call.id, call.name, "done")
            .getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("c1", resp.getString("id"))
        assertEquals("done", resp.getJSONObject("response").getString("result"))
    }

    @Test fun contextInputNoTurnAndInterrupted() {
        val ctx = LiveProtocol.contextInput("elements").getJSONObject("clientContent")
        assertFalse(ctx.getBoolean("turnComplete"))
        val ev = LiveProtocol.parseServer(
            """{"serverContent":{"interrupted":true}}""")
        assertTrue(ev.single() is LiveProtocol.Event.Interrupted)
    }

    @Test fun parseSetupErrorAndGarbage() {
        assertTrue(LiveProtocol.parseServer("""{"setupComplete":{}}""")
            .single() is LiveProtocol.Event.SetupComplete)
        val err = LiveProtocol.parseServer("""{"error":{"message":"bad model"}}""").single()
        assertTrue(err is LiveProtocol.Event.Failure)
        assertTrue(LiveProtocol.parseServer("not json").single() is LiveProtocol.Event.Other)
        assertNull(LiveProtocol.actionJson(
            LiveProtocol.ToolCall(null, "unknown_tool", JSONObject())))
    }
}
