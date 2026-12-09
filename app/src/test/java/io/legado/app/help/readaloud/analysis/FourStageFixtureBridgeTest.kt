package io.legado.app.help.readaloud.analysis

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [35])
class FourStageFixtureBridgeTest {

    private fun request(user: String): JSONObject = JSONObject().put("messages", JSONArray().apply {
        put(JSONObject().put("role", "system").put("content", "system"))
        put(JSONObject().put("role", "user").put("content", user))
    })

    @Test
    fun `new S1 input converts to canonical lines`() {
        val req = request("""{"chapters":{"c1":{"rows":[["[1]","张三说："],["[2]","“到了。”"]]}}}""")
        val out = AnswerCardHttpFixture.withRequest(req) {
            AnswerCardHttpFixture.compatContent(req, """{"seqmap":{"1":"B1"}}""")
        }
        val lines = JSONObject(out).getJSONObject("chapters").getJSONObject("c1").getJSONObject("lines")
        assertEquals("旁白", lines.getJSONArray("1").getString(0))
        assertEquals("张三", lines.getJSONArray("2").getString(0))
    }

    @Test
    fun `new S2 input converts to one person card with preserved details`() {
        val req = request(
            """{"chapters":{"c1":{"rows":[["[1]","旁白","张三说："],["[2]","张三","“到了。”"]]}}}""",
        )
        val payload = """{"type":"entities","entities":[{"bkey":"B1","name":"张三"}]}
            {"type":"chapter","ch":1,"seqmap":{"1":"B1"},"evidence":[{"type":"ATTRIBUTE","subject":"B1","object":"开门者","ch":1,"p":1,"quote":"张三说"}]}
            {"type":"end"}
        """.trimIndent()
        val out = AnswerCardHttpFixture.withRequest(req) {
            AnswerCardHttpFixture.compatContent(req, payload)
        }
        val body = JSONObject(out).getJSONObject("chapters").getJSONObject("c1")
        val people = body.getJSONArray("people")
        assertEquals(1, people.length())
        val person = people.getJSONObject(0)
        assertEquals("张三", person.getJSONObject("base").getJSONObject("name").getString("value"))
        val details = person.getJSONObject("details")
        assertEquals(1, details.getJSONArray("identity").length())
        assertEquals("开门者", details.getJSONArray("identity").getJSONObject(0).getString("value"))
        assertEquals(0, details.getJSONArray("relations").length())
        assertEquals(0, person.getJSONObject("other").getJSONArray("splitRisks").length())
        assertEquals(0, person.getJSONObject("other").getJSONArray("voiceChanges").length())
        assertTrue(listOf("facts", "edges", "risks", "voices").none(body::has))
    }

    @Test
    fun `narration alias bridge keeps the mentioned person without say rights`() {
        val req = request(
            """{"chapters":{"c1":{"chapter":1,"rows":[["[1]","旁白","张三就是青衣客。"],["[2]","李四","李四说：“你好。”"]]}}}""",
        )
        val payload = """{"type":"entities","entities":[{"bkey":"B1","name":"张三"}]}
{"type":"chapter","ch":2,"seqmap":{"1":"B1"},"localSpeakers":{"B1":{"name":"李四"}},"mentions":[{"key":"M1","name":"张三"}],"evidence":[{"type":"ALIAS_EQUAL","subject":"M1","object":"青衣客","ch":2,"p":1,"quote":"张三就是青衣客"}]}
{"type":"end"}""".trimIndent()
        val out = AnswerCardHttpFixture.withRequest(req) {
            AnswerCardHttpFixture.compatContent(req, payload)
        }
        val people = JSONObject(out).getJSONObject("chapters").getJSONObject("c1").getJSONArray("people")
        var mention: JSONObject? = null
        var speaker: JSONObject? = null
        for (i in 0 until people.length()) {
            val person = people.getJSONObject(i)
            if (person.getJSONObject("base").getJSONObject("name").optString("value") == "张三") mention = person
            if (person.getJSONObject("base").getJSONObject("name").optString("value") == "李四") speaker = person
        }
        assertTrue("旁白揭示的仅提及人必须保留", mention != null)
        assertEquals("仅提及人不得发话", 0, mention!!.getJSONArray("says").length())
        assertEquals("青衣客", mention!!.getJSONObject("base").getJSONArray("aliases").getJSONObject(0).getString("value"))
        assertTrue("对白说话人必须保留", speaker != null)
        assertEquals(1, speaker!!.getJSONArray("says").length())
    }

    @Test
    fun `legacy mention and narration alias survive the bridge`() {
        val req = request(
            """{"chapters":{"c1":{"chapter":1,"rows":[["[1]","旁白","张三就是青衣客。"],["[2]","李四","“你好。”"]]}}}""",
        )
        val payload = """{"type":"chapter","ch":2,"seqmap":{"1":"B1"},"localSpeakers":{"B1":{"name":"李四","aliases":[]}},"mentions":[{"key":"M1","name":"张三"}],"evidence":[{"type":"ALIAS_EQUAL","subject":"M1","object":"青衣客","ch":2,"p":1,"quote":"张三就是青衣客"}]}"""
        val out = AnswerCardHttpFixture.withRequest(req) {
            AnswerCardHttpFixture.compatContent(req, payload)
        }
        val people = JSONObject(out).getJSONObject("chapters").getJSONObject("c1").getJSONArray("people")
        var mention: JSONObject? = null
        for (i in 0 until people.length()) {
            val person = people.getJSONObject(i)
            if (person.getJSONObject("base").getJSONObject("name").optString("value") == "张三") mention = person
        }
        assertTrue("仅提及人必须保留", mention != null)
        assertEquals("仅提及人不得发话", 0, mention!!.getJSONArray("says").length())
        assertEquals("青衣客", mention!!.getJSONObject("base").getJSONArray("aliases").getJSONObject(0).getString("value"))
    }
}
