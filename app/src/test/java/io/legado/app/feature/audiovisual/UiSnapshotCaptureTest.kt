package io.legado.app.feature.audiovisual

import android.app.Application
import io.legado.app.support.menuEntry
import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import io.legado.app.ui.widget.components.log.LogDetailSheet
import io.legado.app.domain.model.readaloud.v4.RaCharacter
import androidx.compose.ui.test.*
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import coil3.EventListener
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.decode.BitmapFactoryDecoder
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.request.crossfade
import io.legado.app.data.entities.readaloud.RaChapterAnalysisEntity
import io.legado.app.data.entities.readaloud.RaChapterCardsEntity
import io.legado.app.data.entities.readaloud.RaChapterSliceEntity
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.data.repository.RaVisualRepository
import io.legado.app.domain.model.readaloud.cards.*
import io.legado.app.domain.model.settings.*
import io.legado.app.feature.audiovisual.gallery.*
import io.legado.app.feature.audiovisual.theater.*
import io.legado.app.feature.characterdetail.*
import io.legado.app.help.config.AppConfigStore
import io.legado.app.help.readaloud.visual.VisualStyleStore
import io.legado.app.support.CardFirstIntegrationFixture
import io.legado.app.ui.book.cache.manage.*
import io.legado.app.ui.theme.AppTheme
import io.legado.app.ui.ttssrv.CinemaActions
import io.legado.app.ui.ttssrv.ChapterRerunSheet
import io.legado.app.ui.ttssrv.RoleScriptTabRow
import kotlinx.collections.immutable.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import splitties.init.injectAsAppCtx
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN-w360dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class UiSnapshotCaptureTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val settings = AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))
    private val scene = mutableStateOf(0)
    private lateinit var output: File
    private var fixture: CardFirstIntegrationFixture? = null
    private var fixtureCard: String? = null

    @Before fun setup() {
        app.injectAsAppCtx()
        AppConfigStore.init(app)
        output = snapshotOutput()
        compose.activity.enableEdgeToEdge()
        assertTrue(output.mkdirs() || output.isDirectory)
    }

    @After fun cleanup() { fixture?.close() }

    private fun snapshotOutput(): File {
        System.getProperty("ui.snapshot.dir")?.let { return File(it).absoluteFile }
        val working = File(System.getProperty("user.dir") ?: ".").canonicalFile
        val appDirectory = when {
            working.name == "app" && File(working, "build.gradle.kts").isFile -> working
            File(working, "app/build.gradle.kts").isFile -> File(working, "app")
            else -> generateSequence(working.parentFile) { it.parentFile }
                .mapNotNull { root -> File(root, "app").takeIf { File(it, "build.gradle.kts").isFile } }
                .firstOrNull() ?: error("Cannot locate app module from ${working.path}")
        }
        return File(appDirectory, "build/test-results/testAppDebugUnitTest/ui-snapshots")
    }

    private fun host() {
        compose.setContent {
            AppTheme(settings) {
                when (scene.value) {
                    1 -> AudioVisualTheaterScreen(
                        TheaterUiState(loading = false, imagePath = PREVIEW_ASSET, isNarrator = false,
                            speakerName = "林砚", dialogueText = "雨势渐急。", portraitPath = PREVIEW_ASSET,
                            controlsVisible = true, chapterTitle = "第一章", motion = TheaterMotion("none", 220)),
                        true, {}, {},
                    )
                    3 -> AudioVisualTheaterScreen(
                        TheaterUiState(loading = false, imagePath = PREVIEW_ASSET, isNarrator = false,
                            speakerName = "林砚", dialogueText = "雨势渐急。", portraitPath = PREVIEW_ASSET,
                            controlsVisible = true, settingsOpen = true, chapterTitle = "第一章"),
                        true, {}, {},
                    )
                    4 -> {
                        val book = BookAlbum("book", "雾岛", persistentListOf(PREVIEW_ASSET, PREVIEW_ASSET), persistentListOf(PREVIEW_ASSET),
                            io.legado.app.data.repository.ImageImpact("book",null,null,true,"preview",2,0,0,1,0,0,3,0))
                        BookCacheManageScreen(AssetsUiState(albums = persistentListOf(book)), { _ -> }, { _, _ -> },
                            BookCacheManageUiState(isLoading = false), {}, { _ -> }, onOpenReadAloudLogs = {})
                    }
                    5 -> {
                        val shot = storyboardShot().copy(status = "READY", imagePath = PREVIEW_ASSET)
                        AlbumScreen(AudioVisualUiState(key = ChapterKey("book", "url", "source", 0), bookName = "雾岛",
                            chapters = persistentMapOf(0 to "第一章"), visualShots = persistentListOf(shot, shot.copy(id = "shot-2", shotNo = 2,
                                sceneName = "山谷", imagePath = "file:///android_asset/style_previews/guofeng_ink.webp")), hasImageModels = true),
                            true, {}, {}, {}, {})
                    }
                    6 -> {
                        val cardId = "person"
                        val base = visualAsset("base", cardId, "portrait_base", PREVIEW_ASSET)
                        AlbumScreen(AudioVisualUiState(bookName = "雾岛",
                            portraits = persistentListOf(RaVisualRepository.Portrait(cardId, "林砚", PREVIEW_ASSET)),
                            assets = persistentListOf(base, base.copy(id = "appearance", kind = "portrait_appearance", appearanceVersion = 1, effectiveChapter = 3),
                                base.copy(id = "angry", kind = "portrait_emotion", emotionBucket = "愤怒")),
                            hasImageModels = true), false, {}, {}, {}, {})
                    }
                    7 -> {
                        val planState = planState().copy(
                            sounds = persistentListOf(PlanRow("音效 · 第 11 行 · 踹门声 · 可用", "木门猛然撞开，短促低沉。")),
                            shots = persistentListOf(PlanRow("镜2 · 中景 · 仰拍 · 轻震 · 行11–17",
                                "庙门破开对峙 · 16:9 · 硬切\n演员：沈青、秦音\n门板向内撞开，沈青半蹲起身。\n声效：行11 踹门声")),
                        )
                        Column(Modifier.fillMaxSize()) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) { RoleScriptTabRow(2, {}) }
                                CinemaActions(false, 2, {}, {})
                            }
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                AudioVisualPlanTab(planState, StylePreview()) {}
                            }
                        }
                    }
                    8 -> VisualStyleSheet(planState().copy(style = VisualStyleStore.defaults.first().id, locked = true), StylePreview(), {}, {})
                    9 -> BookCharacterArchiveRouteScreen(requireNotNull(fixture).bookKey, {}, {})
                    10, 11 -> CharacterDetailRouteScreen(requireNotNull(fixture).bookKey,
                        requireNotNull(fixtureCard), {}, { _, _, _ -> }, {})
                    else -> Box(Modifier.fillMaxSize())
                }
            }
        }
    }

    private fun goTo(next: Int) {
        compose.runOnIdle { scene.value = next }
        compose.waitForIdle()
    }

    private fun capture(name: String, windowTag: String? = null) {
        compose.waitForIdle()
        // 根节点在 Dialog 的语义节点之外，captureToImage 会错误回退到 Activity 窗口。
        // 选 Dialog 语义本体才能让 Compose 从实际的 DialogWindowProvider 抓取像素。
        val target = if (windowTag == null) compose.onRoot()
            else compose.onNode(isDialog() and hasAnyDescendant(hasTestTag(windowTag)), useUnmergedTree = true)
        val raw = target.captureToImage().asAndroidBitmap()
        val landscape = name.startsWith("02_")
        val width = if (landscape) 800 else 360
        val height = if (landscape) 360 else 800
        assertEquals("$name window width", width, raw.width)
        // Robolectric 全屏 Dialog 的底部装饰多 1px；仅允许此精确情形，并留下原图供审计。
        val image = if (windowTag != null && raw.height == height + 1) {
            val originals = File(output, "raw").apply { mkdirs() }
            File(originals, "$name.png").outputStream().use {
                assertTrue(raw.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            Bitmap.createBitmap(raw, 0, 0, width, height)
        } else raw
        assertEquals("$name width", width, image.width)
        assertEquals("$name height", height, image.height)
        val pixels = IntArray(width * height)
        image.getPixels(pixels, 0, width, 0, 0, width, height)
        val colors = pixels.toSet().size
        assertTrue("$name is blank or not rendered: $colors colors", colors > 128)
        println("UI_SNAPSHOT $name raw=${raw.width}x${raw.height} output=${image.width}x${image.height} colors=$colors")
        val file = File(output, "$name.png")
        file.outputStream().use { assertTrue("PNG encode failed: $name", image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        assertTrue("Empty PNG: $file", file.length() > 2_000)
        if (image !== raw) image.recycle()
        raw.recycle()
    }

    @Test fun captureElevenPortraitScenesWithGeometryAndCanonicalActions() {
        prepareArchive()
        host()

        // 01 — portrait theater dialogue, direction control, and canonical top actions.
        goTo(1)
        val root01 = compose.onNodeWithTag("theater-root").fetchSemanticsNode().boundsInRoot
        val face01 = compose.onNodeWithTag("portrait", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val lock01 = compose.onNodeWithTag("direction-lock").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val top01 = compose.onNodeWithTag("theater-top", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val dialog01 = compose.onNodeWithTag("dialogue", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(face01.width > 0 && face01.bottom <= dialog01.top + 1f)
        assertTrue(abs(lock01.center.y - root01.center.y) <= 1f && lock01.left > root01.center.x && top01.width > 0)
        assertTrue(abs(face01.left - dialog01.left) <= 1f)
        compose.onNodeWithContentDescription("切换横竖屏").assertIsDisplayed()
        compose.onNodeWithContentDescription("剧场显示与动效设置").assertIsDisplayed()
        compose.onNodeWithContentDescription("影视中心").assertDoesNotExist()
        capture("01_theater_portrait_dialogue")

        // 03 — animation settings Sheet.
        goTo(3)
        compose.onNodeWithTag("motion-sheet").assertIsDisplayed()
        fun checkMenu(tag: String, values: List<String>, selected: String) {
            compose.onNodeWithTag(tag).assert(hasText(selected)).performClick()
            values.forEach { compose.onNode(menuEntry(it)).assertExists().assertHasClickAction() }
            compose.onNode(menuEntry(selected)).assertIsSelected().performClick()
        }
        checkMenu("motion-style", listOf("轻弹缩放", "淡入淡出", "底部滑入", "瞬切无动画"), "轻弹缩放")
        checkMenu("motion-speed", listOf("极快 120ms", "标准 220ms", "舒缓 360ms"), "标准 220ms")
        capture("03_theater_settings_sheet", windowTag = "motion-sheet")

        // 04 — book-assets management: only two actions, three tabs, and both album containers.
        goTo(4)
        listOf("书籍资产管理", "书籍文本", "书籍音频", "书籍图集").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithContentDescription("朗读日志").assertExists()
        compose.onNodeWithContentDescription("导入导出书籍资产").assertExists()
        compose.onNodeWithContentDescription("搜索").assertDoesNotExist()
        compose.onNodeWithText("筛选").assertDoesNotExist()
        compose.onNodeWithText("未在架").assertDoesNotExist()
        compose.onNodeWithText("暂无文本缓存").assertIsDisplayed()
        compose.onNodeWithText("书架书籍").assertDoesNotExist()
        capture("13_book_text_clean")
        compose.onNodeWithText("书籍音频").performClick()
        compose.onNodeWithText("暂无音频缓存").assertIsDisplayed()
        compose.onAllNodesWithText("书籍音频").assertCountEquals(1)
        capture("14_book_audio_clean")
        compose.onNodeWithText("书籍图集").performClick()
        compose.onNodeWithTag("album-人物立绘").assertIsDisplayed()
        compose.onNodeWithTag("album-章节分镜").assertIsDisplayed()
        val portraitTile = compose.onNodeWithTag("album-人物立绘").fetchSemanticsNode().boundsInRoot
        val shotTile = compose.onNodeWithTag("album-章节分镜").fetchSemanticsNode().boundsInRoot
        assertTrue(portraitTile.width > 0 && shotTile.width > 0 && portraitTile.right <= shotTile.left + 1f)
        capture("04_book_assets_gallery_tab")

        // 05 — storyboard chapter action and expanded FAB menu.
        goTo(5)
        compose.onNodeWithText("切换章节").assertIsDisplayed()
        val shot1 = compose.onNodeWithTag("shot-1", true).fetchSemanticsNode().boundsInRoot
        val shot2 = compose.onNodeWithTag("shot-2", true).fetchSemanticsNode().boundsInRoot
        assertTrue(abs(shot1.top - shot2.top) <= 1f && abs(shot1.width - shot2.width) <= 1f && shot1.right < shot2.left)
        compose.onNodeWithContentDescription(app.getString(io.legado.app.R.string.menu)).performClick()
        compose.onNodeWithText("补齐本章缺图").assertIsDisplayed()
        compose.onNodeWithText("重绘本章分镜").assertIsDisplayed()
        val fab = compose.onNodeWithTag("shot-fab").fetchSemanticsNode().boundsInRoot
        assertTrue(fab.width > 0 && fab.right > 250f && fab.bottom > 500f)
        capture("05_gallery_shots_subpage_fab")

        // 06 — fullscreen pager remains scoped to one character; floating capsule geometry.
        goTo(6)
        compose.onNodeWithText("×2").assertIsDisplayed()
        compose.onNodeWithText("演进外观").assertDoesNotExist()
        compose.onNodeWithText("相册替换").assertDoesNotExist()
        capture("15_portrait_groups")
        compose.onNodeWithText("基准大头照").performClick()
        compose.onNodeWithText("当前项（2张）").assertIsDisplayed()
        compose.onNodeWithText("本角色全部（3张）").assertIsDisplayed()
        compose.onNodeWithTag("pager").performTouchInput { swipeRight() }
        compose.onNodeWithTag("lightbox").assertIsDisplayed()
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        val capsule = compose.onNodeWithTag("capsule").fetchSemanticsNode().boundsInRoot
        val lightbox = compose.onNodeWithTag("lightbox").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(capsule.center.x - lightbox.center.x) <= 1f && capsule.bottom <= lightbox.bottom && capsule.top > lightbox.center.y)
        capture("06_gallery_lightbox_capsule", windowTag = "lightbox")

        // 07 — three cinema tabs, rerun action, and equal dual cards.
        goTo(7)
        val style07 = compose.onNodeWithTag("plan-style").fetchSemanticsNode().boundsInRoot
        val aspect07 = compose.onNodeWithTag("plan-aspect").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(style07.width - aspect07.width) <= 1f && abs(style07.top - aspect07.top) <= 1f)
        compose.onNodeWithContentDescription("重析").assertHasClickAction()
        listOf("演员", "剧本", "视听规划").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("镜2 · 中景 · 仰拍 · 轻震 · 行11–17").assertIsDisplayed()
        compose.onNodeWithText("声效：行11 踹门声", substring = true).assertIsDisplayed()
        capture("07_cinema_plan_dual_cards")

        // 08 — two-column style picker and selected card.
        goTo(8)
        compose.onNodeWithTag("picker-sheet").assertIsDisplayed()
        val styles = VisualStyleStore.defaults
        val first = compose.onNodeWithTag("style-${styles[0].id}").fetchSemanticsNode().boundsInRoot
        val second = compose.onNodeWithTag("style-${styles[1].id}").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(first.top - second.top) <= 1f && first.right < second.left)
        compose.onNodeWithTag("style-${styles[0].id}").assertIsSelected()
        compose.onNodeWithTag("new-style").assertIsDisplayed()
        capture("08_style_picker_grid_sheet", windowTag = "picker-sheet")

        // 09 — archive list card has one-third photo and two-thirds identity summary.
        goTo(9)
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("archive-info", true).fetchSemanticsNodes().size == 2 }
        val photo09 = compose.onAllNodesWithTag("archive-photo", true).assertCountEquals(2).onFirst().fetchSemanticsNode().boundsInRoot
        val info09 = compose.onAllNodesWithTag("archive-info", true).assertCountEquals(2).onFirst().fetchSemanticsNode().boundsInRoot
        assertTrue(abs(photo09.width * 2 - info09.width) <= 2f)
        val number09 = compose.onAllNodesWithTag("archive-number", true).onFirst().fetchSemanticsNode().boundsInRoot
        assertTrue(abs(number09.center.x - photo09.center.x) <= 1f && number09.top >= photo09.bottom)
        capture("09_archive_list_card")

        // 10 — detail top: 1:2 geometry, inset dividers, summary before voice, no edit or lock button.
        goTo(10)
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("detail-info").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("编辑人物信息").assertDoesNotExist()
        compose.onNodeWithText("解除锁定").assertDoesNotExist()
        compose.onNodeWithText("锁定声线").assertDoesNotExist()
        val detail10 = compose.onNodeWithTag("detail-info").fetchSemanticsNode().boundsInRoot
        val face10 = compose.onNodeWithTag("detail-photo").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(face10.width * 2 - detail10.width) <= 2f)
        val summary10 = compose.onNodeWithTag("section-人物综述").fetchSemanticsNode().boundsInRoot
        val voice10 = compose.onNodeWithTag("section-默认声线").fetchSemanticsNode().boundsInRoot
        assertTrue(summary10.top < voice10.top)
        assertTrue(compose.onAllNodesWithTag("base-divider").fetchSemanticsNodes().size >= 3)
        val number10 = compose.onNodeWithTag("detail-number", true).fetchSemanticsNode().boundsInRoot
        assertTrue(abs(number10.center.x - face10.center.x) <= 1f && number10.top >= face10.bottom)
        val inSummary = hasAnyAncestor(hasTestTag("section-人物综述"))
        val entry = compose.onNode(hasTestTag("fact-entry") and inSummary, true).fetchSemanticsNode().boundsInRoot
        val badge = compose.onNode(hasTestTag("inline-evidence") and inSummary, true).fetchSemanticsNode().boundsInRoot
        val body = compose.onNode(hasTestTag("evidence-body") and inSummary, true).fetchSemanticsNode().boundsInRoot
        assertTrue(entry.width > body.width && badge.left >= body.left && badge.right <= body.right + 1f)
        assertTrue(badge.center.y in body.top..body.bottom && badge.width > 0 && badge.height > 0)
        capture("10_character_detail_top")
        compose.onNodeWithTag("base-roleType").performClick()
        compose.onNodeWithTag("dropdown-roleType").assertIsDisplayed().assert(hasText("核心"))
        compose.onNode(menuEntry("特殊")).assertDoesNotExist()
        compose.onNodeWithTag("dropdown-roleType").performClick()
        val options = listOf("核心", "路人", "特殊").map {
            compose.onNode(menuEntry(it)).assertIsDisplayed().assertHasClickAction().fetchSemanticsNode().boundsInRoot
        }
        options.zipWithNext().forEach { (a, b) ->
            assertTrue(a.bottom <= b.top && abs(a.center.x - b.center.x) <= 1f)
        }
        compose.onNode(menuEntry("核心")).assertIsSelected().performClick()
        capture("16_detail_choices", "base-sheet")
        // 关闭编辑窗早于 Room 提交和档案回读。等当前字段的回显，避免下一次保存或滚动
        // 与上一次刷新交错（变更记录在出场章节之前，插入记录会改变标题位置）。
        fun saveAndAwaitLock(field: String) {
            val locked = hasText("已锁") and hasAnyAncestor(hasTestTag("base-$field"))
            compose.onAllNodes(locked, useUnmergedTree = true).assertCountEquals(0)
            compose.onNodeWithTag("lock-$field").performScrollTo().performClick().assertIsSelected()
            compose.onNodeWithTag("base-save").assertIsDisplayed().assertHasClickAction().performClick()
            if (field == "roleType") {
                compose.waitUntil(20_000) { compose.onAllNodesWithTag("role-impact").fetchSemanticsNodes().size == 1 }
                compose.onAllNodes(locked, useUnmergedTree = true).assertCountEquals(0)
                compose.onNodeWithText("确认应用（1 张卡）").assertIsDisplayed()
                compose.onNodeWithTag("role-save").assertHasClickAction().performClick()
            }
            compose.waitUntil(20_000) {
                compose.onAllNodes(locked, useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            compose.onNode(locked, useUnmergedTree = true).assertIsDisplayed()
        }
        saveAndAwaitLock("roleType")
        compose.onNodeWithTag("base-name").performClick()
        val nameBounds = compose.onNodeWithTag("base-name-row").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val input = compose.onNodeWithTag("base-name-input", useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val gear = compose.onNodeWithTag("word-settings").assertIsDisplayed().assertHasClickAction().fetchSemanticsNode().boundsInRoot
        assertEquals(48f, gear.width, 0f)
        assertTrue("主名行内部几何未对齐：row=$nameBounds input=$input gear=$gear",
            input.right <= gear.left + 1f && abs(nameBounds.left - input.left) <= 2f && abs(nameBounds.right - gear.right) <= 2f)
        val actions = listOf("roleType", "gender", "age", "bodyForm").map { field ->
            val lock = compose.onNodeWithTag("lock-$field").assertHasClickAction().fetchSemanticsNode().boundsInRoot
            val card = compose.onNodeWithTag("dropdown-$field").assertHasClickAction().fetchSemanticsNode().boundsInRoot
            assertEquals(gear.size, lock.size)
            assertTrue("锁未对齐：$field $gear / $lock", abs(gear.center.x - lock.center.x) <= 1f)
            assertTrue("卡片未对齐：$input / $card", abs(card.left - input.left) <= 1f && abs(card.right - input.right) <= 1f)
            assertTrue("卡片与锁未对齐：$field $card / $lock",
                card.right <= lock.left && abs(card.center.y - lock.center.y) <= 1f)
            compose.onNodeWithTag("field-$field", true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        }
        actions.forEach { action ->
            assertTrue("主名输入框与动作卡宽度不同：$nameBounds / $action", abs(nameBounds.width - action.width) <= 2f)
            assertTrue("主名输入框与动作卡左右未对齐：$nameBounds / $action",
                abs(nameBounds.left - action.left) <= 2f && abs(nameBounds.right - action.right) <= 2f)
        }
        println("UI_GEOMETRY 17_detail_actions inputWidth=${nameBounds.width} actionWidths=${actions.joinToString(",") { it.width.toString() }}")
        capture("17_detail_actions", "base-sheet")
        saveAndAwaitLock("name")

        // 11 — separate event/doubt/relation cards, grouped chapter rows, and evidence sheet behaviour.
        goTo(11)
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("detail-info").fetchSemanticsNodes().isNotEmpty() }
        val detailList = compose.onNodeWithTag("archive-detail")
        detailList.performScrollToNode(hasTestTag("section-事件轨迹"))
        detailList.performScrollToNode(hasTestTag("section-关联人物"))
        compose.onNodeWithTag("section-事件轨迹").assertIsDisplayed()
        compose.onNodeWithTag("section-附属疑点").assertIsDisplayed()
        compose.onNodeWithTag("section-关联人物").assertIsDisplayed()
        compose.onNodeWithText("秦音 · 正式编号_2").assertHasClickAction()
        compose.onNodeWithText("合并到另一人物").assertDoesNotExist()
        compose.onNodeWithText("手动拆分所选台词").assertDoesNotExist()
        capture("11_character_detail_bottom_and_evidence")
        detailList.performScrollToKey("chapters")
        compose.onNodeWithTag("section-出场章节").assertIsDisplayed()
        compose.onNodeWithTag("chapter-header-0").assertExists()
        compose.onNodeWithTag("chapter-header-1").assertExists()
        compose.onNodeWithTag("chapter-header-2").assertExists()
        // 三组共用一个高于视口的 lazy item。按未裁剪的标题中心滚动，而不是把
        // “已组合”当作“在屏内”。展开后布局改变，收起前必须重新测量。
        fun tapSecondHeader() {
            val groupHeader = compose.onNodeWithTag("chapter-header-1")
            val title = groupHeader.fetchSemanticsNode()
            val dy = title.positionInRoot.y + title.size.height / 2f - detailList.fetchSemanticsNode().boundsInRoot.center.y
            detailList.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, dy) }
            compose.waitForIdle()
            groupHeader.assertIsDisplayed().assertHasClickAction().performClick()
        }
        compose.onNodeWithText("50").assertExists()
        compose.onNodeWithText("100").assertDoesNotExist()
        tapSecondHeader()
        detailList.performScrollToNode(hasText("51"))
        compose.onNodeWithText("51").assertIsDisplayed()
        compose.onNodeWithText("100").assertExists()
        tapSecondHeader()
        compose.waitForIdle()
        compose.onNodeWithText("50").assertExists()
        compose.onNodeWithText("51").assertDoesNotExist()
        compose.onNodeWithText("100").assertDoesNotExist()
        detailList.performScrollToNode(hasTestTag("chapter-header-2"))
        capture("12_character_chapter_groups")
        detailList.performScrollToNode(hasText("雨夜里，林砚说出了真相。\uFFFC"))
        compose.onNode(hasContentDescription("查看原文证据") and hasAnyAncestor(hasTestTag("section-人物综述"))).performClick()
        compose.onNodeWithTag("evidence-0").assertIsDisplayed()
        compose.onNodeWithText("[2]").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("active-slice").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("active-slice").assertIsDisplayed()
        compose.onAllNodesWithTag("context-slice").assertCountEquals(2)
    }

    @Test fun embeddedCinemaHasNoRerunAndBothStandaloneTabsOfferOrderedChapterSelection() {
        val embedded = mutableStateOf(true)
        val tab = mutableStateOf(1)
        val open = mutableStateOf(false)
        val accepted = mutableListOf<Pair<List<Int>, Boolean>>()
        compose.setContent {
            AppTheme(settings) {
                Row { CinemaActions(embedded.value, tab.value, {}, { open.value = true }) }
                if (open.value) ChapterRerunSheet(tab.value == 2, listOf(4, 2, 0, 1, 3), 1,
                    { "第${it + 1}章 · ${listOf("山门", "雨夜", "风起", "渡河", "重逢")[it]}" }, { open.value = false }) { set, rebuild ->
                    accepted += set.toList() to rebuild
                    open.value = false
                }
            }
        }
        compose.onNodeWithContentDescription("搜索").assertExists()
        compose.onNodeWithContentDescription("重析").assertDoesNotExist()
        compose.runOnIdle { tab.value = 2 }
        compose.onNodeWithContentDescription("重析").assertDoesNotExist()
        compose.runOnIdle { embedded.value = false; tab.value = 1 }
        val search = compose.onNodeWithContentDescription("搜索").fetchSemanticsNode().boundsInRoot
        val action = compose.onNodeWithContentDescription("重析")
        assertTrue(action.fetchSemanticsNode().boundsInRoot.left >= search.right - 1f)
        action.performClick()
        compose.onNodeWithText("已选 1").assertIsDisplayed()
        compose.onNodeWithContentDescription("清空选择").performClick()
        compose.onNodeWithText("自选章节重析").assertIsDisplayed()
        compose.onNodeWithTag("rerun-save").assertIsNotEnabled()
        compose.onNodeWithTag("rerun-1").performClick().assertIsSelected()
        val list = compose.onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(
            SemanticsProperties.VerticalScrollAxisRange))
        list.performScrollToNode(hasTestTag("rerun-4"))
        compose.onNodeWithTag("rerun-4").performClick().assertIsSelected()
        list.performScrollToIndex(0)
        compose.onNodeWithTag("rerun-0").performClick()
        compose.onNodeWithTag("rerun-mode").assert(hasText("仅重做剧本")).performClick()
        compose.onNode(menuEntry("重做人物卡和剧本")).performClick()
        compose.onNodeWithText("已选 3").assertIsDisplayed()
        compose.onNodeWithText("顺带重做后续章节").assertIsOff()
        capture("18_rerun_script", "chapter-rerun")
        compose.onNodeWithTag("rerun-save").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(0, 1, 4) to true, accepted.single()); tab.value = 2 }
        compose.onNodeWithContentDescription("搜索").assertDoesNotExist()
        compose.onNodeWithContentDescription("重析").performClick()
        compose.onNodeWithText("已选 1").assertIsDisplayed()
        compose.onNodeWithTag("rerun-1").assertIsSelected()
        compose.onNodeWithText("仅重做剧本").assertDoesNotExist()
        compose.onNodeWithTag("rerun-mode").assertDoesNotExist()
        compose.onNodeWithText("全选").performClick()
        compose.onNodeWithText("已选 5").assertIsDisplayed()
        (0..4).forEach { compose.onNodeWithTag("rerun-$it").assertIsSelected() }
        capture("19_rerun_plan", "chapter-rerun")
        compose.onNodeWithText("取消全选").performClick()
        compose.onNodeWithText("自选章节更新视听规划").assertIsDisplayed()
        compose.onNodeWithTag("rerun-save").assertIsNotEnabled()
        compose.onNodeWithTag("rerun-2").performClick()
        compose.onNodeWithTag("rerun-save").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(2) to false, accepted.last()) }
    }

    @Test fun diagnosticWrapsShortPathAndScrollsLongTextWithoutMovingActions() {
        val long = mutableStateOf(false)
        val shown = mutableStateOf(true)
        val report = (1..100).joinToString("\n") { "诊断行 $it" }
        var copied = ""
        compose.setContent { AppTheme(settings) {
            LogDetailSheet(show = shown.value, title = "诊断报告",
                content = if (long.value) report else "/exports/voices.json",
                onDismissRequest = { shown.value = false },
                onCopy = if (long.value) ({ copied = report }) else null)
        } }
        val dialog = compose.onNodeWithTag("log-dialog", true)
        val small = dialog.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("复制").assertDoesNotExist()
        compose.onNodeWithText("确定").assertIsDisplayed()
        compose.runOnIdle { long.value = true }
        val large = dialog.fetchSemanticsNode().boundsInRoot
        assertTrue("$small / $large", small.height < large.height && large.height <= 800f * 0.62f + 1f)
        fun bounds(text: String) = compose.onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val top = bounds("诊断报告")
        val bottom = bounds("确定")
        val body = compose.onNode(hasScrollAction())
        body.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 300f) }
        compose.waitForIdle()
        assertTrue(body.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f)
        assertEquals(top, bounds("诊断报告"))
        assertEquals(bottom, bounds("确定"))
        compose.onNodeWithText("复制").performClick()
        compose.runOnIdle { assertEquals(report, copied); assertTrue(shown.value) }
        compose.onNodeWithText("确定").performClick()
        dialog.assertDoesNotExist()
    }

    @OptIn(DelicateCoilApi::class)
    @Test fun photoLoadCannotChangeTheFiveRowHeaderHeight() {
        // Robolectric 不能可靠地通过 ImageDecoder 的文件 JNI 解码。保留真实文件、AsyncImage 和裁切绘制。
        val loaded = AtomicReference<ImageResult>()
        val original = SingletonImageLoader.get(app)
        val loader = ImageLoader.Builder(app)
            .allowHardware(false)
            .crossfade(false)
            .components { add(BitmapFactoryDecoder.Factory()) }
            .eventListener(object : EventListener() {
                override fun onSuccess(request: ImageRequest, result: SuccessResult) = loaded.set(result)
                override fun onError(request: ImageRequest, result: ErrorResult) = loaded.set(result)
            }).build()
        try {
            SingletonImageLoader.setUnsafe(loader)
            checkPortraitBounds(loaded)
        } finally {
            SingletonImageLoader.setUnsafe(original)
            loader.shutdown()
        }
    }

    private fun checkPortraitBounds(loaded: AtomicReference<ImageResult>) {
        val path = mutableStateOf("")
        val actor = RaCharacter("portrait", "novel", "林砚")
        compose.setContent { AppTheme(settings) {
            DetailHeader(actor, path.value, "正式编号_1", "人形", persistentSetOf(), {}, {})
        } }
        fun bounds(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val right = bounds("detail-info")
        val left = bounds("detail-portrait-column")
        val face = bounds("detail-photo")
        assertEquals(right.top, left.top)
        assertEquals(right.bottom, left.bottom)
        for ((width, height) in listOf(180 to 1600, 640 to 640, 1024 to 160)) {
            val image = File(app.cacheDir, "header-$width.png")
            val color = android.graphics.Color.rgb(width % 255, 36, 146)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            bitmap.recycle()
            compose.runOnIdle { path.value = image.absolutePath }
            var center: Int? = null
            try {
                compose.waitUntil(20_000) {
                    compose.waitForIdle()
                    val result = loaded.get() ?: return@waitUntil false
                    if (result.request.data != image.absolutePath) return@waitUntil false
                    if (result is ErrorResult) throw AssertionError("${image.name} 解码失败", result.throwable)
                    val pixels = compose.onNodeWithTag("detail-photo").captureToImage().asAndroidBitmap()
                    center = pixels.getPixel(pixels.width / 2, pixels.height / 2)
                    center == color
                }
            } catch (e: ComposeTimeoutException) {
                throw AssertionError("${image.name} 加载=${loaded.get()?.request?.data} 中心=$center 预期=$color", e)
            } finally {
                image.delete()
            }
            assertEquals(color, center)
            assertEquals(right, bounds("detail-info"))
            assertEquals(left, bounds("detail-portrait-column"))
            assertEquals(face, bounds("detail-photo"))
        }
    }

    @Test fun bothMotionDropdownsApplyTheirOwnValueAndPreserveTheOtherOne() {
        val motion = mutableStateOf(TheaterMotion())
        compose.setContent { AppTheme(settings) {
            TheaterMotionSheet(motion.value, { motion.value = it }, {})
        } }
        compose.onNodeWithTag("motion-style").performClick()
        compose.onNode(menuEntry("底部滑入")).performClick()
        compose.runOnIdle { assertEquals(TheaterMotion("slide", 220), motion.value) }
        compose.onNodeWithTag("motion-speed").performClick()
        compose.onNode(menuEntry("舒缓 360ms")).performClick()
        compose.runOnIdle { assertEquals(TheaterMotion("slide", 360), motion.value) }
        compose.onNodeWithTag("motion-style").assert(hasText("底部滑入"))
        compose.onNodeWithTag("motion-speed").assert(hasText("舒缓 360ms"))
    }

    @Test fun bookAssetsLiveImmediatelyBelowCinemaInReadAloudGroup() {
        val navigated = mutableListOf<io.legado.app.ui.main.my.PrefClickEvent>()
        compose.setContent { AppTheme(settings) {
            io.legado.app.ui.main.my.MyScreen(io.legado.app.ui.main.my.MyUiState(), {}, {}, { navigated += it })
        } }
        compose.onNodeWithText("朗读日志").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("书籍资产管理").assertIsDisplayed()
        val cinema = compose.onNodeWithText("影视中心").fetchSemanticsNode().boundsInRoot
        val assets = compose.onNodeWithText("书籍资产管理").fetchSemanticsNode().boundsInRoot
        val logs = compose.onNodeWithText("朗读日志").fetchSemanticsNode().boundsInRoot
        assertTrue(cinema.top < assets.top && assets.top < logs.top)
        compose.onNodeWithText("书籍资产管理").performClick()
        compose.runOnIdle { assertEquals(io.legado.app.ui.main.my.PrefClickEvent.OpenBookCacheManage, navigated.single()) }
    }

    @Test @Config(qualifiers = "zh-rCN-w800dp-h360dp-land-mdpi")
    fun captureLandscapeCutoutWithStrictlySymmetricDialogueAndPortraitInsets() {
        val theater = TheaterUiState(loading = false, imagePath = PREVIEW_ASSET, isNarrator = false,
            speakerName = "林砚", dialogueText = "门外传来脚步声。", portraitPath = PREVIEW_ASSET)
        compose.setContent {
            AppTheme(settings) {
                AudioVisualTheaterScreen(theater, true, {}, {}, WindowInsets(left = 40.dp))
            }
        }
        val root = compose.onNodeWithTag("theater-root").fetchSemanticsNode().boundsInRoot
        val group = compose.onNodeWithTag("dialogue-group", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(root.width > root.height)
        assertTrue(group.left - root.left >= 39f)
        assertTrue(abs(group.left - (root.width - group.right + root.left)) <= 1f)
        val portrait = compose.onNodeWithTag("portrait", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val dialogue = compose.onNodeWithTag("dialogue", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(portrait.left >= dialogue.right - 1f)
        assertTrue(abs(portrait.bottom - dialogue.bottom) <= 1f)
        capture("02_theater_landscape_symmetric")
    }

    private fun prepareArchive() {
        org.koin.core.context.stopKoin()
        val f = CardFirstIntegrationFixture()
        fixture = f
        val card = runBlocking { f.room.cards.createCard(f.bookKey, "林砚", "核心", "男", "青年", 0, listOf("阿砚")) }
        val related = runBlocking { f.room.cards.createCard(f.bookKey, "秦音", "核心", "女", "青年", 0, emptyList()) }
        fixtureCard = card.internalId
        val ref = CardRef(f.bookKey, f.sourceKey, 0, "hash-0", 2, "snapshot-analysis", "script")
        val document = requireNotNull(f.room.cards.decode(card.cardDocumentJson)).copy(
            summary = CardText("雨夜里，林砚说出了真相。", listOf(ref)),
            details = CardDetails(identity = listOf(CardFact("临时调查员", "工作证", listOf(ref)))),
            relations = listOf(CardRelation(related.internalId, "秦音", "搭档", "共同调查", listOf(ref))),
            events = listOf(CardEvent(0, "在雨夜救下秦音。", listOf(ref))),
            doubts = listOf(CardFact("左手旧伤来源未明", "只见包扎", listOf(ref))),
        )
        runBlocking {
            f.db.characterCardDao.updateHead(card.internalId, card.displayName, card.roleType, card.gender, card.ageBand,
                card.aliasesJson, true, f.room.cards.encode(document), card.lastChapter, card.currentChapter,
                card.appearanceCount, System.currentTimeMillis())
            f.room.cards.updatePortrait(card.internalId, PREVIEW_ASSET)
            f.room.cards.bindVoice(io.legado.app.data.entities.readaloud.RaCardVoiceEntity(
                card.internalId, f.bookKey, voiceTag = "男青年01",
            ))
            f.room.cards.addLink(f.bookKey, card.internalId, related.internalId, "共同调查")
            val analysis = RaChapterAnalysisEntity("snapshot-analysis", f.bookKey, f.sourceKey, 0, "hash-0", "cards_v1.0", "READY")
            f.db.raBuildDao.upsertAnalysis(analysis)
            f.db.chapterCardDao.upsertSlices((1..3).map { number -> RaChapterSliceEntity(
                analysisId = analysis.id, bookKey = f.bookKey, chapterIndex = 0, sliceNo = number,
                paragraphIndex = 0, fragIndex = number, start = (number - 1) * 10, end = number * 10,
                text = listOf("雨声渐密。", "林砚把伞递给秦音。", "她终于笑了。")[number - 1], contentHash = "hash-0") })
            (0 until 120).forEach { chapter ->
                f.db.chapterCardDao.upsert(RaChapterCardsEntity("snapshot-chapter-$chapter", f.bookKey, f.sourceKey,
                    chapter, "hash-$chapter", "build-$chapter", cardIdsJson = RaJsonCodec.encode(listOf(card.internalId)), status = "CARDS_READY"))
            }
        }
        installArchiveViews(f)
    }

    private fun planState() = AudioVisualUiState(style = VisualStyleStore.DEFAULT,
        cards = VisualStyleStore.defaults.toImmutableList())

    private fun storyboardShot() = RaStoryboardShotEntity("shot", "plan", "analysis", "book", 0, 1, 1, 1, 1, 1,
        sceneName = "山门", imagePrompt = "雨夜山门", styleCardId = VisualStyleStore.DEFAULT)

    private fun visualAsset(id: String, cardId: String, kind: String, path: String) = RaVisualAssetEntity(
        id, "book", kind, cardId, styleCardId = VisualStyleStore.DEFAULT, status = "READY", filePath = path,
    )

    companion object {
        private const val PREVIEW_ASSET = "file:///android_asset/style_previews/urban_modern.webp"
    }
}
