package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.model.readaloud.VoiceGroupInfo
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.help.readaloud.cardfirst.CardVoiceCasting
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class V12VoiceCastingTest {
    private lateinit var db: io.legado.app.data.AppDatabase
    private lateinit var fixture: io.legado.app.support.CardFirstRoomFixture
    private lateinit var app: android.app.Application
    private lateinit var base: java.io.File
    @org.junit.Before fun setUp() {
        app = androidx.test.core.app.ApplicationProvider.getApplicationContext()
        base = com.github.jing332.compat.fs.TtsDirProvider.baseDir(app)
        db = androidx.room.Room.inMemoryDatabaseBuilder(app, io.legado.app.data.AppDatabase::class.java)
            .allowMainThreadQueries().build()
        fixture = io.legado.app.support.CardFirstRoomFixture(db)
    }
    @org.junit.After fun tearDown() { db.close(); java.io.File(base, "_store/readaloud_ext.json").delete()
        com.github.jing332.tts.store.TtsConfigStore.voicesFile(app).delete() }
    private fun allocator(groups: List<VoiceGroupInfo>, existing: List<RaCardVoiceEntity>): Picker = kotlinx.coroutines.runBlocking {
        db.characterCardDao.deleteVoicesOfBook("b")
        existing.forEach { fixture.cards.bindVoice(it) }
        java.io.File(base, "_store").mkdirs()
        java.io.File(base, "_store/readaloud_ext.json").writeText(org.json.JSONObject().put("activeVoiceBanks", org.json.JSONArray(groups.map { it.name })).toString())
        com.github.jing332.tts.store.TtsConfigStore.voicesFile(app).writeText(org.json.JSONArray(groups.mapIndexed { index, g ->
            org.json.JSONObject().put("group", org.json.JSONObject().put("id", "g$index").put("name",g.name).put("roleType",g.roleType))
                .put("list", org.json.JSONArray(g.tags.map { tag -> org.json.JSONObject().put("id",tag).put("isEnabled",true)
                    .put("config",org.json.JSONObject().put("speechRule",org.json.JSONObject().put("tag",tag))) }))
        }).toString())
        Picker(CardVoiceCasting(io.legado.app.data.repository.ReadAloudVoicePoolRepository(app), fixture.cards, db, fixture.gate))
    }
    private inner class Picker(val casting: CardVoiceCasting) {
        private var sequence = 0
        fun pick(role: String, gender: String, age: String): String = kotlinx.coroutines.runBlocking {
            val card = fixture.cards.createCard("b", "角色${sequence++}", role, gender, age, 0, emptyList())
            val document = requireNotNull(fixture.cards.document(card))
            requireNotNull(casting.ensureBindings("b", listOf(CardVoiceCasting.UsedCard(card.internalId,document)), "第1章", fixture.gate.generation()))
                .getValue(card.internalId).voiceTag
        }
    }
    private fun pool(vararg pairs: Pair<String, List<String>>) = pairs.map { (role, tags) -> VoiceGroupInfo(role, role, tags) }

    @Test fun V23_threeVoicesSixActorsUseExactlyTwiceNoDowngrade() {
        repeat(40) {
            val allocator = allocator(pool("核心" to listOf("男青年01", "男青年02", "男青年03"),
                "默认对话" to listOf("duihuaA01")), emptyList())
            val selected = (1..6).map { allocator.pick("核心", "男", "青年") }.groupingBy { it }.eachCount()
            assertEquals(mapOf("男青年01" to 2, "男青年02" to 2, "男青年03" to 2), selected)
        }
    }
    @Test fun V23_existingAllProfileKindsCountAndNonemptyTierNeverFallsBack() {
        val existing = listOf(
            RaCardVoiceEntity("c1", "b", voiceTag = "男老年01"),
            RaCardVoiceEntity("c2", "b", voiceTag = "男老年01"),
            RaCardVoiceEntity("c3", "b", voiceTag = "男老年02"),
        )
        val allocator = allocator(pool("核心" to listOf("男老年01", "男老年02", "男中年01")), existing)
        assertEquals("男老年02", allocator.pick("核心", "男", "老年"))
        assertTrue((1..20).all { allocator.pick("核心", "男", "老年").startsWith("男老年") })
    }
    @Test fun V24_femaleChildFallsBackTeenThenYoungOnlyForEmptyTier() {
        assertEquals("少女01", allocator(pool("核心" to listOf("少女01", "女青年01")), emptyList()).pick("核心", "女", "幼年"))
        assertEquals("女青年01", allocator(pool("核心" to listOf("女青年01")), emptyList()).pick("核心", "女", "幼年"))
        assertEquals("女童01", allocator(pool("核心" to listOf("女童01", "少女01")), emptyList()).pick("核心", "女", "幼年"))
    }
    @Test fun V24_oldFallsBackMiddleThenYoung() {
        assertEquals("男中年01", allocator(pool("核心" to listOf("男中年01", "男青年01")), emptyList()).pick("核心", "男", "老年"))
        assertEquals("男青年01", allocator(pool("核心" to listOf("男青年01")), emptyList()).pick("核心", "男", "老年"))
    }
    @Test fun V24_passerbyTriesOwnNeighbourBeforeCoreThenDefault() {
        assertEquals("路人少女01", allocator(pool("路人" to listOf("路人少女01"), "核心" to listOf("女童01")), emptyList()).pick("路人", "女", "幼年"))
        assertEquals("", allocator(pool("核心" to listOf("女童01")), emptyList()).pick("路人", "女", "幼年"))
        assertEquals("duihuaB09", allocator(pool("默认对话" to listOf("duihuaB09"), "核心" to listOf("女童01")), emptyList()).pick("路人", "女", "幼年"))
        assertEquals("duihuaB01", allocator(pool("默认对话" to listOf("duihuaB01")), emptyList()).pick("路人", "女", "幼年"))
        assertEquals("", allocator(emptyList(), emptyList()).pick("核心", "女", "幼年"))
    }
    @Test fun V24_specialFallsBackCoreYoungThenDefault() {
        assertEquals("特殊女01", allocator(pool("特殊" to listOf("特殊女01"), "核心" to listOf("女青年01")), emptyList()).pick("特殊", "女", "老年"))
        assertEquals("", allocator(pool("核心" to listOf("女青年01")), emptyList()).pick("特殊", "女", "幼年"))
        assertEquals("duihuaB09", allocator(pool("默认对话" to listOf("duihuaB09"), "核心" to listOf("女青年01")), emptyList()).pick("特殊", "女", "幼年"))
        assertEquals("duihuaA01", allocator(pool("默认对话" to listOf("duihuaA01")), emptyList()).pick("特殊", "男", "青年"))
    }
}
