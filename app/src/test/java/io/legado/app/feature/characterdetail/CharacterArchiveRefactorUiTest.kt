package io.legado.app.feature.characterdetail

import android.app.Application
import io.legado.app.support.menuEntry
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.domain.model.readaloud.cards.*
import io.legado.app.domain.model.settings.*
import io.legado.app.support.CardFirstIntegrationFixture
import io.legado.app.ui.theme.AppTheme
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.koin.core.context.stopKoin
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class CharacterArchiveRefactorUiTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var f: CardFirstIntegrationFixture
    private lateinit var id: String
    private lateinit var related: String
    private val settings = AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))

    @Before fun setup() = runBlocking {
        stopKoin()
        f = CardFirstIntegrationFixture()
        id = f.room.cards.createCard(f.bookKey, "林砚", "核心", "男", "青年", 0, listOf("阿砚")).internalId
        related = f.room.cards.createCard(f.bookKey, "秦音", "核心", "女", "青年", 0, emptyList()).internalId
        f.room.cards.addLink(f.bookKey, id, related, "共同调查")
        val source = requireNotNull(f.room.cards.card(id))
        val ref = CardRef(f.bookKey, f.sourceKey, 0, "hash-0", 2, "archive-analysis", "script")
        val document = requireNotNull(f.room.cards.decode(source.cardDocumentJson)).copy(
            summary = CardText("雨夜里，林砚终于说出了真相。", listOf(ref)),
            details = CardDetails(identity = listOf(CardFact("临时调查员", "工作证", listOf(ref)))),
            relations = listOf(CardRelation(related, "秦音", "搭档", "共同调查", listOf(ref))),
            events = listOf(CardEvent(0, "在雨夜救下秦音。", listOf(ref))),
            doubts = listOf(CardFact("左手旧伤来源未明", "只见包扎", listOf(ref))),
        )
        f.db.characterCardDao.updateHead(source.internalId, source.displayName, source.roleType, source.gender,
            source.ageBand, source.aliasesJson, document.doubts.isNotEmpty(), f.room.cards.encode(document),
            source.lastChapter, source.currentChapter, source.appearanceCount, System.currentTimeMillis())
        f.room.cards.bindVoice(RaCardVoiceEntity(id, f.bookKey, voiceTag = "男青年01"))
        val analysis = RaChapterAnalysisEntity("archive-analysis", f.bookKey, f.sourceKey, 0, "hash-0", "cards_v1.0", "READY")
        f.db.raBuildDao.upsertAnalysis(analysis)
        f.db.chapterCardDao.upsertSlices((1..3).map { n -> RaChapterSliceEntity(
            analysisId = analysis.id, bookKey = f.bookKey, chapterIndex = 0, sliceNo = n,
            paragraphIndex = 0, fragIndex = n, start = (n - 1) * 10, end = n * 10,
            text = listOf("雨声渐密。", "林砚把伞递给秦音。", "她终于笑了。")[n - 1], contentHash = "hash-0") })
        (0 until 120).forEach { chapter ->
            f.db.chapterCardDao.upsert(RaChapterCardsEntity("archive-chapter-$chapter", f.bookKey, f.sourceKey,
                chapter, "hash-$chapter", "build-$chapter", cardIdsJson = RaJsonCodec.encode(listOf(id)), status = "CARDS_READY"))
        }
        installArchiveViews(f)
    }
    @After fun cleanup() { stopKoin(); f.close() }

    private fun detail(open: (String) -> Unit = {}) {
        compose.setContent { AppTheme(settings) {
            CharacterDetailRouteScreen(f.bookKey, id, {}, { _, _, _ -> }, open)
        } }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("detail-info").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun archiveRowAndDetailUseOneToTwoPhotoGeometryAndInsetDashedDividers() {
        val selected = mutableStateOf<String?>(null)
        compose.setContent {
            AppTheme(settings) {
                val card = selected.value
                if (card == null) BookCharacterArchiveRouteScreen(f.bookKey, {}, { selected.value = it })
                else key(card) {
                    CharacterDetailRouteScreen(f.bookKey, card, {}, { _, _, _ -> }, { selected.value = it })
                }
            }
        }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("archive-info", true).fetchSemanticsNodes().size == 2 }
        val left = compose.onAllNodesWithTag("archive-photo", true).assertCountEquals(2).onFirst().fetchSemanticsNode().boundsInRoot
        val number = compose.onAllNodesWithTag("archive-number", true).assertCountEquals(2).onFirst().fetchSemanticsNode().boundsInRoot
        val right = compose.onAllNodesWithTag("archive-info", true).assertCountEquals(2).onFirst().fetchSemanticsNode().boundsInRoot
        assertTrue(abs(left.width * 2 - right.width) <= 2f)
        assertTrue(number.top >= left.bottom - 1f)
        compose.onNode(hasText("林砚") and hasText("正式编号_1") and hasText("核心 · 男 · 青年") and
            hasText("声线：男青年01") and hasText("别名：阿砚") and hasText("雨夜里，林砚终于说出了真相。")).performClick()
        assertEquals(id, selected.value)
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("detail-info").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("编辑人物信息").assertDoesNotExist()
        val face = compose.onNodeWithTag("detail-photo").fetchSemanticsNode().boundsInRoot
        val info = compose.onNodeWithTag("detail-info").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(face.width * 2 - info.width) <= 2f)
        assertTrue(compose.onAllNodesWithTag("base-divider").fetchSemanticsNodes().size >= 3)
        val divider = compose.onAllNodesWithTag("base-divider").assertCountEquals(4).onFirst().fetchSemanticsNode().boundsInRoot
        assertTrue(divider.left - info.left >= with(compose.density) { 14.dp.toPx() } - 1f)
        assertTrue(info.right - divider.right >= with(compose.density) { 14.dp.toPx() } - 1f)
        compose.onNodeWithTag("section-人物综述").assertIsDisplayed()
        compose.onNodeWithTag("section-声音与画像设计").assertExists()
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasTestTag("section-默认声线"))
        compose.onNodeWithTag("section-默认声线").assertExists()
        val list = compose.onNodeWithTag("archive-detail")
        list.performScrollToNode(hasTestTag("section-事件轨迹"))
        compose.onNodeWithTag("section-事件轨迹").assertIsDisplayed()
        list.performScrollToNode(hasTestTag("section-附属疑点"))
        compose.onNodeWithTag("section-附属疑点").assertExists()
        list.performScrollToNode(hasTestTag("section-关联人物"))
        compose.onNodeWithTag("section-关联人物").assertIsDisplayed()
        compose.onNodeWithText("合并到另一人物").assertDoesNotExist()
        compose.onNodeWithText("手动拆分所选台词").assertDoesNotExist()
        compose.onNodeWithText("解除锁定").assertDoesNotExist()
        compose.onNodeWithText("秦音 · 正式编号_2").assertHasClickAction().performClick()
        assertEquals(related, selected.value)
        val name = hasTestTag("base-name") and hasText("秦音")
        compose.waitUntil(20_000) { compose.onAllNodes(name).fetchSemanticsNodes().size == 1 }
        compose.onNode(name).assertIsDisplayed()
    }

    @Test fun baseAndAliasEditsUseBottomSheetsAndReleaseAliasCreatesAuditedIndependentCard() {
        detail()
        compose.onNodeWithTag("base-name").performClick()
        compose.onNodeWithTag("base-sheet").assertExists()
        compose.onNodeWithTag("word-settings").performClick()
        compose.onNodeWithText("加入裸属类词库").assertIsDisplayed()
        compose.onNodeWithText("加入特殊类词库").assertIsDisplayed()
        compose.onNodeWithTag("word-路人").performClick().assertIsSelected()
        compose.onNodeWithTag("word-特殊").performClick().assertIsSelected()
        compose.onNodeWithTag("word-路人").assertIsNotSelected()
        compose.onNodeWithTag("word-特殊").performClick().assertIsNotSelected()
        compose.onNodeWithTag("word-confirm").performClick()
        val sheet = compose.onNodeWithTag("base-sheet").fetchSemanticsNode().boundsInRoot
        val window = compose.onNode(isRoot() and hasAnyDescendant(hasTestTag("base-sheet"))).fetchSemanticsNode().boundsInRoot
        assertTrue(sheet.top > window.top && window.bottom - sheet.bottom <= with(compose.density) { 80.dp.toPx() })
        compose.onNode(hasSetTextAction()).performTextReplacement("林砚之")
        compose.onNodeWithTag("base-save").assertHasClickAction().performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("base-sheet").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("base-sheet").assertDoesNotExist()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("base-name") and hasText("林砚之")).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasText("阿砚"))
        compose.onNodeWithText("阿砚").performClick()
        compose.onNodeWithTag("alias-sheet").assertExists()
        listOf("保存别名修改", "释放为独立角色", "删除别名").forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        compose.onNodeWithText("加入裸属类词库").assertDoesNotExist()
        compose.onNodeWithText("加入特殊词库").assertDoesNotExist()
        compose.onNodeWithContentDescription("别名词库设置").performClick()
        compose.onNodeWithText("加入裸属类词库").assertIsDisplayed()
        compose.onNodeWithText("加入特殊类词库").assertIsDisplayed()
        compose.onNodeWithTag("word-特殊").performClick()
        compose.onNodeWithTag("word-confirm").performClick()
        compose.onNodeWithTag("word-settings").assertIsSelected()
        compose.onNodeWithText("保存前预览加入特殊类词库的影响").assertIsDisplayed()
        compose.onNodeWithTag("role-impact").assertDoesNotExist()
        compose.onNodeWithTag("alias-save").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("释放为独立角色").assertHasClickAction().performClick()
        compose.onNodeWithTag("alias-sheet").assertDoesNotExist()
        compose.waitUntil(20_000) {
            val empty = compose.onAllNodesWithText("暂无别名").fetchSemanticsNodes().size == 1
            val notice = org.robolectric.shadows.ShadowToast.getTextOfLatestToast().orEmpty()
            assertFalse(notice, notice.startsWith("释放失败"))
            empty && runBlocking { f.room.cards.cards(f.bookKey).any { it.displayName == "阿砚" } }
        }
        compose.onNodeWithText("阿砚").assertDoesNotExist()
        compose.runOnIdle { runBlocking {
            val original = requireNotNull(f.room.cards.card(id))
            assertEquals("林砚之", original.displayName)
            val created = f.room.cards.cards(f.bookKey).single { it.displayName == "阿砚" }
            assertFalse(f.room.cards.decode(original.cardDocumentJson)!!.base.aliases.any { it.value == "阿砚" })
            assertEquals(3, created.cardNumber)
            assertTrue(f.room.cards.changesOfCard(f.bookKey, id).any { it.op == "ALIAS_RELEASE" })
            assertTrue(f.room.cards.changesOfCard(f.bookKey, created.internalId).any { it.op == "ALIAS_RELEASED" })
            assertTrue(f.db.raPlanADao.eventsForActor(f.bookKey, id).any { it.op == "SPLIT" && it.targetId == created.internalId })
            assertTrue(f.planA.overrides(f.bookKey, id).any { it.fieldKey == "alias:阿砚" && it.deleted && it.locked })
        } }
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasTestTag("section-默认声线"))
        compose.onNodeWithTag("section-默认声线").assertIsDisplayed()
    }

    @Test fun aliasWordDraftUsesLastInputAndCommitsOnlyAfterPreviewConfirmation() {
        detail()
        val old = runBlocking { f.room.cards.card(id) }
        val rules = runBlocking { f.wordLibrary.snapshot() }
        fun unchanged() = runBlocking {
            assertEquals(old, f.room.cards.card(id))
            assertEquals(rules.revision, f.wordLibrary.snapshot().revision)
        }
        fun preview() {
            compose.onNodeWithTag("archive-detail").performScrollToNode(hasText("阿砚"))
            compose.onNodeWithText("阿砚").performClick()
            compose.onNodeWithTag("word-settings").assertIsNotSelected().performClick()
            compose.onNodeWithTag("word-路人").performClick().assertIsSelected()
            compose.onNodeWithTag("word-特殊").performClick().assertIsSelected()
            compose.onNodeWithTag("word-路人").assertIsNotSelected()
            compose.onNodeWithTag("word-confirm").performClick()
            compose.onNodeWithTag("word-settings").assertIsSelected()
            compose.onNodeWithTag("role-impact").assertDoesNotExist()
            compose.onNode(hasSetTextAction()).performTextReplacement("听雨剑客")
            unchanged()
            compose.onNodeWithTag("alias-save").performClick()
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("role-impact").fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText("听雨剑客 · 规范键 听雨剑客").assertIsDisplayed()
            compose.onNodeWithText("停用别名：阿砚", substring = true).assertExists()
            unchanged()
        }
        preview()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithTag("role-impact").assertDoesNotExist()
        unchanged()
        preview()
        compose.onNodeWithTag("role-save").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithText("暂无别名").fetchSemanticsNodes().size == 1 }
        runBlocking {
            val card = requireNotNull(f.room.cards.card(id))
            assertEquals("核心", card.roleType)
            assertEquals("[]", card.aliasesJson)
            assertEquals(requireNotNull(old).cardRevision + 1, card.cardRevision)
            assertEquals("special", f.wordLibrary.snapshot().exact("听雨剑客"))
            assertEquals(rules.exact("阿砚"), f.wordLibrary.snapshot().exact("阿砚"))
            assertTrue(f.planA.overrides(f.bookKey, id).any { it.fieldKey == "alias:阿砚" && it.deleted })
        }
    }

    @Test fun bodyFormRowOffersHumanChoicesAndPersistsTheSelectedLock() {
        detail()
        compose.onNodeWithTag("base-bodyForm").assertExists().assertHasClickAction().performClick()
        compose.onNode(hasText("形态") and hasAnyAncestor(hasTestTag("base-sheet"))).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("dropdown-bodyForm").assertIsDisplayed().assert(hasText("人形"))
        compose.onNodeWithTag("base-sheet").assertIsDisplayed()
        compose.onNodeWithText("编辑基础信息").assertIsDisplayed()
        compose.onNodeWithTag("dropdown-bodyForm").performClick()
        compose.onNode(menuEntry("人形")).assertIsDisplayed().assertIsSelected()
        compose.onNode(menuEntry("非人形")).assertIsNotSelected().performClick()
        compose.onNodeWithTag("dropdown-bodyForm").assert(hasText("非人形")).performClick()
        compose.onNode(menuEntry("非人形")).assertIsSelected().performClick()
        compose.onNodeWithTag("lock-bodyForm").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("lock-roleType").assertIsNotSelected()
        compose.onNodeWithText("锁定的字段不会被 AI 覆盖").assertIsDisplayed()
        compose.onNodeWithTag("base-save").assertHasClickAction().performClick()
        compose.waitUntil(20_000) { runBlocking {
            f.room.cards.card(id)?.let { f.room.cards.document(it)?.base?.bodyForm?.value == "非人形" } == true
        } }
        compose.runOnIdle { runBlocking {
            val document = requireNotNull(f.room.cards.document(requireNotNull(f.room.cards.card(id))))
            assertEquals("非人形", document.base.bodyForm.value)
            assertTrue(f.planA.overrides(f.bookKey, id).any {
                it.fieldKey == "bodyForm" && it.value == "非人形" && it.locked && !it.deleted
            })
        } }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("base-bodyForm") and hasText("非人形")).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("base-bodyForm").assert(hasText("非人形"))
    }

    @Test fun retainedCardListsActiveMergesAndUndoesOnlyChosenSourceWithBilateralAudit() {
        runBlocking {
            f.room.cards.mergeCards(f.bookKey, related, id, "同一人")
            val sources = f.room.cards.mergedSources(f.bookKey, id)
            assertEquals(related, sources.single().fromInternalId)
            assertEquals("正式编号_2", sources.single().officialId)
            assertEquals("已合并角色：秦音（正式编号_2）｜同一人",
                f.room.cards.changesOfCard(f.bookKey, id).single { it.op == "MERGE_IN" }.reason)
        }
        detail()
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasText("撤销合并"))
        compose.onNode(hasText("撤销合并") and hasAnyAncestor(hasTestTag("section-变更记录"))).assertHasClickAction().performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithText("撤销合并").fetchSemanticsNodes().isEmpty() }
        runBlocking {
            assertNull(f.db.characterCardDao.redirect(related))
            assertEquals("ACTIVE", f.room.cards.card(related)?.status)
            assertTrue(f.room.cards.mergedSources(f.bookKey, id).isEmpty())
            for (owner in listOf(id, related)) assertEquals(1, f.room.cards.changesOfCard(f.bookKey, owner).count { it.op == "UNMERGE" })
        }
    }

    @Test fun mergedCardCanUndoFromItsOwnArchiveWithoutRestoringRelationEditors() {
        runBlocking {
            f.room.cards.mergeCards(f.bookKey, id, related, "测试同一人物")
            assertEquals("MERGED", f.room.cards.card(id)?.status)
            assertEquals(related, f.db.characterCardDao.redirect(id)?.toCardId)
        }
        detail()
        compose.onNodeWithText("撤销本次合并").assertIsDisplayed().performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithText("撤销本次合并").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("detail-info").assertIsDisplayed()
        runBlocking {
            assertEquals("ACTIVE", f.room.cards.card(id)?.status)
            assertNull(f.db.characterCardDao.redirect(id))
            assertEquals(1, f.room.cards.changesOfCard(f.bookKey, id).count { it.op == "UNMERGE" })
        }
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasTestTag("section-关联人物"))
        compose.onNodeWithText("秦音 · 正式编号_2").assertHasClickAction()
        compose.onNodeWithText("合并到另一人物").assertDoesNotExist()
        compose.onNodeWithText("手动拆分所选台词").assertDoesNotExist()
    }

    @Test fun chapterEvidenceOpensGroupedSheetAndHighlightedThreeSliceContext() {
        detail()
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasContentDescription("查看原文证据"))
        compose.onAllNodesWithContentDescription("查看原文证据").onFirst().performClick()
        compose.onNodeWithTag("evidence-0").assertIsDisplayed()
        compose.onNodeWithText("[2]").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("active-slice").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("active-slice").assertIsDisplayed()
        compose.onNodeWithText("[2] 林砚把伞递给秦音。").assertIsDisplayed()
        compose.onAllNodesWithTag("context-slice").assertCountEquals(2)
        compose.onNodeWithText("[1] 雨声渐密。").assertIsDisplayed()
        compose.onNodeWithText("[3] 她终于笑了。").assertIsDisplayed()
    }

    @Test fun oneHundredTwentySpeakingChaptersAreChunkedIntoThreeToggleGroups() {
        detail()
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasTestTag("section-出场章节"))
        for (index in 0..2) compose.onNodeWithTag("chapter-header-$index").assertExists()
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasTestTag("chapter-header-0"))
        compose.onNodeWithTag("chapters-0").assertIsDisplayed()
        compose.onNodeWithTag("chapter-header-0").performClick()
        compose.onNodeWithText("50").assertDoesNotExist()
        compose.onNodeWithTag("chapters-1").assertIsDisplayed()
        compose.onNodeWithTag("chapters-2").assertIsDisplayed()
        compose.onNodeWithTag("chapter-header-0").assertHasClickAction()
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasTestTag("chapter-header-1"))
        compose.onNodeWithTag("chapter-header-1").performClick()
        compose.onNodeWithTag("chapters-1").assertExists()
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasText("51"))
        compose.onNodeWithText("51").assertIsDisplayed()
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasTestTag("chapter-header-1"))
        compose.onNodeWithTag("chapter-header-1").performClick()
        compose.onNodeWithText("100").assertDoesNotExist()
    }
}
