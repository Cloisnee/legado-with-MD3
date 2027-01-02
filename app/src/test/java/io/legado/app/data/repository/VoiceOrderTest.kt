package io.legado.app.data.repository

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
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

    @Test fun badgesShowOnlyPlayableIdentitiesEvenWhenTheFirstRowIsDisabled() {
        val template = group(1, listOf("")).entries.single()
        fun row(id: Long, tag: String, plugin: String = "on", enabled: Boolean = true) =
            template.copy(id = id, tag = tag, pluginId = plugin, enabled = enabled)
        val narrator = GroupRow("解说", listOf(row(1, "旁白01", enabled = false), row(2, "旁白02", "off"),
            row(3, "旁白03", "gone"), row(4, "旁白04"), row(5, "旁白05")), 1, "旁白")
        val dialog = GroupRow("对话", listOf(row(1, "duihuaA01"), row(2, "duihuaB01", "off"),
            row(3, "duihuaA01"), row(4, "duihuaB02")), 2, "默认对话")
        val groups = listOf(narrator, dialog)
        val banks = setOf("解说", "对话")
        val (first, random) = effectiveVoiceKeys(groups, banks, setOf("on"))
        assertEquals(entryKey(1, 4), first)
        assertEquals(setOf(entryKey(2, 1), entryKey(2, 4)), random)
        assertEquals(null to emptySet<String>(), effectiveVoiceKeys(groups, banks, emptySet()))
        assertEquals(null to emptySet<String>(), effectiveVoiceKeys(groups, emptySet(), setOf("on")))
    }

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

    @Test fun pluginBatchesRejectMissingOrDuplicatedSelectionsAndKeepOpaqueSlots() = kotlinx.coroutines.runBlocking {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val repo = TtsServerCenterRepository(app)
        val store = com.github.jing332.tts.store.TtsConfigStore
        val file = store.pluginsFile(app)
        val saved = file.takeIf { it.exists() }?.readText()
        try {
            val raw = """[{"pluginId":"a","userVars":{"k":"v"}},42,{"future":1},{"future":2},{"id":"b"}]"""
            store.publish(file, saved, raw)
            assertFalse(repo.deletePlugins(setOf("a", "gone")))
            assertFalse(repo.setPluginsEnabled(setOf("a", "gone"), false))
            assertEquals(raw, file.readText())
            assertTrue(repo.setPluginsEnabled(setOf("a", "b"), false))
            assertEquals(listOf(false, false), repo.loadPlugins().map { it.enabled })
            val patch = JSONArray("""[{"pluginId":"a","code":"test"}]""")
            assertEquals(Triple(0, 1, 0), store.importPlugins(app, patch))
            val merged = JSONArray(file.readText())
            assertEquals("v", merged.getJSONObject(0).getJSONObject("userVars").getString("k"))
            assertEquals(42, merged.getInt(1))
            assertTrue(repo.deletePlugins(setOf("a", "b")))
            assertEquals("""[42,{"future":1},{"future":2}]""", file.readText())
            val dup = """[{"pluginId":"a"},{"id":"a"}]"""
            store.publish(file, file.readText(), dup)
            assertFalse(repo.deletePlugins(setOf("a")))
            assertFalse(repo.setPluginsEnabled(setOf("a"), true))
            assertTrue(runCatching { store.importPlugins(app, patch) }.isFailure)
            assertEquals(dup, file.readText())
        } finally {
            if (saved == null) file.delete() else store.publish(file, file.readText(), saved)
        }
        Unit
    }

    @Test fun previewSelectionAndPlaybackAgreeWhenEarlierEntriesAreDisabled() = kotlinx.coroutines.runBlocking {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val pool = ReadAloudVoicePoolRepository(app)
        val store = com.github.jing332.tts.store.TtsConfigStore
        val voices = store.voicesFile(app)
        val plugins = store.pluginsFile(app)
        val active = java.io.File(store.storeDir(app), "readaloud_ext.json")
        val saved = listOf(voices, plugins, active).associateWith { f -> f.takeIf { it.exists() }?.readText() }
        try {
            active.writeText("""{"activeVoiceBanks":["核心"]}""")
            store.publish(plugins, saved[plugins], """[{"pluginId":"off","enabled":false},{"pluginId":"on","isEnabled":true}]""")
            fun row(id: String, tag: String, plugin: String, enabled: Boolean) = JSONObject().put("id", id)
                .put("isEnabled", enabled).put("config", JSONObject().put("speechRule", JSONObject().put("tag", tag))
                    .put("source", JSONObject().put("pluginId", plugin).put("voice", id)))
            val tag = "男青年01"
            val rows = JSONArray().put(row("removed", tag, "gone", true))
                .put(row("A",tag,"on",false)).put(row("B",tag,"off",true))
                .put(row("C",tag,"on",true)).put(row("D",tag,"on",true)).put(row("E","男青年02","off",true))
            val group = JSONObject().put("group", JSONObject().put("name", "核心").put("id", "core")).put("list", rows)
            store.publish(voices, saved[voices], JSONArray().put(group).toString())
            val before = voices.readText()
            assertEquals(listOf(tag), pool.loadVoiceTagPool())
            assertEquals(listOf(tag), pool.loadActiveVoiceGroups().single().tags)
            val picked = requireNotNull(pool.activeEntry(tag))
            assertEquals("C", picked.getString("id"))
            assertEquals("C" to picked.getJSONObject("config").toString(), pool.loadActivePoolTagEntries().getValue(tag))
            assertNull(pool.activeEntry("男青年02"))
            val repo = TtsServerCenterRepository(app)
            assertTrue(repo.setPluginsEnabled(setOf("on"), false))
            assertTrue(pool.loadActiveVoiceGroups().isEmpty())
            assertTrue(pool.loadVoiceTagPool().isEmpty())
            assertNull(pool.activeEntry(tag))
            assertTrue(pool.loadActivePoolTagEntries().isEmpty())
            assertTrue(repo.setPluginsEnabled(setOf("off"), true))
            assertEquals(listOf(tag, "男青年02"), pool.loadActiveVoiceGroups().single().tags)
            assertEquals("B", pool.loadActivePoolTagEntries().getValue(tag).first)
            assertEquals("B", pool.activeEntry(tag)?.getString("id"))
            assertEquals(before, voices.readText())
        } finally {
            saved.forEach { (file, text) ->
                if (text == null) file.delete() else if (file == active) file.writeText(text)
                else store.publish(file, file.readText(), text)
            }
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
