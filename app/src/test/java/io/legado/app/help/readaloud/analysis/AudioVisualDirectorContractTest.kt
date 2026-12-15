package io.legado.app.help.readaloud.analysis

import android.app.Application
import io.legado.app.help.readaloud.audio.AudioDirectorPrompt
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
        for (invalid in listOf(example.replace("guofeng_ink", "unknown"), example.replace("\"line\": 11", "\"line\": 25"),
            example.replace("\"startLine\": 11", "\"startLine\": 14"), example.replace("\"line\": 1,", "\"line\": 1, \"line\": 2,"),
            example.replace("无人物特写", "人物特写"), example.replace("\"shotNo\": 2", "\"shotNo\": 5"),
            example.replace("\"line\": 1,", "\"slice\": 0,"), example.replace("\"line\": 11", "\"line\": 2.2"))) {
            assertNull(invalid, parse(invalid).data)
        }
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
}
