package io.legado.app.help.readaloud.fourstage

import io.legado.app.help.readaloud.analysis.QuoteSpeechRules
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.help.readaloud.cardfirst.CardSegmentMerger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class V12SlicerTest {
    private fun split(text: String) = QuoteSpeechRules.splitToUnits(text).map { text.substring(it.start, it.end) }
    private fun check(text: String, vararg expected: String) = assertEquals(expected.toList(), split(text))

    @Test fun V01_realInline() = check(
        "男主看到把自己从头到尾变成栾芊芊的替身女配，在“眸中闪过三分阴狠，四分怀念，二点五分嘲讽和零点五分复杂”后，把替身女配留在了身边，开始“心灰意冷”的跟替身女配日夜爆炒。",
        "男主看到把自己从头到尾变成栾芊芊的替身女配，", "在“眸中闪过三分阴狠，四分怀念，二点五分嘲讽和零点五分复杂”后，", "把替身女配留在了身边，", "开始“心灰意冷”的跟替身女配日夜爆炒。")
    @Test fun SLICER02() = check("“123”，张三，“555”", "“123”，", "张三，", "“555”")
    @Test fun SLICER03() = check("张三说道：“444”", "张三说道：", "“444”")
    @Test fun SLICER04() = check("“456。”", "“456。”")
    @Test fun SLICER05() {
        check("穿书成为《少女偶像小逃妻》里（炮灰）女配，她冷笑一声。", "穿书成为《少女偶像小逃妻》里（炮灰）女配，", "她冷笑一声。")
        check("读《书名，副标题》（注意，这里）〔甲，乙〕｛丙，丁｝［戊，己］〖庚，辛〗〈壬，癸〉。", "读《书名，副标题》（注意，这里）〔甲，乙〕｛丙，丁｝［戊，己］〖庚，辛〗〈壬，癸〉。")
    }
    @Test fun SLICER06() = check("张三喊道“救命啊！”然后转身就跑。", "张三喊道", "“救命啊！”", "然后转身就跑。")
    @Test fun SLICER07() {
        check("他就像“死了”一般瘫在地上。", "他就像“死了”一般瘫在地上。")
        check("开始【甲，乙】的计划。", "开始【甲，乙】的计划。")
        check("“勇气”的意思。", "“勇气”的意思。")
    }
    @Test fun SLICER08() = check("张三说：“他当时骂我“废物”呢。”", "张三说：", "“他当时骂我“废物”呢。”")
    @Test fun SLICER09() {
        val text = "俗话说：“人为财死。”他摇了摇头。"
        check(text, "俗话说：", "“人为财死。”", "他摇了摇头。")
        val rows = segments(text, SpeechRoleType.Narrator)
        val merged = CardSegmentMerger.merge(rows, emptyMap(), emptyMap(), emptyList())
        assertEquals(1, merged.size)
        assertEquals(text, merged.single().text)
        assertEquals("[1,2,3]", merged.single().sliceNosJson)
    }
    @Test fun SLICER10() {
        val rows = segments("张三说：“出去。”“快滚！”", SpeechRoleType.Character)
        assertEquals(3, CardSegmentMerger.merge(rows, emptyMap(), emptyMap(), emptyList()).size)
        val user = segments("他走了，门关了。", SpeechRoleType.Narrator).map { it.copy(source = SpeechResolutionSource.User.storageValue) }
        assertEquals(2, CardSegmentMerger.merge(user, emptyMap(), emptyMap(), emptyList()).size)
    }
    @Test fun SLICER11_indicesPreserved() {
        val text = "　　宫理醒来时，只觉得整条右臂一阵钻心剧痛。"
        val units = QuoteSpeechRules.splitToUnits(text)
        assertEquals(0, units.first().start)
        assertEquals(text, units.joinToString("") { text.substring(it.start, it.end) })
    }
    @Test fun SLICER12() {
        check("”。他说完就走了。", "”。他说完就走了。")
        check("。”")
        check("他走了。”", "他走了。”")
    }

    private fun segments(text: String, role: SpeechRoleType) = QuoteSpeechRules.splitToUnits(text).mapIndexed { i, unit ->
        RaSegmentEntity(id = "s$i", bookKey = "b", chapterIndex = 0, analysisId = "a",
            paragraphIndex = 0, start = unit.start, end = unit.end, chapterPosition = unit.start,
            text = text.substring(unit.start, unit.end),
            roleType = role.storageValue, characterId = if (role == SpeechRoleType.Character) "c" else null,
            sliceNoStart = i + 1, sliceNoEnd = i + 1, sliceNosJson = "[${i + 1}]")
    }
}
