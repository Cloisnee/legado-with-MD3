package io.legado.app.help.readaloud.fourstage

import android.app.Application
import android.media.MediaPlayer
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.*
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.help.readaloud.analysis.v4.VoiceCastingService
import io.legado.app.help.readaloud.playback.AudioCachePublisher
import io.legado.app.help.readaloud.playback.AudioSynthRegistry
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.io.File

/** R2-P1-09 / P1-10 生产护栏及声态、试听生命周期新增反例。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class FourStageRound2FixRoomTest {
    private lateinit var db: AppDatabase
    private lateinit var app: Application
    private lateinit var builds: RaBuildRepository
    private lateinit var characters: RaCharacterRepository
    private lateinit var maintenance: RaBookMaintenanceRepository

    @Before fun setup() {
        app = ApplicationProvider.getApplicationContext()
        app.injectAsAppCtx()
        io.legado.app.help.readaloud.audio.AudioPlanStore.remember(app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        characters = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, WordLibraryRepository(app))
        maintenance = RaBookMaintenanceRepository(app, db, db.raBuildDao, db.raCharacterDao,
            ReadAloudAudioCacheRepository(app),
            ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds), builds,
            RaPlanARepository(db, db.raPlanADao), db.raDirectionDao)
    }
    @After fun close() { db.close() }

    private fun segment(no: Int, text: String = "同人台词。") = RaSegment(
        id = "s$no", analysisId = "a", bookKey = "b", chapterIndex = 0,
        paragraphIndex = 0, start = (no - 1) * text.length, end = no * text.length,
        chapterPosition = 0, text = text, roleType = SpeechRoleType.Character,
        characterId = "c", sliceNoStart = no, sliceNoEnd = no, sliceNosJson = "[$no]",
    )

    @Test fun `无覆盖时相邻切片合并但第二句用户覆盖不可跨越`() {
        val slices = listOf(segment(1), segment(2))
        val merged = FinalSegmentMerger.merge(slices)
        assertEquals(1, merged.size)
        assertEquals("[1,2]", merged.single().sliceNosJson)
        val override = RaSegmentOverride("b", 0, 0,
            io.legado.app.domain.model.readaloud.spanOverrideKey(slices[1].text, slices[1].start, slices[1].end),
            characterId = "c", voiceProfileId = "vp_user")
        val protected = FinalSegmentMerger.merge(slices, overrides = listOf(override))
        assertEquals(2, protected.size)
        assertEquals(SpeechResolutionSource.User, protected[1].source)
        assertEquals("vp_user", protected[1].voiceProfileId)
        assertEquals(1, protected[1].sliceNoStart.let { protected[1].sliceNoEnd - it + 1 })
    }

    @Test fun `User 来源本身阻止切片合并且不连坐无覆盖相邻片`() {
        val effective = listOf(segment(1).copy(source = SpeechResolutionSource.User), segment(2), segment(3))
        val rows = FinalSegmentMerger.merge(effective)
        assertEquals(2, rows.size)
        assertEquals("[2,3]", rows[1].sliceNosJson)
    }

    @Test fun `删书先撤销代次再取消合成最后删除缓存文件`() = runBlocking {
        val key = "delete-order-r2"
        val generation = builds.generation()
        val file = ReadAloudAudioCacheRepository(app).cueFile(key, 0, 0, "hash")
        file.parentFile!!.mkdirs(); file.writeText("before-delete")
        val owner = Job()
        var cancelledBeforeFiles = false
        owner.invokeOnCompletion {
            cancelledBeforeFiles = !builds.canUseGeneration(key, 0, generation) && file.exists()
        }
        AudioSynthRegistry.register(key, owner)
        assertTrue(maintenance.deleteBook(key, "删书顺序"))
        assertTrue(owner.isCancelled)
        assertTrue(cancelledBeforeFiles)
        assertFalse(file.exists())
        assertFalse(builds.canUseGeneration(key, 0, generation))
        AudioSynthRegistry.unregister(key, owner)
    }

    @Test fun `迟到合成临时文件在删书后不可发布正式缓存`() = runBlocking {
        val key = "publish-r2"
        val generation = builds.generation()
        val file = File(app.cacheDir, "r2-late-${System.nanoTime()}.mp3")
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val attempt = async {
            AudioCachePublisher.synthesize(builds, key, 0, generation, file) { part ->
                part.writeText("real-temporary-output")
                started.complete(Unit)
                finish.await()
                null
            }
        }
        started.await()
        builds.deleteBook(key, "迟到发布")
        finish.complete(Unit)
        assertNotNull(attempt.await())
        assertFalse(file.exists())
        assertTrue(file.parentFile!!.listFiles().orEmpty().none { it.name.startsWith(file.name + ".part_") })
    }

    @Test fun `正常合成原子落位且取消时清理part并注销owner`() = runBlocking {
        val file = File(app.cacheDir, "r2-publish-${System.nanoTime()}.mp3")
        val gen = builds.generation()
        assertNull(AudioCachePublisher.synthesize(builds, "live-r2", 0, gen, file) { part ->
            assertFalse(file.exists()); part.writeText("audio"); null
        })
        assertEquals("audio", file.readText()); file.delete()
        val started = CompletableDeferred<Unit>()
        val attempt = async {
            AudioCachePublisher.synthesize(builds, "cancel-r2", 0, gen, file) { part ->
                part.writeText("temporary"); started.complete(Unit); awaitCancellation()
            }
        }
        started.await(); AudioSynthRegistry.cancelBook("cancel-r2"); attempt.join()
        assertTrue(attempt.isCancelled)
        assertFalse(file.exists())
        assertTrue(file.parentFile!!.listFiles().orEmpty().none { it.name.startsWith(file.name + ".part_") })
    }

    @Test fun `播放器释放后引用清空第二次可重建`() {
        val repo = RaVoiceAuditionRepository(app, ReadAloudVoicePoolRepository(app))
        val field = RaVoiceAuditionRepository::class.java.getDeclaredField("player").apply { isAccessible = true }
        val first = MediaPlayer(); field.set(repo, first)
        repo.release(); assertNull(field.get(repo))
        val second = MediaPlayer(); field.set(repo, second)
        assertNotSame(first, field.get(repo))
        repo.release(); assertNull(field.get(repo)); repo.release()
    }

    @Test fun `声态refs为真实证物且continues不能扩散至未获准章节`() = runBlocking {
        val actor = characters.ensureCharacter("voice-r2", "张三", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit")
        val slices = listOf(ChapterSlice(1, 0, 1, 0, 3, "变声了"))
        val voice = VoiceObs("L1", "DISGUISE", "老者", "男", "老年", "核心",
            targetKey = null, apply = listOf(1..1), ev = EvidenceMap(mapOf("A" to listOf(1))), continuity = "continues")
        val ev = RaEvidence("ev_voice", "voice-r2", "a", 1, 0, 0, 3, "变声了", RaEvidenceType.VOICE_STATE,
            subjectLocalId = "a#L1", objectText = "老者|")
        val spec = VoiceStateBinder.specs(listOf(voice), mapOf("L1" to actor.id), slices, listOf(ev)).single()
        assertEquals(listOf("ev_voice"), spec.evidenceIds)
        assertEquals("continues", spec.continuity)
        val casting = VoiceCastingService(ReadAloudVoicePoolRepository(app), characters)
        val id = casting.ensureStateProfiles("voice-r2", 0, "第1章", listOf(spec), "hash1").values.single()
        val profile = characters.voiceProfilesOf(actor.id).single { it.id == id }
        assertTrue(profile.evidenceIdsJson.contains("ev_voice"))
        assertTrue(VoiceProfileSelector.canContinue(profile.rangeJson, 1, "现场"))
        assertFalse(VoiceProfileSelector.canContinue(profile.rangeJson, 1, "回忆"))
        assertFalse(VoiceProfileSelector.canContinue(profile.rangeJson, 2, "现场"))
        assertFalse(VoiceProfileSelector.rangeContains(profile.rangeJson, 1, 0, 1, "hash2"))
        casting.ensureStateProfiles("voice-r2", 1, "第2章", listOf(spec.copy(continuity = "ends")), "hash2")
        val ended = characters.voiceProfilesOf(actor.id).single { it.id == id }
        assertFalse(VoiceProfileSelector.canContinue(ended.rangeJson, 2, "现场"))
        assertTrue(VoiceProfileSelector.rangeContains(ended.rangeJson, 1, 0, 1, "hash2"))
    }
    @Test fun `手动全书区间编辑标user并真正命中原AI方案`() = runBlocking {
        val actor = characters.ensureCharacter("manual-r2", "张三", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit")
        val def = RaVoiceProfile("vp_def", "manual-r2", actor.id, voiceTag = "default")
        val manual = RaVoiceProfile("vp_manual", "manual-r2", actor.id, kind = RaVoiceProfileKind.DISGUISE,
            voiceTag = "older", source = "auto", rangeJson = VoiceProfileSelector.encodeSliceRange(0, "h", listOf(1..1)))
        characters.saveVoiceProfile(def); characters.saveVoiceProfile(manual)
        characters.updateVoiceProfileRange(manual.id, VoiceProfileSelector.parseChapterRange("")!!)
        val profiles = characters.voiceProfilesOf(actor.id)
        assertEquals("user", profiles.single { it.id == manual.id }.source)
        assertEquals(manual.id, VoiceProfileSelector.select(profiles, 99, 0, 1)?.id)
    }

    @Test fun `单句方案覆盖从saveOverride到Room再到实际选声不丢失`() = runBlocking {
        val key = "single-profile-r2"
        val actor = characters.ensureCharacter(key, "张三", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit")
        characters.saveVoiceProfile(RaVoiceProfile("single-def", key, actor.id, voiceTag = "natural"))
        characters.saveVoiceProfile(RaVoiceProfile("single-user", key, actor.id, kind = RaVoiceProfileKind.CUSTOM, voiceTag = "special"))
        val analysis = RaAnalysis("a-single", key, "src", 0, "h", "v4", RaAnalysisStatus.RESOLVED)
        val segment = segment(1).copy(analysisId = analysis.id, bookKey = key, characterId = actor.id)
        builds.saveAnalysisBundle(analysis, listOf(segment), emptyList(), emptyList(), emptyList(),
            RaChapterBuild(key, "src", 0, "h", RaChapterState.IDENTITY_READY, analysis.id))
        builds.saveOverride(key, 0, 0, io.legado.app.domain.model.readaloud.spanOverrideKey(segment.text, segment.start, segment.end),
            actor.id, false, "single-user")
        val saved = builds.segments(analysis.id).single()
        assertEquals(SpeechResolutionSource.User, saved.source)
        assertEquals("single-user", saved.voiceProfileId)
        assertEquals("single-user", builds.overrides(key, 0).single().voiceProfileId)
        val source = object : io.legado.app.help.readaloud.playback.SpeechVoiceSource {
            override suspend fun byTag(tag: String) = ReadAloudVoice(tag, "tts_server", "e", tag, tag)
            override suspend fun narrator() = ReadAloudVoice("narrator", "tts_server", "e", "n", "旁白")
            override suspend fun defaultDialog(gender: String, seed: Int): ReadAloudVoice? = null
        }
        val plan = io.legado.app.domain.usecase.BuildSpeechPlanUseCase(characters, source)(key, listOf(saved))
        assertEquals("special", plan.single().voice?.id)
    }

    @Test fun `单包跨两书全局主键碰撞必须首次写入前整批拒绝`() = runBlocking {
        val a = RaCharacterEntity("same-character", "import-a", "甲", gender = "男", ageBand = "青年", status = "ACTIVE", firstChapter = 0, lastChapter = 0)
        val b = a.copy(bookKey = "import-b", displayName = "乙")
        val json = RaJsonCodec.encode(ExportPackageV5(books = listOf(
            ExportBookV5("import-a", characters = listOf(a)), ExportBookV5("import-b", characters = listOf(b)))))
        assertFalse(maintenance.importBooksJson(json.byteInputStream()).first)
        assertTrue(db.raCharacterDao.allCharacters("import-a").isEmpty())
        assertTrue(db.raCharacterDao.allCharacters("import-b").isEmpty())
    }

    @Test fun `合法同槽反证不得抢先为前章已证别名创建第三档案`() = runBlocking {
        val key = "chronology-r2"
        val resolver = io.legado.app.help.readaloud.analysis.v4.IdentityResolver(characters, WordLibraryRepository(app))
        val first = RaLocalSpeaker("a1#L1", "a1", "L1", listOf("张三"), "张三", roleType = "核心")
        val second = RaLocalSpeaker("a2#L1", "a2", "L1", listOf("蒙面客"), "蒙面客", roleType = "核心")
        val endpoint = RaLocalMention("a2#L2", "a2", "L2", listOf("白衣客"), "白衣客", roleType = "核心")
        val equal = RaEvidence("e-equal", key, "a1", 1, 0, 0, 8, "张三正是白衣客", RaEvidenceType.ALIAS_EQUAL,
            subjectLocalId = first.id, objectText = "白衣客", grade = "A", verified = true)
        val denied = RaEvidence("e-deny", key, "a2", 2, 0, 0, 10, "蒙面客绝不是白衣客", RaEvidenceType.CONTRADICTION,
            subjectLocalId = second.id, objectText = "白衣客", objectLocalId = endpoint.id,
            assertion = "DENY", grade = "A", verified = true)
        val chapters = listOf(
            io.legado.app.help.readaloud.analysis.v4.IdentityResolver.BatchChapterInput(0, "第1章", listOf(first), listOf(equal), emptyMap()),
            io.legado.app.help.readaloud.analysis.v4.IdentityResolver.BatchChapterInput(1, "第2章", listOf(second), listOf(denied), emptyMap(), mentions = listOf(endpoint)),
        )
        val answers = resolver.prepareBatch(key, chapters, null)
        resolver.applyBatch(key, chapters, answers)
        val actors = characters.charactersRaw(key)
        assertEquals(setOf("张三", "蒙面客"), actors.map { it.displayName }.toSet())
        assertEquals(setOf("张三", "白衣客"), characters.aliasesOf(actors.single { it.displayName == "张三" }.id).map { it.surface }.toSet())
    }

    @Test fun `逆序恢复仅提及白衣客在更早实名发话后仍是张三且ID不变`() = runBlocking {
        val key = "reverse-name-r2"
        val resolver = io.legado.app.help.readaloud.analysis.v4.IdentityResolver(characters, WordLibraryRepository(app))
        val mention = characters.ensureCharacter(key, "白衣客", "核心", "未知", "未知", 1, listOf("白衣客"), "ACTIVE", "ai", "default")
        val speaker = RaLocalSpeaker("a#L1", "a", "L1", listOf("张三"), "张三", roleType = "核心")
        val proof = RaEvidence("ev_reverse", key, "a", 1, 0, 0, 8, "张三正是白衣客", RaEvidenceType.ALIAS_EQUAL,
            subjectLocalId = speaker.id, objectText = "白衣客", grade = "A", verified = true)
        val input = io.legado.app.help.readaloud.analysis.v4.IdentityResolver.BatchChapterInput(0, "第1章", listOf(speaker), listOf(proof))
        val answers = resolver.prepareBatch(key, listOf(input), null)
        val result = resolver.applyBatch(key, listOf(input), answers)
        assertEquals(mention.id, result.getValue(speaker.id).characterId)
        assertEquals("张三", characters.character(mention.id)?.displayName)
        assertEquals("batch_proof", characters.aliasesOf(mention.id).single { it.surface == "白衣客" }.source)
    }

}
