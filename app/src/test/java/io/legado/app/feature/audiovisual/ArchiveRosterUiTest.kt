package io.legado.app.feature.audiovisual

import io.legado.app.domain.model.readaloud.v4.ChapterRerun
import io.legado.app.domain.model.readaloud.v4.RaChapterBuild
import io.legado.app.domain.model.readaloud.v4.RaChapterState
import io.legado.app.ui.ttssrv.BookManageUiState
import io.legado.app.ui.ttssrv.ChapterRerunSheet
import android.app.Application
import io.legado.app.support.menuEntry
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.repository.CardArchiveRow
import io.legado.app.data.repository.RaVisualRepository
import io.legado.app.domain.model.readaloud.archive.*
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.feature.audiovisual.gallery.AlbumScreen
import io.legado.app.feature.characterdetail.ArchiveFilterSheet
import io.legado.app.feature.characterdetail.BookCharacterArchiveScreen
import io.legado.app.feature.characterdetail.BookCharacterArchiveUiState
import io.legado.app.help.config.AppConfigStore
import io.legado.app.ui.theme.AppTheme
import kotlinx.collections.immutable.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN-w360dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ArchiveRosterUiTest {
    @get:Rule val compose = createComposeRule()
    private val raw = requireNotNull(javaClass.getResourceAsStream("/task25/roster.tsv")).bufferedReader().useLines {
        lines -> lines.map { it.split('\t') }.toList()
    }
    private val people = raw.map { it[0] }
    private val scope = ArchiveScope("book", "source")
    private val roster = ArchiveRoster(scope, people, raw.associate { it[0] to it[2] },
        (0..9).associateWith { n -> raw.filter { (n+1).toString() in it[3].split(',') }.map { it[0] } })
    private val rows = raw.map { CardArchiveRow(it[0],"正式编号_${it[0].toInt()+1}",it[1],persistentListOf(),it[2],"男","青年","","","") }.toImmutableList()
    private val portraits = raw.map { RaVisualRepository.Portrait(it[0],it[1],"") }.toImmutableList()
    private val filter = mutableStateOf(ArchiveFilterState())
    private val current = mutableStateOf(roster)
    private val page = mutableStateOf(0)
    private val events = mutableListOf<PlanIntent>()

    @Before fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
    }

    private fun show(engine: String) {
        val settings = AppUiConfiguration(appShell=AppShellSettings(composeEngine=engine,themeMode="1"))
        compose.setContent {
            AppTheme(settings) {
                if (page.value == 0) {
                    BookCharacterArchiveScreen(scope.bookKey, BookCharacterArchiveUiState(rows=rows,
                        roster=current.value,filter=filter.value,loading=false),{},{},{}) { key, value ->
                        assertEquals(scope,key)
                        filter.value=value
                    }
                } else {
                    AlbumScreen(AudioVisualUiState(key=ChapterKey(scope.bookKey,"url",scope.sourceKey,null),
                        portraits=portraits,roster=current.value,filter=filter.value,hasImageModels=true),
                        page.value == 2,{},{},{},{ events += it }) { filter.value=it }
                }
            }
        }
    }

    /** Read actual LazyColumn keys, including off-screen elements and all negative lookups. */
    private fun visible(tag: String): List<String> {
        val lookup = compose.onNodeWithTag(tag, useUnmergedTree=true).fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
        return compose.runOnIdle {
            people.map { it to lookup(it) }.filter { it.second >= 0 }.sortedBy { it.second }.map { it.first }
        }
    }

    @Test fun md3ArchiveAndPortraitKeys() = matrix("md3")
    @Test fun miuixArchiveAndPortraitKeys() = matrix("miuix")

    private fun matrix(engine: String) {
        show(engine)
        assertEquals(34,people.distinct().size)
        val types = listOf("核心","路人","特殊")
        var checked = 0
        for ((index,tag) in listOf("archive-list","portraits-list").withIndex()) {
            compose.runOnIdle { page.value=index }
            for (n in 0..10) for (mask in 0..7) {
                val selected = types.filterIndexed { i,_ -> mask and (1 shl i) != 0 }.toSet()
                val expected = raw.filter { (n == 0 || n.toString() in it[3].split(',')) &&
                    (mask == 0 || it[2] in selected) }.map { it[0] }
                compose.runOnIdle { filter.value = ArchiveFilterState(if (n==0) emptySet() else setOf(n-1), selected) }
                assertEquals("$engine $tag chapter=$n mask=$mask",expected,visible(tag))
                checked++
            }
            compose.runOnIdle { filter.value=ArchiveFilterState(setOf(0),setOf("核心")) }
            assertEquals(listOf("0","4"),visible(tag))
            compose.onNodeWithText("赵宴月").assertExists()
            compose.onNodeWithText("赵董事长").assertExists()
            compose.runOnIdle { current.value=roster.copy(typeOf=roster.typeOf + ("4" to "路人")) }
            assertEquals(listOf("0"),visible(tag))
            compose.runOnIdle { current.value=roster }
            assertEquals(listOf("0","4"),visible(tag))
        }
        assertEquals(176,checked)
        assertTrue(events.all { it == PlanIntent.Expand(null) })
        println("G36 $engine 2 x 88 real lists; 34 keys checked per state; no generation")
    }

    @Test fun archiveSearchAndDraftAreLocalWhileCommittedScopeAndMissingChapterAreShared() {
        show("md3")
        compose.runOnIdle { filter.value = ArchiveFilterState(setOf(0),setOf("核心")) }
        compose.onNodeWithContentDescription("筛选（2 项）").performClick()
        compose.onNodeWithTag("filter-types").performClick()
        compose.onNodeWithTag("filter-chip-路人").performClick()
        compose.onNodeWithTag("types-commit").performClick()
        compose.onNodeWithTag("filter-close").performClick()
        assertEquals(listOf("0","4"),visible("archive-list"))
        compose.onNodeWithContentDescription("搜索").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("董事")
        assertEquals(listOf("4"),visible("archive-list"))
        compose.onNodeWithText("声线：未配音").assertExists()
        compose.runOnIdle { page.value=1 }
        assertEquals(listOf("0","4"),visible("portraits-list"))
        compose.onAllNodesWithText("尚无立绘").assertCountEquals(2)
        compose.onNodeWithTag("filter-type-核心").performClick()
        assertEquals(roster.chapterIds.getValue(0),visible("portraits-list"))
        compose.runOnIdle { current.value=roster.copy(chapterIds=roster.chapterIds - 0) }
        assertTrue(visible("portraits-list").isEmpty())
        compose.onNodeWithTag("filter-chapter-chip").performClick()
        assertEquals(people,visible("portraits-list"))
        compose.runOnIdle { page.value=2 }
        compose.onNodeWithText("切换章节").assertExists()
        compose.onNodeWithContentDescription("筛选").assertDoesNotExist()
        assertTrue(events.all { it == PlanIntent.Expand(null) })
    }

    @Test fun longDirectorySearchPicksAnIndexNotTheDuplicateLabel() {
        val long = roster.copy(chapterIds=(0..1199).associateWith { roster.chapterIds.getValue(it%10) })
        val picked = mutableListOf<ArchiveFilterState>()
        compose.setContent { AppTheme(AppUiConfiguration(appShell=AppShellSettings(composeEngine="md3",themeMode="1"))) {
            ArchiveFilterSheet(long,{ if (it in 1198..1199) "番外·归家" else "正文${it+1}" },ArchiveFilterState(),{}) { picked += it }
        } }
        compose.onNodeWithTag("filter-pick-chapter").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("1200")
        compose.onNodeWithTag("chapter-1199").assertExists()
        compose.onNodeWithTag("chapter-1198").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextReplacement("归家")
        compose.onNodeWithTag("chapter-1198").assertExists()
        compose.onNodeWithTag("chapter-1199").performClick()
        assertTrue(picked.isEmpty())
        compose.onNodeWithTag("chapters-commit").performClick()
        compose.onNodeWithTag("filter-types").performClick()
        compose.onNodeWithTag("filter-chip-核心").performClick()
        compose.onNodeWithTag("types-commit").performClick()
        assertTrue(picked.isEmpty())
        compose.onNodeWithTag("filter-confirm").performClick()
        compose.runOnIdle { assertEquals(listOf(ArchiveFilterState(setOf(1199),setOf("核心"))),picked) }
    }

    @Test fun manualGenerationRequiresAnIndependentPlannedChapterAndFilterNeverEnqueues() {
        val settings = AppUiConfiguration(appShell=AppShellSettings(composeEngine="md3",themeMode="1"))
        val state = AudioVisualUiState(key=ChapterKey(scope.bookKey,"url",scope.sourceKey,null),
            portraits=portraits,roster=roster,filter=ArchiveFilterState(setOf(0),setOf("核心")),
            portraitTargets=persistentListOf(5,7),hasImageModels=true)
        compose.setContent { AppTheme(settings) { AlbumScreen(state,false,{},{},{},{ events += it }) } }
        compose.onAllNodesWithText("生图")[0].performClick()
        assertTrue(events.all { it == PlanIntent.Expand(null) })
        compose.onNodeWithTag("chapter-0").assertDoesNotExist()
        compose.onNodeWithTag("chapter-5").performClick()
        compose.runOnIdle { assertTrue(events.all { it == PlanIntent.Expand(null) }) }
        compose.onNodeWithTag("chapters-commit").performClick()
        compose.runOnIdle {
            assertEquals(listOf(PlanIntent.GeneratePortrait("0",5)),events.filterNot { it == PlanIntent.Expand(null) })
        }
    }

    @Test fun visualSearchSelectsOnlyHitsAndKeepsSelectionsOutsideTheQuery() {
        val results = mutableListOf<Set<Int>>()
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
                ChapterRerunSheet(true, listOf(0, 1, 2, 3), 0,
                    { listOf("开始", "听雨", "归家", "归家")[it] }, {},
                    shortLabel = { if (it == 1) "楔子" else "第${it + 1}章" }) { result, full ->
                    assertFalse(full)
                    results += result
                }
            }
        }
        val search = compose.onNode(hasSetTextAction())
        search.performTextReplacement("归家")
        compose.onNodeWithText("全选").performClick()
        compose.onNodeWithText("已选 3").assertExists()
        compose.onNodeWithText("取消全选").performClick()
        compose.onNodeWithText("已选 1").assertExists()
        search.performTextReplacement("楔子")
        compose.onNodeWithTag("rerun-1").performClick().assertIsSelected()
        compose.onNodeWithText("第1章 ×").performClick()
        search.performTextReplacement("4")
        compose.onNodeWithTag("rerun-2").assertDoesNotExist()
        compose.onNodeWithTag("rerun-3").performClick()
        search.performTextReplacement("无匹配")
        compose.onNodeWithText("没有匹配的章节").assertIsDisplayed()
        compose.onNodeWithText("全选").performClick()
        compose.runOnIdle { assertTrue(results.isEmpty()) }
        compose.onNodeWithTag("rerun-save").performClick()
        compose.runOnIdle { assertEquals(setOf(1, 3), results.single()) }
    }

    @Test fun chapterRerunExtensionIsOptInAndCannotLeakAcrossModeChangeOrDismissal() {
        val roots = listOf(0, 1, 3, 4, 6).map { ch ->
            val script = ch <= 3
            RaChapterBuild("b", "s", ch, state = if (script) RaChapterState.SCRIPT_READY else RaChapterState.CARDS_READY,
                analysisId = if (script) "script-$ch" else null, cardBuildId = "cards-$ch", publicationId = "pub-$ch")
        }
        val state = BookManageUiState(currentBookKey = "b", currentSourceKey = "s", currentBookUrl = "url", roots = roots)
        val open = mutableStateOf(true)
        val results = mutableListOf<ChapterRerun>()
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
                if (open.value) ChapterRerunSheet(false, listOf(0,1,3), 1, { "第${it + 1}章" },
                    { open.value = false }, state, { results += it; open.value = false }) { _, _ -> fail("不得跳过预览") }
            }
        }
        val more = "顺带重做后续章节"
        val full = "重做人物卡和剧本"
        val list = compose.onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        fun mode(label: String) {
            compose.onNodeWithTag("rerun-mode").performClick()
            compose.onNode(menuEntry(label)).performClick()
            compose.onNodeWithTag("rerun-mode").assert(hasText(label))
        }
        fun pickCardOnly() {
            list.performScrollToNode(hasTestTag("rerun-4"))
            compose.onNodeWithTag("rerun-4").assert(hasText("仅卡")).performClick().assertIsSelected()
            list.performScrollToIndex(0)
        }
        compose.onNodeWithText(more).assertDoesNotExist()
        mode(full)
        pickCardOnly()
        compose.onNodeWithText("追加 0 章", substring = true).assertExists()
        compose.onNodeWithText(more).assertIsOff().performClick().assertIsOn()
        compose.onNodeWithText("追加 2 章（仅卡 1，含剧本 1）", substring = true).assertExists()
        mode("仅重做剧本")
        compose.onNodeWithText(more).assertDoesNotExist()
        compose.onNodeWithText("已选 1").assertExists()
        compose.onNodeWithTag("rerun-4").assertDoesNotExist()
        listOf(0, 1, 3).forEach { compose.onNodeWithTag("rerun-$it").assertExists() }
        mode(full)
        compose.onNodeWithText("追加 0 章", substring = true).assertExists()
        compose.onNodeWithText(more).assertIsOff().performClick()
        compose.runOnIdle { open.value = false; assertTrue(results.isEmpty()) }
        compose.onNodeWithTag("rerun-save").assertDoesNotExist()
        compose.runOnIdle { open.value = true }
        mode(full)
        pickCardOnly()
        compose.onNodeWithTag("rerun-save").assertIsEnabled().performClick()
        compose.runOnIdle {
            val result = results.single()
            assertTrue(result.full)
            assertFalse(result.extend)
            assertEquals(listOf(1,4), result.parents.map { it.chapterIndex })
        }
    }
}
