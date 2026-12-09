package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.model.readaloud.VoiceGroupInfo
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfile
import io.legado.app.help.readaloud.analysis.v4.BalancedVoicePool
import org.junit.Assert.*
import org.junit.Test

class V12VoiceCastingTest {
    private fun pool(vararg pairs: Pair<String, List<String>>) = pairs.map { (role, tags) -> VoiceGroupInfo(role, role, tags) }

    @Test fun V23_threeVoicesSixActorsUseExactlyTwiceNoDowngrade() {
        repeat(40) {
            val allocator = BalancedVoicePool(pool("核心" to listOf("男青年01", "男青年02", "男青年03"),
                "默认对话" to listOf("duihuaA01")), emptyList())
            val selected = (1..6).map { allocator.pick("核心", "男", "青年") }.groupingBy { it }.eachCount()
            assertEquals(mapOf("男青年01" to 2, "男青年02" to 2, "男青年03" to 2), selected)
        }
    }
    @Test fun V23_existingAllProfileKindsCountAndNonemptyTierNeverFallsBack() {
        val existing = listOf(
            RaVoiceProfile("p1", "b", "c1", voiceTag = "男老年01"),
            RaVoiceProfile("p2", "b", "c2", voiceTag = "男老年01"),
            RaVoiceProfile("p3", "b", "c3", voiceTag = "男老年02"),
        )
        val allocator = BalancedVoicePool(pool("核心" to listOf("男老年01", "男老年02", "男中年01")), existing)
        assertEquals("男老年02", allocator.pick("核心", "男", "老年"))
        assertTrue((1..20).all { allocator.pick("核心", "男", "老年").startsWith("男老年") })
    }
    @Test fun V24_femaleChildFallsBackTeenThenYoungOnlyForEmptyTier() {
        assertEquals("少女01", BalancedVoicePool(pool("核心" to listOf("少女01", "女青年01")), emptyList()).pick("核心", "女", "幼年"))
        assertEquals("女青年01", BalancedVoicePool(pool("核心" to listOf("女青年01")), emptyList()).pick("核心", "女", "幼年"))
        assertEquals("女童01", BalancedVoicePool(pool("核心" to listOf("女童01", "少女01")), emptyList()).pick("核心", "女", "幼年"))
    }
    @Test fun V24_oldFallsBackMiddleThenYoung() {
        assertEquals("男中年01", BalancedVoicePool(pool("核心" to listOf("男中年01", "男青年01")), emptyList()).pick("核心", "男", "老年"))
        assertEquals("男青年01", BalancedVoicePool(pool("核心" to listOf("男青年01")), emptyList()).pick("核心", "男", "老年"))
    }
    @Test fun V24_passerbyTriesOwnNeighbourBeforeCoreThenDefault() {
        assertEquals("路人少女01", BalancedVoicePool(pool("路人" to listOf("路人少女01"), "核心" to listOf("女童01")), emptyList()).pick("路人", "女", "幼年"))
        assertEquals("女童01", BalancedVoicePool(pool("核心" to listOf("女童01")), emptyList()).pick("路人", "女", "幼年"))
        assertEquals("duihuaB01", BalancedVoicePool(pool("默认对话" to listOf("duihuaB01")), emptyList()).pick("路人", "女", "幼年"))
        assertEquals("", BalancedVoicePool(emptyList(), emptyList()).pick("核心", "女", "幼年"))
    }
    @Test fun V24_specialFallsBackCoreYoungThenDefault() {
        assertEquals("特殊女01", BalancedVoicePool(pool("特殊" to listOf("特殊女01"), "核心" to listOf("女青年01")), emptyList()).pick("特殊", "女", "老年"))
        assertEquals("女青年01", BalancedVoicePool(pool("核心" to listOf("女青年01")), emptyList()).pick("特殊", "女", "幼年"))
        assertEquals("duihuaA01", BalancedVoicePool(pool("默认对话" to listOf("duihuaA01")), emptyList()).pick("特殊", "男", "青年"))
    }
}
