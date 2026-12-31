package io.legado.app.help.readaloud.cardfirst

import io.legado.app.support.importBooksZip
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry
import mockwebserver3.MockWebServer
import mockwebserver3.MockResponse
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit

import android.app.Application
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.help.readaloud.audio.*
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

internal fun ByteArrayOutputStream.manifest(): ExportPackageV8 =
    RaJsonCodec.decode(entries().getValue("manifest.json").decodeToString())

private fun ByteArrayOutputStream.entries(): Map<String, ByteArray> = ZipInputStream(toByteArray().inputStream()).use { zip ->
    buildMap { while (true) { val entry = zip.nextEntry ?: break; put(entry.name, zip.readBytes()) } }
}

private fun pack(entries: Map<String, ByteArray>) = ByteArrayOutputStream().apply {
    ZipOutputStream(this).use { zip ->
        entries.forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
    }
}.toByteArray().inputStream()

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[35])
class CardAssetMaintenanceTest {
    private suspend fun seed(f:CardFirstIntegrationFixture) = f.room.cards.createCard(f.bookKey,"林砚","核心","男","青年",0,emptyList())
    private suspend fun import(f:CardFirstIntegrationFixture,pkg:ExportPackageV8) = f.maintenance.importBooksZip(pack(mapOf("manifest.json" to RaJsonCodec.encode(pkg).toByteArray())))
    @Test fun exportByBookKeyContainsRealRoomAssetsForChineseBookName() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.book.name = "网恋对象不是人"
            f.db.bookDao.update(f.book)
            f.db.raBuildDao.upsertIdentity(RaBookIdentityEntity(
                bookUrl = f.book.bookUrl, bookKey = f.bookKey, sourceKey = f.sourceKey,
                bookName = f.book.name, author = f.book.author,
            ))
            assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val out = ByteArrayOutputStream()
            assertEquals(1, f.maintenance.exportBooksZip(listOf(f.bookKey), out))
            val exported = out.manifest().books.single()
            assertEquals(f.bookKey, exported.bookKey)
            assertEquals("网恋对象不是人", exported.identities.single().bookName)
            assertTrue(exported.cards.isNotEmpty())
            assertTrue(exported.cardVersions.isNotEmpty())
            assertTrue(exported.slices.isNotEmpty())
            assertTrue(exported.segments.isNotEmpty())
            assertTrue(exported.builds.isNotEmpty())
            assertEquals(f.room.cards.cards(f.bookKey).map { it.internalId }.toSet(), exported.cards.map { it.internalId }.toSet())
        }
    }

    @Test fun v7RoundTripKeepsUnvoicedCardsLinksRedirectsAndOneVoicePerCard() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val one=seed(f);val two=f.room.cards.createCard(f.bookKey,"伪装","核心","男","青年",0,emptyList())
            f.room.cards.addLink(f.bookKey,one.internalId,two.internalId,"稳定伪装")
            f.room.cards.bindVoice(RaCardVoiceEntity(two.internalId,f.bookKey,voiceTag="男青年01"))
            val out=ByteArrayOutputStream();assertEquals(1,f.maintenance.exportBooksZip(listOf(f.bookKey),out))
            val decoded=out.manifest()
            assertEquals(8,decoded.schemaVersion);assertEquals(2,decoded.books.single().cards.size)
            assertTrue(f.maintenance.deleteBook(f.bookKey,"测试"))
            assertTrue(f.maintenance.importBooksZip(out.toByteArray().inputStream()).first)
            assertEquals(setOf(one.internalId,two.internalId),f.room.cards.cards(f.bookKey).map { it.internalId }.toSet())
            assertEquals(1,f.room.cards.linksOfBook(f.bookKey).size);assertEquals(1,f.room.cards.voicesOfBook(f.bookKey).size)
        }
    }
    @Test fun importRejectsOldVersionCrossBookRowsDanglingKeysAndCyclesAtomically() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val card=seed(f)
            assertFalse(f.maintenance.importBooksZip("""{"schemaVersion":5,"books":[]}""".byteInputStream()).first)
            val base=ExportBookV8(f.bookKey,cards=listOf(card))
            val bad=listOf(
                base.copy(cardVoices=listOf(RaCardVoiceEntity(card.internalId,"another",voiceTag="坏声线"))),
                base.copy(cardVoices=listOf(RaCardVoiceEntity("missing",f.bookKey))),
                base.copy(cardRedirects=listOf(RaCardRedirectEntity(card.internalId,f.bookKey,card.internalId,"环",createdChapter=0))),
                base.copy(cardVoices=listOf(RaCardVoiceEntity(card.internalId,f.bookKey,voiceFromCardId=card.internalId))),
                base.copy(identities=listOf(RaBookIdentityEntity("foreign", "other", "source"))),
                base.copy(segments=listOf(RaSegmentEntity("s","a","other",0,0,0,1,0,"x","character",characterId=card.internalId)))
            )
            bad.forEachIndexed { index,b ->
                assertFalse("bad package $index must reject",import(f,ExportPackageV8(books=listOf(b))).first)
                assertEquals(card,f.room.cards.card(card.internalId))
            }
        }
    }
    @Test fun importedIdsCannotOverwriteOrRedirectAnotherBookOrMappedUrl() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val card=seed(f)
            val foreign=f.room.cards.createCard("other","其他书人物","核心","男","青年",0,emptyList())
            val foreignVoice=RaCardVoiceEntity(foreign.internalId,"other",voiceTag="其他书声线")
            f.room.cards.bindVoice(foreignVoice)
            val bad=ExportPackageV8(books=listOf(ExportBookV8(f.bookKey,cards=listOf(card),
                cardRedirects=listOf(RaCardRedirectEntity(foreign.internalId,f.bookKey,card.internalId,"跨书攻击",createdChapter=0)))))
            assertFalse(import(f,bad).first)
            val badUrl=ExportPackageV8(books=listOf(ExportBookV8("new-book",identities=listOf(RaBookIdentityEntity(f.book.bookUrl,"new-book",f.sourceKey)))))
            assertFalse(import(f,badUrl).first)
            assertEquals(foreignVoice,f.room.cards.voice(foreign.internalId))
            assertNull(f.db.characterCardDao.redirect(foreign.internalId))
            assertEquals(f.bookKey,f.identities.bookKeyOf(f.book.bookUrl))
        }
    }
    @Test fun importRejectsDuplicateBooksBadDocumentAndTamperedPortraitWithoutClearingExistingData() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val card=seed(f);val b=ExportBookV8(f.bookKey,cards=listOf(card))
            val bad=listOf(ExportPackageV8(books=listOf(b,b)),ExportPackageV8(books=listOf(b.copy(cards=listOf(card.copy(cardDocumentJson="{}"))))),
                ExportPackageV8(books=listOf(b.copy(mediaSha256=mapOf("portraits/legacy/${card.internalId}.webp" to "wrong")))))
            bad.forEach { assertFalse(import(f,it).first);assertEquals(card,f.room.cards.card(card.internalId)) }
        }
    }
    @Test fun deletingOnePlanPreservesOtherUrlsAndLastPlanRemovesFileAndEmptyDirectory() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val plan=AudioPlan(scriptHash="h",sfx=listOf(AudioPlanItem(0,"sfx",tag="敲门")))
            assertTrue(AudioPlanStore.save(f.bookKey,"url-a",0,plan));assertTrue(AudioPlanStore.save(f.bookKey,"url-b",1,plan))
            val file=File(f.base,"data/books/${f.bookKey}/audio_plan.json")
            AudioPlanStore.delete(f.bookKey,setOf("url-a"),setOf(0))
            assertTrue(file.isFile);assertTrue(file.readText().contains("url-b"));assertFalse(file.readText().contains("url-a"))
            AudioPlanStore.delete(f.bookKey,setOf("url-b"),setOf(1))
            assertFalse(file.exists());assertFalse(file.parentFile!!.exists())
        }
    }
    @Test fun wholeBookDeletionClearsEmptyPlanDirectoryAndAllMappingsButPreservesOtherBook() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            seed(f);val other=f.room.cards.createCard("other","其他","核心","女","青年",0,emptyList())
            f.identities.onSourceChanged(f.book.bookUrl,"other-url",f.sourceKey)
            val dir=File(f.base,"data/books/${f.bookKey}").apply { mkdirs() }
            File(dir,"audio_plan.json").writeText("""{"version":1,"plans":{}}""")
            assertTrue(f.maintenance.deleteBook(f.bookKey,"测试"));assertFalse(dir.exists())
            assertTrue(f.room.cards.cards(f.bookKey).isEmpty());assertNotNull(f.room.cards.card(other.internalId))
            assertNull(f.identities.bookKeyOf(f.book.bookUrl));assertNull(f.identities.bookKeyOf("other-url"))
        }
    }
    @Test fun lightweightDeleteKeepsCardsAndTailRollbackRestoresEarlierVersion() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val first=f.input(0)
            assertTrue(f.pipeline.ensureScript(first,AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val identity=f.room.cards.cards(f.bookKey).single().internalId
            assertTrue(f.pipeline.ensureCards(f.input(1),AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            f.room.builds.deleteChapters(f.bookKey,f.sourceKey,listOf(0))
            assertEquals("CARDS_READY",f.room.chapters.build(f.bookKey,f.sourceKey,0)?.state)
            assertNull(f.room.chapters.checkpoint(f.bookKey,f.sourceKey,0,first.contentHash,CardFirstPipeline.STAGE_SCRIPT_DRAFT,f.room.gate.generation()))
            assertNotNull(f.room.cards.card(identity))
            f.room.builds.deleteChapters(f.bookKey,f.sourceKey,listOf(1),rollbackFrom=1)
            assertNull(f.room.chapters.build(f.bookKey,f.sourceKey,1))
            assertEquals(0,f.room.cards.card(identity)?.currentChapter)
        }
    }
    @Test fun tailRollbackDeletesOnlyAudioPlansAtOrAfterRollbackChapter() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val plan = AudioPlan(scriptHash = "hash", sfx = listOf(AudioPlanItem(0, "sfx", tag = "门响")))
            for (chapter in 0..2) {
                assertTrue(AudioPlanStore.save(f.bookKey, f.book.bookUrl, chapter, plan.copy(scriptHash = "h$chapter")))
                f.db.raBuildDao.upsertBuild(RaChapterBuildEntity(
                    bookKey = f.bookKey, sourceKey = f.sourceKey, chapterIndex = chapter,
                    contentHash = "h$chapter", state = "CARDS_READY",
                ))
            }
            f.room.builds.deleteChapters(f.bookKey, f.sourceKey, listOf(1), rollbackFrom = 1)
            assertEquals("h0", AudioPlanStore.load(f.bookKey, f.book.bookUrl, 0)?.scriptHash)
            assertNull(AudioPlanStore.load(f.bookKey, f.book.bookUrl, 1))
            assertNull(AudioPlanStore.load(f.bookKey, f.book.bookUrl, 2))
        }
    }


    @Test fun zipRestoresAllMediaAndRejectsTruncationTraversalAndTamperingBeforeDeletion() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val k = f.bookKey
            assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val id = f.room.cards.cards(k).single().internalId
            val cloud = f.room.cards.createCard(k,"云端人物","核心","女","青年",0,emptyList())
            val voice = "data/audio/$k/voices/$id.mp3"
            val photo = "data/visual/$k/portraits/base.webp"
            val legacy = "data/portraits/$k/${cloud.internalId}.webp"
            val scene = "data/visual/$k/shots/scene.webp"
            val line = "data/audio/$k/1/0001_demo.mp3"
            val paths = listOf(voice, photo, legacy, scene, line)
            paths.forEach { File(f.base, it).apply { parentFile!!.mkdirs(); writeText(it) } }
            val silentFrames = requireNotNull(javaClass.getResourceAsStream("/r3/quiet.mp3")).use { it.readBytes() }
            File(f.base,voice).writeBytes(silentFrames)
            File(f.base,line).writeBytes(silentFrames)
            f.room.cards.updatePortrait(cloud.internalId, File(f.base,legacy).absolutePath)
            fun assertFile(p: String) = assertArrayEquals(if(p==voice || p==line) silentFrames else p.toByteArray(),File(f.base,p).readBytes())
            File(f.base, "$line.part_123").writeText("合成中的临时文件")
            f.room.cards.bindVoice(RaCardVoiceEntity(id,k,voiceMode="design_local",localRefPath=voice,refTranscript="测试稿"))
            f.room.cards.bindVoice(RaCardVoiceEntity(cloud.internalId,k,voiceMode="design_cloud",cloudVoiceId="never-export",locked=true))
            val a = requireNotNull(f.room.chapters.build(k, f.sourceKey, 0)?.analysisId)
            f.db.raDirectionDao.upsertPlan(RaDirectionPlanEntity("p",a,k,0,"PLAYBACK_BASE","READY"))
            val shot = RaStoryboardShotEntity("shot", "p", a, k, 0, 1, 1, 1, 1, 1, sceneName="镜头", imagePrompt="场景",
                styleCardId="style", status="READY", imagePath=scene)
            f.db.raVisualDao.saveShots(listOf(shot))
            val portrait = RaVisualAssetEntity("img", k, "portrait_base", id, styleCardId="style", status="READY", filePath=photo)
            f.db.raVisualDao.saveAssets(listOf(portrait))
            val out = ByteArrayOutputStream()
            assertEquals(1, f.maintenance.exportBooksZip(listOf(k), out))
            val entries = out.entries()
            assertEquals(setOf("manifest.json", "books/$k/voices/$id.mp3", "books/$k/portraits/visual/base.webp",
                "books/$k/portraits/legacy/${cloud.internalId}.webp", "books/$k/shots/scene.webp"), entries.keys)
            assertTrue(entries.keys.none { "audio_lib" in it || "audio_cache" in it || "_styles" in it })
            assertFalse(entries.getValue("manifest.json").decodeToString().contains("never-export"))
            val exported = out.manifest().books.single()
            assertTrue(exported.cardVoices.all { it.cloudVoiceId.isEmpty() })
            assertEquals("pool", exported.cardVoices.single { it.internalCardId == cloud.internalId }.voiceMode)
            assertEquals("design_local", exported.cardVoices.single { it.internalCardId == id }.voiceMode)
            val other = ByteArrayOutputStream()
            val options = BookZipExportOptions(false, false, false, true)
            f.maintenance.exportBooksZip(listOf(k), other, options)
            assertEquals(setOf("manifest.json", "books/$k/audio_cache/1/0001_demo.mp3"), other.entries().keys)
            val lean = other.manifest().books.single()
            assertTrue(lean.cardVoices.all { it.voiceMode == "pool" && it.localRefPath.isEmpty() })
            assertEquals("PENDING", lean.visualAssets.single().status); assertEquals("", lean.visualAssets.single().filePath)
            assertEquals("PENDING", lean.storyboardShots.single().status); assertEquals("", lean.storyboardShots.single().imagePath)
            assertEquals(silentFrames.size.toLong(), f.maintenance.estimateExportSizeBytes(listOf(k), options).chapterAudio)
            val intact = f.maintenance.snapshot(k)
            for (mask in 0..15) {
                fun enabled(n: Int) = mask and (1 shl n) != 0
                val opts = BookZipExportOptions(enabled(0),enabled(1),enabled(2),enabled(3))
                val target = ByteArrayOutputStream()
                assertEquals(1,f.maintenance.exportBooksZip(listOf(k),target,opts))
                val allowed = buildSet {
                    if (enabled(0)) add("voices/$id.mp3")
                    if (enabled(1)) { add("portraits/visual/base.webp"); add("portraits/legacy/${cloud.internalId}.webp") }
                    if (enabled(2)) add("shots/scene.webp")
                    if (enabled(3)) add("audio_cache/1/0001_demo.mp3")
                }
                val manifest = target.manifest()
                val projected = manifest.books.single()
                assertEquals(8,manifest.schemaVersion)
                assertEquals(allowed,projected.mediaBytes.keys)
                assertEquals(allowed,projected.mediaSha256.keys)
                assertEquals(allowed.map { "books/$k/$it" }.toSet()+"manifest.json",target.entries().keys)
                assertFalse(RaJsonCodec.encode(manifest).contains("never-export"))
                assertEquals(intact.segments,projected.segments)
                assertEquals(intact.directionLines,projected.directionLines)
                assertEquals(intact.cardVersions,projected.cardVersions)
                assertEquals(intact.originals,projected.originals)
                assertEquals(intact.builds,projected.builds)
                intact.ledger().requireMatches(f.maintenance.snapshot(k).ledger())
            }
            val original = f.room.cards.card(id)
            val bytes = out.toByteArray()
            val bad = listOf(pack(entries + ("../evil.txt" to byteArrayOf(1))), pack(entries + ("/evil" to byteArrayOf(1))),
                pack(entries + ("books\\escape" to byteArrayOf(1))), bytes.copyOf(bytes.size - 16).inputStream(),
                pack(entries + ("books/$k/portraits/legacy/${cloud.internalId}.webp" to byteArrayOf(1,2,3))))
            for (source in bad) {
                val result = f.maintenance.importBooksZip(source)
                assertFalse(result.first); assertTrue(result.second.contains("失败"))
                assertEquals(original, f.room.cards.card(id))
                paths.forEach { assertFile(it) }
            }
            assertTrue(f.maintenance.deleteBook(k, "测试"))
            paths.forEach { assertFalse(File(f.base, it).exists()) }
            val result = f.maintenance.importBooksZip(bytes.inputStream())
            assertTrue(result.second, result.first)
            paths.dropLast(1).forEach { assertFile(it) }
            assertEquals(portrait, f.visual.assetsOfBook(k).single())
            assertEquals(shot, f.db.raVisualDao.shotsOfBook(k).single())
            assertEquals(voice, f.room.cards.voice(id)?.localRefPath)
            assertFalse(File(f.base, line).exists())
        }
    }

    @Test fun secondBookSwitchFailureRollsBackFirstBookFilesAndWholeRoomTransaction() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val first = "a-book"; val second = "z-book"
            val row = f.room.cards.createCard(first,"原名","核心","女","青年",0,emptyList())
            val marker = File(f.base, "data/audio/$first/1/0001_hash.mp3").apply { parentFile!!.mkdirs(); writeText("不可丢失") }
            val blocker = File(f.base, "data/visual/$second").apply { parentFile!!.mkdirs(); writeText("冲突") }
            try {
                val result = import(f, ExportPackageV8(books = listOf(ExportBookV8(first), ExportBookV8(second))))
                assertFalse(result.first); assertTrue(result.second, result.second.contains("无法备份原目录"))
                assertEquals(row, f.room.cards.card(row.internalId)); assertEquals("不可丢失", marker.readText())
            } finally { blocker.delete(); marker.delete() }
        }
    }

    @Test fun deletingBookDeduplicatesCloudIdsAndPersistsFailedDeletes() = runBlocking {
        for (status in listOf(200, 503)) CardFirstIntegrationFixture().use { f ->
            MockWebServer().use { server ->
                server.start(); f.enableDesign(server.url("/v1").toString(), cloudMode = true)
                server.enqueue(MockResponse.Builder().code(status).body("""{"success":true}""").build())
                val one = seed(f)
                val two = f.room.cards.createCard(f.bookKey,"借声","核心","女","青年",0,emptyList())
                for (row in listOf(one,two)) f.room.cards.bindVoice(RaCardVoiceEntity(row.internalId,f.bookKey,
                    designProviderId="vd@" + f.models.load().providers.first { it.id == "vd" }.voiceEpoch, voiceMode="design_cloud", cloudVoiceId="test-cloud-$status"))
                assertTrue(f.maintenance.deleteBook(f.bookKey, "测试"))
                val hit = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                val payload = org.json.JSONObject(hit.body!!.utf8()).getJSONObject("input")
                assertEquals("delete_voice", payload.getString("action")); assertEquals("test-cloud-$status", payload.getString("voice_id"))
                val file = File(f.base, "_store/pending_cloud_voice_deletes.json")
                if (status == 200) withTimeout(5000) { while (file.readText().contains("test-cloud-$status")) delay(20) }
                else assertTrue(file.readText().contains("test-cloud-$status"))
                assertEquals(1, server.requestCount)
                assertTrue(f.room.cards.cards(f.bookKey).isEmpty())
            }
        }
    }
    @Test fun clearingDownloadedChaptersKeepsReferenceAndDeletingAssetsRemovesIt() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val cache = ReadAloudAudioCacheRepository(f.app)
            val key = f.bookKey
            val id = seed(f).internalId
            val frames = requireNotNull(javaClass.getResourceAsStream("/r3/quiet.mp3")).use { it.readBytes() }
            val ref = File(cache.bookDir(key), "voices/$id.mp3").apply { parentFile!!.mkdirs(); writeBytes(frames) }
            val path = "data/audio/$key/voices/$id.mp3"
            f.room.cards.bindVoice(RaCardVoiceEntity(id, key, voiceMode = "design_local", localRefPath = path, refTranscript="人物声线"))
            cache.ensureMeta(key, f.book.bookUrl, f.book.name, f.book.author)
            val cues = listOf(0, 11).map { cache.cueFile(key, it, 1, "hash").apply { parentFile!!.mkdirs(); writeText("章节") } }
            assertTrue(key in cache.listBooks())
            assertTrue(cache.clearChapterAudio(key))
            assertTrue(cues.none { it.exists() })
            assertFalse(key in cache.listBooks())
            assertArrayEquals(frames,ref.readBytes())
            assertNull(f.aiVoice.preview(requireNotNull(f.room.cards.voice(id)).copy(refTranscript="")))
            assertEquals(ref, f.aiVoice.preview(requireNotNull(f.room.cards.voice(id))))
            assertTrue(f.maintenance.deleteBook(key, "测试"))
            assertFalse(cache.bookDir(key).exists())
        }
    }
    @Test fun recreatedOwnerRejectsOldImportAndReclaimsOnlyItsPrivateOrphanFiles() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val row = seed(f)
            val book = f.bookKey
            val before = f.maintenance.snapshot(book)
            val generation = f.room.gate.generation()
            val bytes = RaJsonCodec.encode(ExportPackageV8(books = listOf(ExportBookV8(book)))).toByteArray()
            val preview = f.maintenance.previewBooksZip(pack(mapOf("manifest.json" to bytes)))
            val archive = File(f.app.cacheDir, "ra_import_preview_${preview.token}.zip")
            val unrelated = File(f.app.cacheDir, "ra_import_preview_personal.zip").apply { writeText("保留") }
            val staging = File(f.app.cacheDir, "ra_import_staging_${preview.token}").apply { mkdirs() }
            try {
                assertTrue(archive.isFile); assertTrue(staging.isDirectory)
                val restarted = f.newMaintenance()
                restarted.recoverRemovals()
                assertFalse(archive.exists()); assertFalse(staging.exists()); assertEquals("保留", unrelated.readText())
                assertEquals(false to "预览已失效，请重新选择文件", restarted.confirmImportBooksZip(preview.token))
                assertEquals(before, restarted.snapshot(book)); assertEquals(generation, f.room.gate.generation())
                assertEquals(row, f.room.cards.card(row.internalId))
            } finally { f.maintenance.cancelImportPreview(preview.token); unrelated.delete() }
        }
    }

    @Test fun privatePreviewLosesTwoVoicesButCannotCommitAfterCancelTamperingChangeOrReplay() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val k = f.bookKey
            val rows = listOf("甲角色", "乙角色").map { f.room.cards.createCard(k,it,"核心","女","青年",0,emptyList()) }
            val paths = rows.map { row ->
                val rel = "data/audio/$k/voices/${row.internalId}.mp3"
                f.room.cards.bindVoice(RaCardVoiceEntity(row.internalId,k,voiceMode="design_local",localRefPath=rel,refTranscript="原稿"))
                File(f.base, rel).apply { parentFile!!.mkdirs(); writeText("原文件") }
            }
            val repo = f.maintenance
            val old = repo.snapshot(k)
            val generation = f.room.gate.generation()
            suspend fun preview() = repo.previewBooksZip(pack(mapOf("manifest.json" to RaJsonCodec.encode(
                ExportPackageV8(books = listOf(ExportBookV8(k)))).toByteArray())))
            val journal = File(f.base, "_store/pending_cloud_voice_deletes.json")
            val journalBefore = journal.takeIf { it.isFile }?.readText()
            val inFlight = f.designs.scheduler.schedule(
                io.legado.app.help.readaloud.voice.VoiceDesignScheduler.Key(k, rows.first().internalId),
                AiProvider("in-flight", "fixture", "http://127.0.0.1/", "fixture"),
            ) { kotlinx.coroutines.awaitCancellation() }
            val p = preview()
            assertTrue(p.summary, p.summary.contains("参考音：将写入 0 个（其中覆盖 0 个），将移除 2 个"))
            assertTrue(p.summary.contains("甲角色") && p.summary.contains("乙角色"))
            fun archive(token: String) = File(f.app.cacheDir,"ra_import_preview_$token.zip")
            assertTrue(archive(p.token).isFile)
            repo.cancelImportPreview(p.token)
            assertFalse(archive(p.token).exists()); assertFalse(repo.confirmImportBooksZip(p.token).first)
            assertEquals(generation, f.room.gate.generation()); assertEquals(old, repo.snapshot(k))
            assertEquals(listOf("原文件", "原文件"), paths.map { it.readText() })
            assertEquals(journalBefore, journal.takeIf { it.isFile }?.readText())
            assertTrue(inFlight.isActive); assertEquals(1, f.designs.count(k))
            val bad = preview(); archive(bad.token).appendText("篡改")
            assertFalse(repo.confirmImportBooksZip(bad.token).first)
            val stale = preview(); paths.first().writeText("新文件")
            assertFalse(repo.confirmImportBooksZip(stale.token).first)
            assertEquals(generation, f.room.gate.generation()); assertEquals(old, repo.snapshot(k))
            assertEquals(listOf("新文件", "原文件"), paths.map { it.readText() })
            val ok = preview(); assertTrue(repo.confirmImportBooksZip(ok.token).first)
            assertFalse(repo.confirmImportBooksZip(ok.token).first); assertFalse(archive(ok.token).exists())
            withTimeout(3_000) { inFlight.join() }
            assertTrue(inFlight.isCancelled)
            assertEquals(generation+1, f.room.gate.generation()); assertTrue(paths.none { it.exists() })
            assertTrue(repo.snapshot(k).cards.isEmpty())
        }
    }


    @Test fun reasonOnlyPresenceRoundTripsAndRejectsOrphanHeadBatchSourceAndRefs() = runBlocking {
        for ((kind, op) in listOf("出场" to "APPEAR", "提及" to "MENTION")) {
            CardFirstIntegrationFixture().use { f ->
                val actor = seed(f)
                val id = actor.internalId
                f.witnessed(0, actor)
                val reason = if (kind == "出场") "林砚在门口停留并露出旧疤" else "门卫回忆林砚曾经在此驻守"
                f.response = { req -> if (req.getString("model") == "stage1")
                    """{"revisions":[{"id":"${actor.cardId}","appearanceEv":[{"kind":"$kind","reason":"$reason","slices":[99]}]}]}"""
                    else f.defaultResponse(req) }
                val result = f.pipeline.ensureCards(f.input(1, "$reason。"), AiPriority.P3_BACKGROUND)
                assertTrue(result.toString(), result is CardsOutcome.Ready)
                val out = ByteArrayOutputStream()
                assertEquals(1, f.maintenance.exportBooksZip(listOf(f.bookKey), out))
                val pkg = out.manifest()
                val book = pkg.books.single()
                val version = book.cardVersions.single { it.chapterIndex == 1 }
                val doc = requireNotNull(f.room.cards.decode(version.cardDocumentJson))
                val p = doc.chapterPresence.single()
                assertEquals("S1", p.source); assertEquals(kind, p.kind); assertEquals(reason, p.reason); assertTrue(p.refs.isEmpty())
                val change = book.cardChanges.single { it.op == op }
                assertEquals("[]", change.refsJson); assertEquals(version.cardBuildId, change.requestKey)
                assertEquals("$kind · $reason（未定位切片）", change.reason)
                val others = book.cardChanges - change
                fun altered(c: RaCardChangeEntity) = book.copy(cardChanges = others + c)
                fun alteredDoc(json: String) = book.copy(cardVersions = book.cardVersions - version + version.copy(cardDocumentJson = json))
                val current = book.cards.single()
                val forged = f.room.cards.encode(doc.copy(chapterPresence = listOf(p.copy(reason = "不同理由的伪造登记"))))
                val otherBatch = book.cardVersions.single { it.chapterIndex == 0 }
                val badRefs = requireNotNull(f.room.cards.decode(otherBatch.cardDocumentJson)).chapterPresence.single().refs
                val invalid = listOf(
                    book.copy(cardChanges = others), altered(change.copy(requestKey = otherBatch.cardBuildId)),
                    altered(change.copy(reason = "伪造")), altered(change.copy(source = "manual")),
                    altered(change.copy(refsJson = RaJsonCodec.encode(badRefs))),
                    book.copy(cards = listOf(current.copy(cardDocumentJson = forged))), alteredDoc(forged),
                    alteredDoc(f.room.cards.encode(doc.copy(chapterPresence = emptyList()))),
                    alteredDoc(f.room.cards.encode(doc.copy(chapterPresence = listOf(p.copy(source = "S3"))))),
                    alteredDoc(f.room.cards.encode(doc.copy(chapterPresence = listOf(p.copy(refs = badRefs))))),
                )
                invalid.forEachIndexed { i, bad ->
                    assertNotNull("$kind/$i", bad.validateForImport())
                    assertFalse("$kind/$i", import(f, pkg.copy(books = listOf(bad))).first)
                    assertEquals(current, f.room.cards.card(id))
                }
                assertTrue(f.maintenance.deleteBook(f.bookKey, "隔离回导"))
                assertNull(f.room.cards.card(id))
                val restored = f.maintenance.importBooksZip(out.toByteArray().inputStream())
                assertTrue(restored.second, restored.first)
                val after = requireNotNull(f.room.cards.versionAt(f.bookKey, id, 1))
                assertEquals(doc, f.room.cards.decode(after.cardDocumentJson))
                assertEquals(change, f.room.cards.changesOfCard(f.bookKey, id).single { it.op == op })
                val history = f.room.cards.historyCorpus(f.bookKey, 2).single()
                assertEquals(0, history.lastAppearanceChapter); assertEquals(1, history.appearanceCount)
            }
        }
    }

    @Test fun importPreviewDistinguishesSameTitlesAndComputesEachMediaSetByIdentity() {
        val key = "book-0000000001"
        val before = setOf("voices/one.wav", "voices/old.wav", "portraits/visual/base.webp", "portraits/visual/smile.webp",
            "portraits/visual/changed.webp", "shots/a.webp", "audio_cache/1/0001_h.mp3", "audio_cache/2/0001_h.mp3")
        val after = setOf("voices/one.wav", "voices/new.wav", "portraits/visual/base.webp", "portraits/visual/smile.webp",
            "shots/b.webp", "audio_cache/2/0001_h.mp3")
        val parent = RaVisualAssetEntity("p",key,"portrait_base","id",styleCardId="s",filePath=BookMedia.path(key,"portraits/visual/base.webp"))
        val smile = parent.copy(id="e",kind="portrait_emotion",referenceAssetId="p",filePath=BookMedia.path(key,"portraits/visual/smile.webp"))
        val changed = parent.copy(id="v",kind="portrait_appearance",referenceAssetId="p",appearanceVersion=1,filePath=BookMedia.path(key,"portraits/visual/changed.webp"))
        fun book(k: String) = ExportBookV8(k,identities=listOf(RaBookIdentityEntity(k,k,"s","同名书")))
        val old = book(key).copy(visualAssets=listOf(parent, smile, changed))
        val next = book(key).copy(visualAssets=listOf(parent,smile), mediaSha256=after.associateWith { "0".repeat(64) })
        val summary = importImpact(old,next,before.mapTo(hashSetOf()) { BookMedia.path(key,it) })
        val other = book("book-0000000002")
        assertTrue(summary.startsWith("《同名书》· 0000000001"))
        assertTrue(importImpact(other,other,emptySet()).startsWith("《同名书》· 0000000002"))
        for (expected in listOf("参考音：将写入 2 个（其中覆盖 1 个），将移除 1 个", "基准头像：将写入 1 张（其中覆盖 1 张），将移除 0 张",
            "情绪与演进子图：将写入 1 张（其中覆盖 1 张），将移除 1 张", "分镜图：将写入 1 张（其中覆盖 0 张），将移除 1 张",
            "章节音频：将写入 1 条（其中覆盖 1 条），将移除 1 条")) assertTrue(summary, expected in summary.lines())
    }

    @Test fun missingRequiredLedgerAndChangedMediaAreRejectedEvenBeforeTheFirstSwap() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val key = f.bookKey
            val prefix = "books/$key/"
            val clip = requireNotNull(javaClass.getResourceAsStream("/r3/quiet.mp3")).use { it.readBytes() }
            val audio = File(f.base, "data/audio/$key/1/0001_ready.mp3")
            audio.parentFile!!.mkdirs()
            try {
                audio.writeBytes(clip)
                val before = f.maintenance.snapshot(key)
                val out = ByteArrayOutputStream()
                assertEquals(1, f.maintenance.exportBooksZip(listOf(key), out, BookZipExportOptions(includeChapterAudio = true)))
                val files = out.entries()
                val item = "audio_cache/1/0001_ready.mp3"
                val packed = out.manifest().books.single()
                val saved = files.getValue("manifest.json").decodeToString()
                val noLedger = org.json.JSONObject(saved).apply { remove("ledger") }.toString().encodeToByteArray()
                val noOrigins = org.json.JSONObject(saved).apply { getJSONArray("books").getJSONObject(0).remove("originals") }
                    .toString().encodeToByteArray()
                val wrongIndex = out.manifest().copy(ledger = listOf(packed.ledger().copy(chapters = emptyList())))
                val cases = listOf(
                    (files - (prefix + item)) to "媒体长度变化",
                    (files + (prefix + "portraits/legacy/unlisted.webp" to byteArrayOf(1))) to "存在未登记的媒体文件",
                    (files + (prefix + "audio_cache/1/" to byteArrayOf(1))) to "非法媒体路径",
                    (files + (prefix + "audio_cache/1/0001_READY.mp3" to clip)) to "路径非法或重复",
                    (files + ("manifest.json" to noLedger)) to "ledger",
                    (files + ("manifest.json" to noOrigins)) to "originals",
                    (files + ("manifest.json" to RaJsonCodec.encode(wrongIndex).encodeToByteArray())) to "发布章数不符"
                )
                for ((tampered, marker) in cases) {
                    val (ok, why) = f.maintenance.importBooksZip(pack(tampered))
                    assertFalse(ok)
                    assertTrue("$marker: $why", why.contains(marker))
                    before.ledger().requireMatches(f.maintenance.snapshot(key).ledger())
                    assertArrayEquals(clip, audio.readBytes())
                }
                val frozen = BookZipSnapshot(packed, mapOf(item to audio))
                audio.writeBytes(clip.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() })
                val reason = runCatching { listOf(frozen).writeZip(ByteArrayOutputStream()) }.exceptionOrNull()
                assertEquals("打包时媒体内容变化", reason?.message)
                before.ledger().requireMatches(f.maintenance.snapshot(key).ledger())
            } finally { audio.delete() }
        }
    }
}
