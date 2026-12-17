package io.legado.app.feature.audiovisual.theater

import android.app.Application
import android.graphics.Bitmap
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaDirectionPlanEntity
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity
import io.legado.app.domain.model.readaloud.visual.EmotionBucket
import io.legado.app.help.readaloud.audio.SoundscapeDirectorService
import io.legado.app.help.readaloud.visual.VisualStyleStore
import io.legado.app.support.CardFirstIntegrationFixture
import io.legado.app.ui.book.readaloud.player.TheaterCoverStatus
import io.legado.app.ui.book.readaloud.player.theaterCoverInfo
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AudioVisualTheaterTest {
    @Test fun readyFrameHasPriorityOverPlanningAndGenerating() {
        assertEquals(TheaterCoverStatus.UNAVAILABLE, theaterCoverInfo(0, 0, false, false, false).status)
        assertTrue(theaterCoverInfo(0, 3, false, false, false).hint.contains("未配置"))
        assertEquals(TheaterCoverStatus.GENERATING, theaterCoverInfo(0, 0, true, false, false).status)
        val busy = theaterCoverInfo(0, 6, false, true, true)
        assertEquals(TheaterCoverStatus.GENERATING, busy.status)
        assertTrue("0/6" in busy.hint)
        assertEquals(TheaterCoverStatus.READY, theaterCoverInfo(1, 6, true, true, false).status)
    }

    @Test fun manualOrientationOverridesAspectUntilManualModeIsCleared() {
        for (aspect in listOf("16:9", "9:16", "")) {
            for (preference in listOf("16:9", "9:16", "auto")) {
                assertTrue(resolveTheaterOrientation(true, preference, aspect))
                assertFalse(resolveTheaterOrientation(false, preference, aspect))
                val expected = preference == "16:9" || preference == "auto" && aspect == "16:9"
                assertEquals(expected, resolveTheaterOrientation(null, preference, aspect))
            }
        }
    }

    @Test fun screenStaysOnOnlyWhileTheaterPlaybackIsActive() {
        assertFalse(shouldKeepTheaterScreenOn(active = false, isPaused = false, stopped = false))
        assertFalse(shouldKeepTheaterScreenOn(active = true, isPaused = true, stopped = false))
        assertFalse(shouldKeepTheaterScreenOn(active = true, isPaused = false, stopped = true))
        assertTrue(shouldKeepTheaterScreenOn(active = true, isPaused = false, stopped = false))
    }

    @Test fun orientationLockDecouplesFromManualToggleAndBlocksSwitchWhenLocked() {
        val unlocked = TheaterUiState(orientationLocked = false, manualLandscape = null)
        val rotated = unlocked.rotate(currentLandscape = false)
        assertEquals(true, rotated.manualLandscape)
        val locked = rotated.toggleLock(currentLandscape = true)
        assertTrue(locked.orientationLocked)
        assertEquals(true, locked.manualLandscape)
        assertEquals(locked, locked.rotate(currentLandscape = true))
        val unlockedAgain = locked.toggleLock(currentLandscape = true)
        assertFalse(unlockedAgain.orientationLocked)
        assertNull(unlockedAgain.manualLandscape)
    }

    @Test fun cameraTimingIsBoundedAndStaticDoesNotTick() {
        for (camera in listOf("push_in", "pull_out", "pan_left", "pan_right")) {
            assertEquals(5000, cameraDuration(camera, 1))
            assertEquals(9000, cameraDuration(camera, 10))
            assertEquals(14000, cameraDuration(camera, 90))
        }
        assertEquals(0, cameraDuration("static", 1))
        assertEquals(450, cameraDuration("shake_light", 1))
        assertEquals(700, cameraDuration("shake_heavy", 1))
        assertEquals(260, cameraDuration("flash", 1))
    }

    @Test fun onlyCurrentSourceAndExistingFramesArePlayableWithPreviousFrameFallback() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val book = f.bookKey
            val file = File(f.app.cacheDir, "portrait-shot.png")
            file.outputStream().use { Bitmap.createBitmap(16, 32, Bitmap.Config.ARGB_8888)
                .compress(Bitmap.CompressFormat.PNG, 100, it) }
            f.db.raBuildDao.upsertBuild(RaChapterBuildEntity(book, f.sourceKey, 0, "hash", "SCRIPT_READY", "a"))
            f.db.raDirectionDao.upsertPlan(RaDirectionPlanEntity("p", "a", book, 0, SoundscapeDirectorService.MODULE, "READY"))
            val first = RaStoryboardShotEntity("s1", "p", "a", book, 0, 1, 1, 2, 1, 2,
                sceneName = "城楼", imagePrompt = "城楼", styleCardId = VisualStyleStore.DEFAULT,
                status = "READY", imagePath = file.absolutePath, aspect = "16:9")
            val second = first.copy(id = "s2", shotNo = 2, startLine = 3, endLine = 5, imagePath = "missing.webp")
            f.visual.saveStoryboard("p", listOf(first, second))
            assertTrue(f.storyboardVisual.playbackShots(book, "wrong", 0).first().isEmpty())
            val pictures = f.storyboardVisual.playbackShots(book, f.sourceKey, 0)
            val frames = pictures.first()
            assertEquals("9:16", frames.first().aspect)
            assertEquals("", frames.last().imagePath)
            assertEquals(first.id, frames.frameAt(4)?.id)
            assertEquals(first.id, frames.frameAt(0)?.id)
            assertTrue(file.delete())
            assertNull(pictures.first().frameAt(1))
        }
    }

    @Test fun historicalOwnerAndEmotionMustMatchTheSameAppearance() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val book = f.bookKey
            val owner = f.room.cards.createCard(book, "叶濯", "核心", "男", "青年", 0, emptyList()).internalId
            val other = f.room.cards.createCard(book, "嘉宾(叶濯)", "核心", "男", "青年", 0, emptyList()).internalId
            f.room.cards.addLink(book, owner, other, "同体")
            suspend fun put(name: String, version: Int, chapter: Int, emotion: String = "平静"): String {
                val path = File(f.app.cacheDir, "$name.png")
                path.outputStream().use { Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                    .compress(Bitmap.CompressFormat.PNG, 100, it) }
                val kind = if (emotion != "平静") "portrait_emotion" else if (version == 0) "portrait_base" else "portrait_appearance"
                assertTrue(f.visual.insertAsset(RaVisualAssetEntity(name, book, kind, owner, version, chapter,
                    emotion, VisualStyleStore.DEFAULT, status = "READY", filePath = path.absolutePath)))
                return path.absolutePath
            }
            val base = put("base", 0, 0)
            val angry = put("angry", 0, 0, "愤怒")
            val coat = put("coat", 1, 4)
            val later = put("later", 1, 5, "愤怒")
            suspend fun face(chapter: Int, emotion: String, who: String = owner) =
                f.portraitVisual.theaterPortrait(book, chapter, who, EmotionBucket.classify(emotion))
            assertEquals(base, face(0, "平静"))
            assertEquals(angry, face(0, "怒斥"))
            assertEquals(angry, face(3, "愤怒", other))
            assertEquals(base, face(3, "惊讶"))
            assertEquals(coat, face(4, "愤怒"))
            assertEquals(later, face(5, "愤怒", other))
            assertTrue(File(coat).delete())
            assertEquals(base, face(5, "平静"))
        }
    }
}
