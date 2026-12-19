package io.legado.app.help.readaloud.analysis

import android.app.Application
import io.legado.app.help.readaloud.audio.AudioDirectorPrompt
import io.legado.app.help.readaloud.audio.snapAnchors
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AudioVisualDirectorContractTest {
    private val example = AudioDirectorPrompt.DEFAULT.substringAfter("\n```json\n").substringBefore("\n```")
    private fun parse(text: String, lock: Boolean = false, aspect: String = "auto") =
        AudioVisualDirectorContract.validate(text, 24, setOf("guofeng_ink"), mapOf("正式编号_1" to "uuid"),
            lock, aspect)

    @Test fun canonicalPromptMatchesBytesAndExample() {
        val bytes = requireNotNull(javaClass.classLoader?.getResourceAsStream("cardfirst/prompts/4_视听规划.txt")).use { it.readBytes() }
        assertArrayEquals(bytes, AudioDirectorPrompt.DEFAULT.encodeToByteArray())
        assertFalse(Regex("阶段|S[1-4]|CardParagraphUnits").containsMatchIn(AudioDirectorPrompt.DEFAULT))
        val outcome = parse(example)
        val result = requireNotNull(outcome.data) { outcome.failReason }
        assertEquals("guofeng_ink", result.styleUpdate?.styleCardId)
        assertEquals(listOf(1, 11, 18), result.storyboard.map { it.startLine })
        assertEquals(listOf("uuid"), result.storyboard[1].presentCharacters)
        assertEquals(listOf("scene", "cg", "cg"), result.storyboard.map { it.shotType })
        assertEquals(listOf("全景", "中景", "中近景"), result.storyboard.map { it.shotSize })
        assertEquals(listOf("平视", "仰拍", "侧拍"), result.storyboard.map { it.angle })
        assertTrue(result.storyboard[1].imagePrompt.startsWith("【中景·仰拍】"))
        assertEquals(11, result.audio.sfx.single().para)
        assertEquals(11, result.audio.bgm.single().para)
        assertEquals(14, result.audio.bgm.single().hold)
        assertEquals(1f / 6, result.audio.sfx.single().posRatio, 0.0001f)
        assertEquals(1, result.audio.ambience.single().para)
        val locked = requireNotNull(parse(example.replace("guofeng_ink", "unknown"), true, "9:16").data)
        assertNull(locked.styleUpdate)
        assertTrue(locked.storyboard.all { it.aspect == "9:16" })
    }

    private fun mutate(change: (org.json.JSONObject, List<org.json.JSONObject>) -> Unit): String {
        val root = org.json.JSONObject(example)
        val entries = root.getJSONArray("storyboard")
        change(root, List(entries.length()) { entries.getJSONObject(it) })
        return root.toString()
    }

    @Test fun allEightShotsCanCarryCastWithoutDowngradeOrSceneRegex() {
        val input = mutate { root, shots ->
            root.put("storyboard", org.json.JSONArray((0..7).map { i ->
                org.json.JSONObject(shots.first().toString()).put("shotNo", i + 1)
                    .put("startLine", 3 * i + 1).put("endLine", 3 * i + 3)
                    .put("cast", org.json.JSONArray(listOf("无效", "正式编号_1", "正式编号_1")))
                    .put("imagePrompt", "沈青在场").also { it.getJSONObject("audio").put("ambience", org.json.JSONArray()) }
            }))
        }
        val shots = requireNotNull(parse(input).data).storyboard
        assertEquals(8, shots.size)
        assertTrue(shots.all { it.shotType == "cg" && it.presentCharacters == listOf("uuid") })
        assertEquals((1..24).toList(), shots.flatMap { it.startLine..it.endLine })
        assertEquals("push_in", shots.first().camera)
        assertEquals("fade", shots.first().transition)
        assertTrue(shots.all { it.imagePrompt.endsWith("沈青在场") })
    }

    @Test fun invalidAnchorsDuplicateKeysAndBrokenShotsFailClosed() {
        val invalidInputs = listOf(example.replace("guofeng_ink", "unknown"), example.replace("\"line\": 11", "\"line\": 25"),
            example.replace("\"startLine\": 11", "\"startLine\": 14"), example.replace("\"line\": 1,", "\"line\": 1, \"line\": 2,"),
            example.replace("\"全景\"", "\"非法景别\""), example.replace("\"shotNo\": 2", "\"shotNo\": 5"),
            example.replace("\"line\": 1,", "\"slice\": 0,"), example.replace("\"line\": 11", "\"line\": 2.2"),
            example.replace("\"line\": 11", "\"line\": 10"), example.replace("平视", "错误角度"),
            example.replace("古代江湖", "一二三四五六七八九十甲"), example.replace("push_in", "illegal"),
            example.replace("\"fade\"", "\"illegal\""), example.replace("\"line\": 11", "\"line\": \"11\""))
        invalidInputs.forEachIndexed { index, invalid -> assertNull("invalid input case $index was accepted", parse(invalid).data) }
    }

    @Test fun fencesAreUnwrappedButV19FieldsAndMissingRequiredFieldsAreRejected() {
        assertNotNull(parse("```json\n$example\n```").data)
        for (extra in listOf("audio", "characterVisualUpdates")) {
            assertNull(parse(mutate { root, _ -> root.put(extra, org.json.JSONArray()) }).data)
        }
        assertNull(parse(mutate { root, _ -> root.getJSONObject("styleUpdate").put("customArtSuffix", "暖色") }).data)
        for (key in listOf("camera", "transition", "moodColor", "cast", "angle", "shotSize", "audio")) {
            assertNull(key, parse(mutate { _, shots -> shots[0].remove(key) }).data)
        }
        assertNull(parse(mutate { _, shots -> shots[0].put("shotType", "scene") }).data)
    }

    @Test fun ambienceMayBeEmptyAndExcessLanesOrOverlongTagsAreRejected() {
        fun lanes(n: Int, music: Int) = mutate { _, shots ->
            val ambient = shots.first().getJSONObject("audio").getJSONArray("ambience").getJSONObject(0)
            val bgm = shots[1].getJSONObject("audio").getJSONObject("bgm")
            shots.forEachIndexed { i, shot ->
                val start = shot.getInt("startLine")
                shot.getJSONObject("audio").put("ambience", org.json.JSONArray((0 until 2).filter { i * 2 + it < n }.map {
                    org.json.JSONObject(ambient.toString()).put("line", start + it)
                })).put("bgm", if (i < music) org.json.JSONObject(bgm.toString()).put("line", start) else org.json.JSONObject.NULL)
            }
        }
        val capped = requireNotNull(parse(lanes(5, 2)).data).audio
        assertEquals(5, capped.ambience.size)
        assertEquals(2, capped.bgm.size)
        assertNull(parse(lanes(6, 2)).data)
        assertNull(parse(lanes(5, 3)).data)
        assertNull(parse(mutate { _, shots ->
            val amb = shots[0].getJSONObject("audio").getJSONArray("ambience")
            for (line in 2..3) amb.put(org.json.JSONObject(amb.getJSONObject(0).toString()).put("line", line))
        }).data)
        assertNull(parse(mutate { _, shots -> shots[0].put("endLine", "10") }).data)
        val six = requireNotNull(parse(example.replace("踹门声", "沉重木门闷响")).data).audio.sfx.single().tag
        assertEquals(6, six.codePointCount(0, six.length))
        assertNull(parse(example.replace("踹门声", "木门被猛烈推开")).data)
        assertTrue(requireNotNull(parse(lanes(0, 0)).data).audio.ambience.isEmpty())
    }

    @Test fun autoAspectFlipsAreSmoothedAndKeepOneCgEdgeRun() {
        val input = mutate { _, shots -> shots[1].put("aspect", "9:16") }
        val parsed = requireNotNull(parse(input).data)
        assertEquals(listOf("16:9", "16:9", "16:9"), parsed.storyboard.map { it.aspect })
        assertEquals("cg", parsed.storyboard.last().shotType)
        val one = requireNotNull(parse(mutate { _, shots -> shots.last().put("aspect", "9:16") }).data)
        assertEquals(listOf("16:9", "16:9", "9:16"), one.storyboard.map { it.aspect })
        assertTrue(parsed.storyboard.last().sceneName.length <= 16)
        val five = mutate { root, shots ->
            val bounds = listOf(1..5, 6..10, 11..15, 16..20, 21..24)
            val aspects = listOf("16:9", "9:16", "16:9", "9:16", "9:16")
            root.put("storyboard", org.json.JSONArray(bounds.mapIndexed { i, range ->
                org.json.JSONObject(shots[if (i == 4) 2 else 0].toString())
                    .put("shotNo", i + 1).put("startLine", range.first).put("endLine", range.last)
                    .put("aspect", aspects[i]).put("sceneName", "山门".repeat(12))
                    .also { it.getJSONObject("audio").put("ambience", org.json.JSONArray()) }
            }))
        }
        val result = requireNotNull(parse(five).data).storyboard
        assertTrue(result.zipWithNext().count { it.first.aspect != it.second.aspect } <= 1)
        assertEquals("cg", result.last().shotType)
        assertEquals(listOf("9:16", "9:16"), result.takeLast(2).map { it.aspect })
        assertEquals(16, result.last().sceneName.length)
    }

    @Test fun snapsOnlyUniqueNearbyAnchorsAndKeepsAmbiguousAnchors() {
        val plan=io.legado.app.help.readaloud.audio.AudioPlan(
            ambience=listOf(io.legado.app.help.readaloud.audio.AudioPlanItem(1,"amb",tag="风",anchor="门被轻轻推开")),
            sfx=listOf(io.legado.app.help.readaloud.audio.AudioPlanItem(2,"sfx",tag="推门声",anchor="门被轻轻推开"),
                io.legado.app.help.readaloud.audio.AudioPlanItem(2,"sfx",tag="歧义声",anchor="木门同时出现")))
        val snapped=plan.snapAnchors(listOf("空白甲乙丙","前句甲乙丙","门被轻轻推开了","空白丁戊己"))
        assertEquals(3,snapped.ambience.single().para)
        assertEquals(listOf(2,3),snapped.sfx.map{it.para})
    }

    @Test fun normalizesFourDimensionsButRejectsOutOfBoundsAndDuplicateSfx() {
        val text = example.replace("\"theme\": \"古风\"", "\"theme\": \"fantasy\"")
            .replace("\"紧张\"", "\"sad\"").replace("\"holdLines\": 14", "\"holdLines\": 60")
            .replace("\"delayMs\": 0", "\"delayMs\": 2000")
        assertNull(parse(text.replace("夜晚", "unknown")).data)
        assertNull(parse(text.replace("中速", "x")).data)
        val plan = requireNotNull(parse(text.replace("夜晚", "night").replace("中速", "medium")).data).audio
        assertEquals("幻想·夜晚·悲伤·中速", plan.bgm.single().displayName)
        assertEquals(60, plan.bgm.single().hold)
        assertEquals(2000L, plan.sfx.single().delayMs)
        assertEquals(11, plan.sfx.single().para)
        assertNull(parse(text.replace("2000", "2001")).data)
        assertNull(parse(text.replace("\"holdLines\": 60", "\"holdLines\": 61")).data)
        assertNull(parse(mutate { _, shots ->
            val effects = shots[1].getJSONObject("audio").getJSONArray("sfx")
            effects.put(effects.getJSONObject(0))
        }).data)
    }

    @Test fun invalidCastAloneYieldsSceneEvenWithNamesFiguresIdentitiesOrActions() {
        fun checkScene(description: String) = parse(mutate { _, shots ->
            shots.first().put("imagePrompt", description).put("cast", org.json.JSONArray(listOf("无效编号")))
        })
        for (invalid in listOf("宫理", "平树", "神父身影", "女子背影", "坐在驾驶位", "站在阴影", "剪影", "人影", "尸体",
            "男子", "拾荒者", "劫匪", "干员", "行人", "人群", "坐在副驾", "在风中祈祷", "托腮", "侧目观看", "有人开车")) {
            val outcome = checkScene("纯场景无人物，$invalid")
            val shot = requireNotNull(outcome.data).storyboard.first()
            assertEquals(invalid, "scene", shot.shotType)
            assertTrue(shot.presentCharacters.isEmpty())
            assertTrue(shot.imagePrompt.endsWith(invalid))
        }
        for (valid in listOf("纯场景空镜", "雪，无人物", "不含人物", "不描绘人物", "无具体人物", "空镜无人物，无身影", "空置副驾驶座")) {
            assertNotNull(valid, checkScene(valid).data)
        }
    }

    @Test fun sceneDoesNotRejectBodyPartsOrDarkSilhouettePhrases() {
        for (word in "黑影|一袭黑衣|手部|手指|袖口|手套|翻动|扯下".split('|')) {
            assertNotNull(word, parse(example.replace("荒废古旧", "纯场景无人物，$word")).data)
            assertNotNull(word, parse(example.replace("荒废古旧", "纯场景无人物，不出现$word")).data)
        }
    }
    @Test fun anchorCannotJumpFromOneShotIntoTheNext() {
        val original = requireNotNull(parse(example).data).audio
        val lines = MutableList(24) { "其它" }.apply { set(9, "庙门轰地被人推开") }
        assertEquals(10, original.snapAnchors(lines).sfx.single().para)
        assertEquals(11, original.snapAnchors(lines, listOf(1..10, 11..17, 18..24)).sfx.single().para)
    }
}
