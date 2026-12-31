package io.legado.app.help.readaloud.cardfirst

import io.legado.app.support.importBooksZip
import android.app.Application
import io.legado.app.constant.AppLog
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.domain.model.readaloud.visual.EmotionBucket
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.help.readaloud.audio.AudioDirectorPrompt
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.help.readaloud.audio.AudioTagCodec
import io.legado.app.help.readaloud.visual.VisualStyleCard
import io.legado.app.help.readaloud.visual.VisualStyleStore
import io.legado.app.support.CardFirstIntegrationFixture
import io.legado.app.ui.book.readaloud.cache.TtsCacheTab
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class RaVisualRoomTest {
    @Test fun threeLogTabsDoNotOverlapAndHaveLocalizedTitles() {
        CardFirstIntegrationFixture().use {
            AppLog.clear()
            AppLog.putAnalysis("analysis")
            AppLog.putAudioVisual("visual")
            AppLog.putAudio("audio")
            AppLog.put("general")
            val entries = AppLog.logsFlow.value
            assertEquals(3, TtsCacheTab.entries.size)
            assertEquals(listOf("analysis", "visual", "audio"), TtsCacheTab.entries.map { tab ->
                entries.single { it.category == tab.category }.message
            })
            for ((folder, value) in listOf("values" to "Audio-visual", "values-zh-rCN" to "视听规划")) {
                assertTrue(File("src/main/res/$folder/strings.xml").readText().contains("name=\"tts_log_tab_audio_visual\">$value</string>"))
            }
        }
    }

    @Test fun sevenBucketsPreferSpecificPhrasesAndFallBackToNeutral() {
        assertEquals(7, EmotionBucket.entries.size)
        assertEquals(EmotionBucket.entries.toList(), listOf("自然", "雀跃", "冷厉", "哽咽", "震惊", "宠溺", "冷笑").map { EmotionBucket.classify(it) })
        listOf("", "生僻", "平淡").forEach { assertEquals(EmotionBucket.平静, EmotionBucket.classify(it)) }
    }

    @Test fun stylesSeedPersistEditResetAndDelete() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val first = f.styles.load()
            assertEquals("auto", first.defaultAspectMode)
            assertEquals("dialogue", first.passerbyPortraitMode)
            assertEquals(6, first.cards.size)
            assertEquals(6, first.cards.map { it.dialogSkinId }.distinct().size)
            val builtin = first.cards.first()
            f.styles.save(builtin.copy(name = "已修改"))
            assertEquals("已修改", VisualStyleStore(f.app).load().cards.first().name)
            f.styles.restore(builtin.id)
            f.styles.delete(builtin.id)
            assertEquals(first, f.styles.load())
            val custom = VisualStyleCard("custom", "自定义", "场景", "内景")
            f.styles.save(custom)
            f.styles.save(custom.copy(name = "修改"))
            f.styles.update { it.copy(defaultAspectMode = "16:9", passerbyPortraitMode = "off") }
            val restored = VisualStyleStore(f.app).load()
            assertEquals("16:9", restored.defaultAspectMode)
            assertEquals("off", restored.passerbyPortraitMode)
            assertEquals("修改", restored.cards.last().name)
            assertEquals(7, restored.cards.size)
            f.styles.delete(custom.id)
            assertEquals(first.cards, VisualStyleStore(f.app).load().cards)
        }
    }

    @Test fun timeTravelLockIndependentAspectRollbackAndDelete() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val book = f.bookKey
            suspend fun at(chapter: Int) = f.visual.effectiveStyleForChapter(book, chapter)
            assertEquals("urban_modern", at(0).card.id)
            f.visual.saveAiStyleUpdate(book, 0, "guofeng_ink")
            f.visual.saveAiStyleUpdate(book, 4, "cyber_neon")
            assertEquals("cyber_neon", at(4).card.id)
            assertEquals("guofeng_ink", at(1).card.id)
            f.visual.setUserBookStyleLock(book, "anime_light")
            f.visual.setBookAspect(book, "9:16")
            f.visual.saveAiStyleUpdate(book, 6, "fantasy_epic")
            assertEquals("anime_light", at(0).card.id)
            assertEquals("anime_light", at(7).card.id)
            f.visual.clearUserBookStyleLock(book)
            assertEquals("cyber_neon", at(7).card.id)
            assertEquals("9:16", at(7).preferredAspect)
            for (chapter in 4..7) {
                val result = f.pipeline.ensureCards(f.input(chapter), AiPriority.P3_BACKGROUND)
                assertTrue(result.toString(), result is CardsOutcome.Ready)
            }
            f.maintenance.deleteChapters(book, f.sourceKey, emptyList(), rollbackFrom = 4)
            assertTrue(f.maintenance.snapshot(book).builds.isEmpty())
            assertEquals("guofeng_ink", at(7).card.id)
            val dir = File(f.base, "data/visual/$book")
            dir.mkdirs()
            File(dir, "old.webp").writeText("cached")
            assertTrue(f.maintenance.deleteBook(book, "书"))
            assertFalse(dir.exists())
            assertTrue(f.db.raVisualDao.stylesOfBook(book).isEmpty())
        }
    }

    @Test fun publishedAudioShotsStylesAndPendingAppearanceRoundTripWithLineLabels() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.configureModels(director = true)
            val input = f.input()
            assertTrue(f.pipeline.ensureScript(input, AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val id = requireNotNull(f.room.chapters.build(f.bookKey, f.sourceKey, 0)?.analysisId)
            val lines = f.room.chapters.scripts(id)
            f.response = { f.visualResponse(it) }
            val notification = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(15000) { AudioPlanStore.updates.first { it.bookKey == f.bookKey && it.plan.analysisId == id } }
            }
            f.soundscape.schedule(f.book.bookUrl, f.bookKey, f.sourceKey, 0, input.contentHash, id, lines, input.generation)
            val event = notification.await()
            val request = f.requests.single { it.getString("model") == "director" }
            assertEquals(AudioDirectorPrompt.DEFAULT, f.system(request))
            val script = f.user(request).getJSONArray("script")
            assertEquals(lines.size, script.length())
            lines.forEachIndexed { i, row ->
                assertEquals("[${i+1}]", script.getJSONArray(i).getString(0))
                assertTrue(script.getJSONArray(i).getString(3).startsWith(row.text))
            }
            assertEquals(event.plan, AudioPlanStore.load(f.bookKey, f.book.bookUrl, 0))
            val cues = f.visual.chapterCues(f.bookKey, f.sourceKey, 0)
            assertEquals(2, cues.audio.size)
            assertTrue(AudioTagCodec.chipsText(cues.tags(1)).contains("音效·踹门声"))
            assertTrue(AudioTagCodec.chipsText(cues.tags(1)).contains("环境·雪夜破庙"))
            assertEquals("🎬 镜1 · 缓推 · 空镜", cues.badge(1))
            assertEquals("", cues.badge(2))
            val shot = cues.shots.single()
            assertEquals(lines.first().sliceNoStart, shot.startSlice)
            assertEquals(lines.last().sliceNoEnd, shot.endSlice)
            assertEquals("scene", shot.shotType)
            assertEquals("[]", shot.presentCardIdsJson)
            assertTrue(shot.imagePrompt.startsWith("【全景·平视】"))
            assertEquals(event.plan.ambience + event.plan.sfx, cues.audio)
            assertTrue(f.visual.assetsOfBook(f.bookKey).isEmpty())
            val owner = f.room.cards.cards(f.bookKey).single().internalId
            val anchor = io.legado.app.data.entities.readaloud.RaVisualAssetEntity("portrait-root", f.bookKey,
                "portrait_base", owner, 0, 0, styleCardId = "guofeng_ink")
            assertTrue(f.visual.insertAsset(anchor))
            val asset = io.legado.app.data.entities.readaloud.RaVisualAssetEntity("portrait-signal", f.bookKey,
                "portrait_appearance", owner, 1, 0, styleCardId = "guofeng_ink", changeSummary = "眉间新增红痣", referenceAssetId = anchor.id)
            assertTrue(f.visual.insertAsset(asset))
            assertEquals("PENDING", f.visual.assetsOfBook(f.bookKey).single { it.id == asset.id }.status)
            assertEquals("眉间新增红痣", f.visual.assetsOfBook(f.bookKey).single { it.id == asset.id }.changeSummary)
            assertEquals("guofeng_ink", f.visual.effectiveStyleForChapter(f.bookKey, 0).card.id)
            val out = ByteArrayOutputStream()
            assertEquals(1, f.maintenance.exportBooksZip(listOf(f.bookKey), out))
            val data = out.manifest().books.single()
            assertNull(data.validateForImport())
            assertEquals(1, data.visualStyles.size)
            assertEquals(listOf(shot), data.storyboardShots)
            assertEquals(listOf(anchor, asset), data.visualAssets)
            assertNotNull(data.copy(visualAssets = listOf(asset)).validateForImport())
            assertNotNull(data.copy(visualAssets = listOf(anchor, asset.copy(referenceAssetId = null))).validateForImport())
            assertNotNull(data.copy(storyboardShots = listOf(shot.copy(planId = "missing"))).validateForImport())
            assertNotNull(data.copy(storyboardShots = listOf(shot.copy(presentCardIdsJson = "[\"missing\"]"))).validateForImport())
            assertNotNull(data.copy(visualAssets = listOf(anchor, asset.copy(internalCardId = "missing"))).validateForImport())
            assertNotNull(data.copy(visualStyles = listOf(data.visualStyles.single().copy(bookKey = "other"))).validateForImport())
            f.maintenance.deleteChapters(f.bookKey, f.sourceKey, listOf(0))
            assertTrue(f.db.raVisualDao.shotsOfBook(f.bookKey).isEmpty())
            assertTrue(f.visual.assetsOfBook(f.bookKey).isEmpty())
            assertTrue(f.db.raVisualDao.stylesOfBook(f.bookKey).isEmpty())
            val imported = f.maintenance.importBooksZip(out.toByteArray().inputStream())
            assertTrue(imported.second, imported.first)
            assertEquals(data.visualStyles, f.db.raVisualDao.stylesOfBook(f.bookKey))
            assertEquals(data.visualAssets, f.visual.assetsOfBook(f.bookKey))
            assertEquals(cues, f.visual.cues(id))
        }
    }
}
