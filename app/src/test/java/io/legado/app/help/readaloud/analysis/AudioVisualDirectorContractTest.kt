package io.legado.app.help.readaloud.analysis

import android.app.Application
import io.legado.app.help.readaloud.audio.AudioDirectorPrompt
import io.legado.app.help.readaloud.audio.snapAnchors
import kotlinx.serialization.json.*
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
            setOf("正式编号_1"), lock, aspect)

    @Test fun canonicalPromptMatchesBytesAndExample() {
        val bytes = requireNotNull(javaClass.classLoader?.getResourceAsStream("cardfirst/prompts/4_视听规划.txt")).use { it.readBytes() }
        assertArrayEquals(bytes, AudioDirectorPrompt.DEFAULT.encodeToByteArray())
        assertFalse(Regex("阶段|S[1-4]|CardParagraphUnits").containsMatchIn(AudioDirectorPrompt.DEFAULT))
        val outcome = parse(example)
        val result = requireNotNull(outcome.data) { outcome.failReason }
        assertEquals("guofeng_ink", result.styleUpdate?.styleCardId)
        assertEquals(listOf(1, 11, 18), result.storyboard.map { it.startLine })
        assertEquals(listOf("uuid"), result.storyboard.first().presentCharacters)
        assertEquals(14, result.audio.bgm.single().hold)
        assertEquals(1f / 6, result.audio.sfx.single().posRatio, 0.0001f)
        assertEquals(1, result.audio.ambience.single().para)
        val locked = requireNotNull(parse(example.replace("guofeng_ink", "unknown"), true, "9:16").data)
        assertNull(locked.styleUpdate)
        assertTrue(locked.storyboard.all { it.aspect == "9:16" })
    }

    @Test fun repairsTinySeamsDowngradesThirdCgAndFiltersChanges() {
        val text = example.replace("\"startLine\": 11", "\"startLine\": 12").replace("\"startLine\": 18", "\"startLine\": 17")
            .replace("\"shotType\": \"scene\"", "\"shotType\": \"cg\"").replace("push_in", "invalid").replace("fade", "invalid")
            .replace("\"characterVisualUpdates\": []", "\"characterVisualUpdates\": [{\"cardId\":\"正式编号_1\",\"changeSummary\":\"换装\"},{\"cardId\":\"路人\",\"changeSummary\":\"无\"}]")
        val data = requireNotNull(parse(text).data)
        assertEquals(listOf("cg", "cg", "scene"), data.storyboard.map { it.shotType })
        assertEquals((1..24).toList(), data.storyboard.flatMap { it.startLine..it.endLine })
        assertEquals("static", data.storyboard.first().camera)
        assertEquals("fade", data.storyboard.first().transition)
        assertEquals(mapOf("uuid" to "换装"), data.characterVisualUpdates)
    }

    @Test fun invalidAnchorsDuplicateKeysAndBrokenShotsFailClosed() {
        val invalidInputs=listOf(example.replace("guofeng_ink", "unknown"), example.replace("\"line\": 11", "\"line\": 25"),
            example.replace("\"startLine\": 11", "\"startLine\": 14"), example.replace("\"line\": 1,", "\"line\": 1, \"line\": 2,"),
            example.replace("广角中景", "人物特写"), example.replace("\"shotNo\": 2", "\"shotNo\": 5"),
            example.replace("\"line\": 1,", "\"slice\": 0,"), example.replace("\"line\": 11", "\"line\": 2.2"))
        invalidInputs.forEachIndexed { index,invalid -> assertNull("invalid input case $index was accepted",parse(invalid).data) }
    }

    @Test fun fencedJsonMissingOptionalFieldsAndNullsAreAccepted() {
        val root=kotlinx.serialization.json.Json.parseToJsonElement(example).jsonObject
        val style=root.getValue("styleUpdate").jsonObject-setOf("eraNote","customArtSuffix","reason")
        val first=root.getValue("storyboard").jsonArray.first().jsonObject
        val shot=first+mapOf("camera" to kotlinx.serialization.json.JsonNull,"transition" to kotlinx.serialization.json.JsonNull,
            "moodColor" to kotlinx.serialization.json.JsonNull,"presentCharacters" to kotlinx.serialization.json.JsonNull)
        val shots=kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonObject(shot))+root.getValue("storyboard").jsonArray.drop(1))
        val changed=root+mapOf("styleUpdate" to kotlinx.serialization.json.JsonObject(style),"storyboard" to shots)
        val fenced="```json\n${kotlinx.serialization.json.JsonObject(changed)}\n```"
        val result=requireNotNull(parse(fenced).data)
        assertEquals("static",result.storyboard.first().camera)
        assertEquals("fade",result.storyboard.first().transition)
        assertEquals("#2C3E50",result.storyboard.first().moodColor)
        assertTrue(result.storyboard.first().presentCharacters.isEmpty())
    }

    @Test fun ambienceMayBeEmptyAndLongLanesAreSoftCappedAndTagsTruncated() {
        val root=kotlinx.serialization.json.Json.parseToJsonElement(example).jsonObject
        val audio=root.getValue("audio").jsonObject
        val amb=audio.getValue("ambience").jsonArray.first().jsonObject
        val six=(1..6).map { i->kotlinx.serialization.json.JsonObject(amb+mapOf(
            "line" to kotlinx.serialization.json.JsonPrimitive(i),"tag" to kotlinx.serialization.json.JsonPrimitive("环境$i"))) }
        val bgm=audio.getValue("bgm").jsonArray.first().jsonObject
        val three=(1..3).map { i->kotlinx.serialization.json.JsonObject(bgm+mapOf("line" to kotlinx.serialization.json.JsonPrimitive(i))) }
        val sfx=audio.getValue("sfx").jsonArray.first().jsonObject+mapOf("tag" to kotlinx.serialization.json.JsonPrimitive("木门被猛烈推开"))
        val capped=root+mapOf("audio" to kotlinx.serialization.json.JsonObject(audio+mapOf(
            "ambience" to kotlinx.serialization.json.JsonArray(six),"bgm" to kotlinx.serialization.json.JsonArray(three),
            "sfx" to kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonObject(sfx))))) )
        val result=requireNotNull(parse(kotlinx.serialization.json.JsonObject(capped).toString()).data)
        assertEquals(5,result.audio.ambience.size)
        assertEquals(2,result.audio.bgm.size)
        assertEquals(6,result.audio.sfx.single().tag.codePointCount(0,result.audio.sfx.single().tag.length))
        val emptyAudio=kotlinx.serialization.json.JsonObject(audio+mapOf("ambience" to kotlinx.serialization.json.JsonArray(emptyList())))
        assertTrue(requireNotNull(parse(kotlinx.serialization.json.JsonObject(root+mapOf("audio" to emptyAudio)).toString()).data).audio.ambience.isEmpty())
    }

    @Test fun autoAspectFlipsAreSmoothedAndKeepOneCgEdgeRun() {
        val root=kotlinx.serialization.json.Json.parseToJsonElement(example).jsonObject
        val aspects=listOf("16:9","9:16","16:9","9:16","9:16")
        val bounds=listOf(1..5,6..10,11..15,16..20,21..24)
        val shots=bounds.mapIndexed { i,range->
            kotlinx.serialization.json.buildJsonObject {
                put("shotNo",i+1);put("startLine",range.first);put("endLine",range.last)
                put("shotType",if(i==4)"cg" else "scene");put("aspect",aspects[i]);put("sceneName","室内场景$i")
                put("imagePrompt",if(i==4)"两人相遇" else "室内空景")
            }
        }
        val parsed=requireNotNull(parse(kotlinx.serialization.json.JsonObject(root+mapOf("storyboard" to kotlinx.serialization.json.JsonArray(shots))).toString()).data)
        assertTrue(parsed.storyboard.zipWithNext().count{it.first.aspect!=it.second.aspect}<=1)
        assertEquals("cg",parsed.storyboard.last().shotType)
        assertEquals(listOf("9:16","9:16"),parsed.storyboard.takeLast(2).map{it.aspect})
        assertTrue(parsed.storyboard.last().sceneName.length<=16)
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

    @Test fun normalizesFourDimensionsClampsAndDeduplicatesSfx() {
        val text = example.replace("\"line\": 11", "\"slice\": 11").replace("\"theme\": \"古风\"", "\"theme\": \"fantasy\"")
            .replace("\"夜晚\"", "\"unknown\"").replace("\"中速\"", "\"x\"").replace("\"紧张\"", "\"sad\"")
            .replace("\"holdLines\": 14", "\"holdLines\": 999").replace("\"delayMs\": 0", "\"delayMs\": 3000")
            .replace("\"anchor\": \"庙门轰地被人推开\"", "\"anchor\":\"门\"},{\"line\":11,\"pos\":\"后\",\"tag\":\"推门声\"")
        val plan = requireNotNull(parse(text).data).audio
        assertEquals("幻想·日常·悲伤·中速", plan.bgm.single().displayName)
        assertEquals(60, plan.bgm.single().hold)
        assertEquals(2000L, plan.sfx.single().delayMs)
        assertEquals(11, plan.sfx.single().para)
    }

    @Test fun sceneRejectsChapterNamesFiguresIdentitiesAndActionsWithRepairHint() {
        fun checkScene(description: String) = AudioVisualDirectorContract.validate(
            example.replace("广角中景", description), 24, setOf("guofeng_ink"), emptyMap(), emptySet(),
            characterNames = setOf("宫理（化名）", "宫理", "平树", "雪"),
        )
        for (invalid in listOf("宫理", "平树", "神父身影", "女子背影", "坐在驾驶位", "站在阴影", "剪影", "人影", "尸体",
            "男子", "拾荒者", "劫匪", "干员", "行人", "人群", "坐在副驾", "在风中祈祷", "托腮", "侧目观看", "有人开车")) {
            val outcome = checkScene("纯场景无人物，$invalid")
            assertNull(invalid, outcome.data)
            assertTrue(outcome.failReason, outcome.failReason.contains("镜1") && outcome.failReason.contains("改为 cg"))
        }
        for (valid in listOf("纯场景空镜", "雪，无人物", "不含人物", "不描绘人物", "无具体人物", "空镜无人物，无身影", "空置副驾驶座")) {
            assertNotNull(valid, checkScene(valid).data)
        }
    }

    @Test fun sceneRejectsBodyPartsAndDarkSilhouettePhrases() {
        for (word in "黑影|一袭黑衣|手部|手指|袖口|手套|翻动|扯下".split('|')) {
            assertNull(word, parse(example.replace("广角中景", "纯场景无人物，$word")).data)
            assertNotNull(word, parse(example.replace("广角中景", "纯场景无人物，不出现$word")).data)
        }
    }
}
