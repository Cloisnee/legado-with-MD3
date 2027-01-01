package io.legado.app.data.repository

import android.app.Application
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class VoiceOrderTest {
    private fun group(id: Long, paths: List<String>) = GroupRow("池$id", paths.mapIndexed { i, path ->
        EntryRow(i+1L, "a", "tag", "rule", "tagName", "plug", "zh", "voice", path, 1f, 1f, 1f, id)
    }, id)
    private val tree = VoiceTree(listOf(group(1,listOf("a","b","a","")),group(2,listOf("a","b"))))

    @Test fun selectedChildrenNeverImplicitlyBecomeHeaders() {
        val all = tree.ids("p1")
        val leaves = VoiceSelection(all)
        assertEquals(all,tree.roots(leaves))
        val pool = tree.select(leaves,"p1",all)
        assertEquals(setOf("p1"),tree.roots(pool))
        val partial = tree.select(pool,"g1_e1",all - "g1_e1")
        assertEquals(all - "g1_e1",tree.roots(partial))
        assertEquals(setOf("c1|a"),tree.roots(tree.select(VoiceSelection(),"c1|a",tree.ids("c1|a"))))
        assertEquals(setOf("g1_e2"),tree.roots(VoiceSelection(tree.ids("c1|b"))))
    }

    @Test fun foldedParentsAndDirectEntriesAreNotDropTargetsForOtherLevels() {
        assertEquals(listOf("p1","p2"),tree.visible(emptySet(),null))
        assertEquals(listOf("p1","g1_e4","c1|a","g1_e1","g1_e3","c1|b","p2"),tree.visible(setOf("p1","c1|a"),null))
        assertNull(tree.drag("c1|a","c2|b",emptySet(),null))
        assertNull(tree.drag("g1_e1","g1_e4",emptySet(),null))
        assertNull(tree.drag("g1_e1","g1_e3",setOf("g1_e1","p2"),null))
        assertNull(tree.drag("g1_e1","g1_e3",setOf("g1_e1","g2_e1"),null))
        assertNull(tree.drag("g1_e1","g1_e3",setOf("g1_e1","g1_e3"),null))
        assertEquals(listOf("g1_e3","g1_e1"),tree.drag("g1_e1","g1_e3",setOf("p2"),null)!!.after)
        assertEquals(listOf("p2","p1"),tree.visible(emptySet(),tree.drag("p1","p2",emptySet(),null)))
        assertEquals(listOf("c1|b","c1|a"),tree.drag("c1|a","c1|b",emptySet(),null)!!.after)
    }

    @Test fun largeBankAndDiscontinuousDragUseSourceOrderBothWays() {
        val large = VoiceTree(listOf(group(9,List(4425){"分组"})))
        val ordered = large.visible(setOf("p9","c9|分组"),null).drop(2)
        assertEquals(4425,ordered.size)
        val chosen = linkedSetOf(ordered[4100],ordered[1],ordered[7])
        val down = large.drag(ordered[7],ordered.last(),chosen,null)!!
        assertEquals(ordered.filterNot(chosen::contains) + ordered.filter(chosen::contains),down.after)
        assertEquals(ordered.filter(chosen::contains) + ordered.filterNot(chosen::contains),large.drag(ordered[7],ordered.first(),chosen,down)!!.after)
        assertEquals(listOf("b","d","a","c"),listOf("a","b","c","d").moveBlock("d","a", setOf("d","b")))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class VoiceOrderJsonTest {
    private fun source() = JSONArray("""[{"group":{"id":1,"name":"一","roleType":"核心"},"list":[
        {"id":1,"categoryPath":"男","config":{"speechRule":{},"extra":45}}, {"future":true},
        {"id":2,"categoryPath":"女","config":{"speechRule":{}}}, {"id":3,"categoryPath":"男","config":{"speechRule":{}}}]},
        {"group":{"id":2,"name":"二"},"list":[{"id":1,"categoryPath":"男","config":{"speechRule":{}}}]}]""")
    @Test fun repeatImportReloadReorderRenameMoveAndDeletePreserveIdentityAndUnknownRows() = kotlinx.coroutines.runBlocking {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val store = com.github.jing332.tts.store.TtsConfigStore
        val file = store.voicesFile(app)
        val saved = file.takeIf { it.exists() }?.readText()
        try {
            val repo = TtsServerCenterRepository(app)
            store.publish(file,saved,"[]")
            val json = """[{"group":{"name":"测试池","id":"core","roleType":"核心"},"list":[
                {"id":"voice-A","categoryPath":"甲","config":{"speechRule":{"tag":"男青年01"}}},
                {"id":"voice-B","categoryPath":"甲","config":{"speechRule":{"tag":"男青年02"}}},
                {"config":{"speechRule":{"tag":"男青年03"}}},{"future":true}]}]"""
            repeat(2) { assertTrue(repo.importVoices(json).startsWith("导入配置列表完成")) }
            val group = repo.loadGroups().single()
            val tree = VoiceTree(listOf(group))
            assertEquals(3, tree.entries.size)
            val (a,b) = group.entries.map { entryKey(group.groupId,it.id) }
            val move = requireNotNull(tree.drag(a,b,emptySet(),null))
            val before = file.readText()
            assertTrue(repo.saveOrder(listOf(move)))
            assertFalse(repo.saveOrder(listOf(move)))
            assertTrue(runCatching { store.publish(file,before,"[]") }.isFailure)
            assertEquals(listOf("男青年02","男青年01","男青年03"), repo.loadGroups().single().entries.map { it.tag })
            assertTrue(repo.renameVoiceGroup(group.groupId,"甲","乙",true))
            assertEquals("乙",repo.loadGroups().single().entries.first().categoryPath)
            assertEquals(1,repo.moveEntriesToGroup(setOf(a),"新组","丙").first)
            assertEquals("丙",repo.loadGroups().last().entries.single().categoryPath)
            assertFalse(repo.deleteEntries(setOf(a,b)))
            assertTrue(repo.deleteEntries(setOf(b)))
            val raw = JSONArray(file.readText())
            assertEquals("core",raw.getJSONObject(0).getJSONObject("group").getString("id"))
            assertTrue(raw.getJSONObject(0).getJSONArray("list").getJSONObject(1).getBoolean("future"))
            assertEquals("voice-A",raw.getJSONObject(1).getJSONArray("list").getJSONObject(0).getString("id"))
        } finally {
            if (saved == null) file.delete() else store.publish(file,file.readText(),saved)
        }
        Unit
    }

    @Test fun serializedOrderKeepsUnknownSlotsAndUnaffectedPools() {
        val raw = source()
        val other = raw.getJSONObject(1).toString()
        val entries = VoiceOrder(VoiceParent(VoiceLevel.ENTRY,1,"男"),listOf("g1_e1","g1_e3"),listOf("g1_e3","g1_e1"))
        VoiceOrderJson.apply(raw,listOf(entries))
        assertTrue(runCatching { VoiceOrderJson.apply(raw,listOf(entries)) }.isFailure)
        VoiceOrderJson.apply(raw,listOf(VoiceOrder(VoiceParent(VoiceLevel.CATEGORY,1),listOf("c1|男","c1|女"),listOf("c1|女","c1|男"))))
        assertTrue(runCatching { VoiceOrderJson.rename(raw,1,"男","女",true) }.isFailure)
        assertTrue(runCatching { VoiceOrderJson.rename(raw,1,"一","二",false) }.isFailure)
        VoiceOrderJson.rename(raw,1,"男","少年",true)
        VoiceOrderJson.apply(raw,listOf(VoiceOrder(VoiceParent(VoiceLevel.POOL),listOf("p1","p2"),listOf("p2","p1"))))
        val disk = JSONArray(raw.toString())
        assertEquals(other,disk.getJSONObject(0).apply { getJSONObject("group").remove("order") }.toString())
        assertEquals("核心",disk.getJSONObject(1).getJSONObject("group").getString("roleType"))
        val list = disk.getJSONObject(1).getJSONArray("list")
        assertTrue(list.getJSONObject(1).getBoolean("future"))
        assertEquals(listOf(2,3,1),listOf(0,2,3).map { list.getJSONObject(it).getInt("id") })
        assertEquals("少年",list.getJSONObject(2).getString("categoryPath"))
        assertEquals(45,list.getJSONObject(3).getJSONObject("config").getInt("extra"))
    }
    @Test fun duplicateIdsRejectedAndMissingIdsAllocatedBeforeImport() {
        val raw = source()
        VoiceOrderJson.checkImport(raw)
        assertTrue(raw.getJSONObject(0).getJSONArray("list").getJSONObject(1).getLong("id") != 0L)
        raw.getJSONObject(1).getJSONObject("group").put("id",1)
        assertTrue(runCatching { VoiceOrderJson.checkImport(raw) }.isFailure)
        val plugins = JSONArray("""[{"pluginId":"A","x":1},{"hidden":true},{"id":"B"}]""")
        VoiceOrderJson.apply(plugins,listOf(VoiceOrder(pluginParent,listOf("A","B"),listOf("B","A"))))
        assertEquals(1,plugins.getJSONObject(2).getInt("x"))
        assertTrue(plugins.getJSONObject(1).getBoolean("hidden"))
    }
}
