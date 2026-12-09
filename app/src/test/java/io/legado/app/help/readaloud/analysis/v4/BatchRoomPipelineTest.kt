package io.legado.app.help.readaloud.analysis.v4

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.v4.RaAnalysisStatus
import io.legado.app.domain.model.readaloud.v4.RaCharacterAlias
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaResolution
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfileKind
import io.legado.app.domain.model.readaloud.v4.RaChapterState
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.domain.usecase.PlanOutcome
import io.legado.app.domain.usecase.PrepareChapterSpeechPlanUseCase
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.playback.SpeechVoiceSource
import io.legado.app.utils.MD5Utils
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 生产阶段1/阶段2/收敛 → Room → 播放计划；只替换外部模型为 loopback HTTP。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BatchRoomPipelineTest {
    private val voices = object : SpeechVoiceSource {
        override suspend fun byTag(tag: String) = ReadAloudVoice(tag, "tts_server", "e", tag, tag)
        override suspend fun narrator() = ReadAloudVoice("n", "tts_server", "e", "n", "旁白")
        override suspend fun defaultDialog(gender: String, seed: Int) = ReadAloudVoice("d", "tts_server", "e", "d", "默认")
    }

    @Test fun `display chapters one and two preserve actors narrator hashes evidence and playback voices`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val requests = AtomicInteger()
        val serverError = AtomicReference<Throwable?>()
        val paragraphs = listOf(
            listOf("张三说：“你好。”", "李四说：“再见。”", "叙述者写道：“这是旁白。”"),
            listOf("李四说：“回来了。”"),
        ).map { lines -> lines.mapIndexed { n, line -> CanonicalSpeechParagraph(n, line, n * 30) } }
        val stage2 = listOf(
            """{"type":"entities","entities":[{"bkey":"B1","name":"张三","roletype":"核心","gender":"男","age":"男青年","genderSource":"explicit","ageSource":"inferred"},{"bkey":"B2","name":"李四","roletype":"核心","gender":"女","age":"女青年","genderSource":"explicit","ageSource":"inferred"}]}""",
            """{"type":"chapter","ch":1,"seqmap":{"1":"B1","2":"B2","3":"N"},"localSpeakers":{"B1":{"name":"张三","aliases":[]},"B2":{"name":"李四","aliases":[]}},"mentions":[],"evidence":[{"type":"ATTRIBUTE","subject":"B1","object":"说话者","ch":1,"p":1,"quote":"张三说"}]}""",
            """{"type":"chapter","ch":2,"seqmap":{"1":"B2"},"localSpeakers":{"B2":{"name":"李四","aliases":[]}},"mentions":[],"evidence":[]}""",
            """{"type":"end","chapters":[1,2]}""",
        ).joinToString("\n", postfix = "\n")
        val thread = Thread({
            try {
                repeat(3) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream()
                        val headers = StringBuilder()
                        while (!headers.endsWith("\r\n\r\n")) {
                            val byte = input.read(); check(byte >= 0); headers.append(byte.toChar())
                        }
                        val length = Regex("Content-Length: (\\d+)", RegexOption.IGNORE_CASE)
                            .find(headers)?.groupValues?.get(1)?.toInt() ?: 0
                        val request = JSONObject(String(input.readNBytes(length), Charsets.UTF_8))
                        requests.incrementAndGet()
                        val content = AnswerCardHttpFixture.compatContent(request, stage2)
                        val bytes = (AnswerCardHttpFixture.event(content) + AnswerCardHttpFixture.end()).toByteArray()
                        socket.getOutputStream().apply {
                            write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                            write(bytes); flush()
                        }
                    }
                }
            } catch (error: Throwable) { serverError.set(error) }
        }, "batch-room-model").apply { isDaemon = true; start() }
        try {
            val planA = io.legado.app.data.repository.RaPlanARepository(db, db.raPlanADao)
            val builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
            val words = WordLibraryRepository(app)
            val characters = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, words)
            val casting = VoiceCastingService(ReadAloudVoicePoolRepository(app), characters)
            val resolver = IdentityResolver(characters, words)
            val models = AiModelRepository(app)
            val provider = AiProvider("fixture", "fixture", "http://127.0.0.1:${server.localPort}", "fixture-key")
            val model = AiModelEntry("fixture", provider.id, "fixture", "fixture", requestAttempts = 1, validateRetries = 1)
            assertTrue(models.save(AiModelsConfig(listOf(provider), listOf(model),
                AiStageAssignments(stage1 = listOf(model.id), stage2 = listOf(model.id)))))
            val config = AnalysisConfigStore(app)
            assertTrue(config.save(AnalysisConfigStore.Config(prevLimit = 0, nextLimit = 0)))
            val ai = AiSpeechClient(models, config, AiRequestScheduler())
            val catalog = ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds)
            val pipeline = SpeechAnalysisPipelineV4(
                RaBookIdentityRepository(db, db.raBuildDao, db.bookDao, builds), builds, characters,
                RaDirectionRepository(db.raDirectionDao), catalog,
                resolver, casting, words, models, ai, config, planA,
            )
            val runner = BatchAnalysisRunner(builds, characters, resolver, casting, models, ai, config, words, pipeline, catalog, planA)
            val inputs = paragraphs.mapIndexed { chapter, lines ->
                BatchAnalysisRunner.ChapterText(chapter, "第${chapter + 1}章", lines, "", "",
                    SpeechIdentity.chapterContentHash(lines))
            }
            val result = withTimeout(60_000) { runner.run("bk", "src", inputs, "fixture-response") }
            assertEquals(listOf(0, 1), result.ready)
            assertTrue(result.failed.isEmpty())
            val actors = characters.charactersRaw("bk")
            assertEquals(setOf("张三", "李四"), actors.map { it.displayName }.toSet())
            assertEquals(2, characters.voiceProfiles("bk").size)
            for (actor in actors) {
                val profile = characters.voiceProfiles("bk").single { it.characterId == actor.id }
                characters.saveVoiceProfile(profile.copy(voiceTag = actor.displayName, source = "user"))
            }
            val first = builds.segmentsOfChapter("bk", "src", 0)
            val firstPlan = BuildSpeechPlanUseCase(characters, voices)("bk", first)
            assertEquals(listOf("张三", "李四"), firstPlan.filter { it.segment.roleType != SpeechRoleType.Narrator }.map { it.voice?.displayName })
            assertTrue(first.any { it.text.contains("这是旁白") && it.roleType == SpeechRoleType.Narrator })
            assertEquals(listOf(1, 2), first.filter { it.roleType != SpeechRoleType.Narrator }.map { it.seq })
            val second = builds.segmentsOfChapter("bk", "src", 1)
            assertEquals(actors.single { it.displayName == "李四" }.id, second.single { it.seq == 1 }.characterId)
            for (input in inputs) {
                val build = builds.getBuild("bk", "src", input.chapterIndex)!!
                assertEquals(input.contentHash, build.contentHash)
                assertEquals(RaChapterState.IDENTITY_READY, build.state)
                assertEquals(0, build.attempts)
                val analysis = builds.analysisById(build.analysisId!!)!!
                assertTrue(analysis.observationJson.contains("genderSource"))
                assertEquals(model.id, analysis.modelId)
            }
            val aid = builds.getBuild("bk", "src", 0)!!.analysisId!!
            assertEquals(2, db.raDirectionDao.lines(requireNotNull(db.raDirectionDao.plan(aid, "LINE_PERFORMANCE")).id).size)
            assertTrue(builds.evidence(aid).single { it.type.storageValue == "ATTRIBUTE" && it.objectText == "说话者" }.excerpt.startsWith("张三说"))
            assertEquals(2, requests.get())
            assertNull(serverError.get())
        } finally {
            // 部分 x86 仿真/JDK 组合下 close() 会因唤醒 accept 线程失败抛 IOException；
            // 断言已在 try 内完成，teardown 不应制造假红。
            runCatching { server.close() }
            db.close()
            thread.join(1_000)
        }
    }

    @Test fun `same response converges into one identity and default voice across persisted recovery`() = runBlocking {
        val first = chapter(0, "张三说：“在这里。”")
        val second = chapter(1, "青衣客就是张三。青衣客说：“跟我来。”")
        val response = batchResponse(
            entry(1, "张三", "1" to "B1"), entry(2, "青衣客", "1" to "B1").put("evidence", JSONArray()
                .put(proof(2, "张三", "青衣客就是张三"))),
        )
        fixture(listOf(response, response, response)) { f ->
            for (path in 0..2) {
                val bookKey = "route-$path"
                val stop = IllegalStateException("模拟批次中断")
                val run = runCatching {
                    f.runner().run(bookKey, "src", listOf(first, second), "response-$path", onChapterReady = { ch, ready ->
                        if (path == 1 && ch == 0 && !ready) {
                            val current = f.runner().convergeExisting(bookKey, "src", listOf(first), AiPriority.P0_CURRENT)
                            assertEquals(listOf(0), current.ready)
                        }
                        if (path == 2 && ch == 1 && !ready) throw stop
                    })
                }
                if (path == 2) {
                    assertEquals(stop.message, run.exceptionOrNull()?.message)
                    for ((input, index) in listOf(first to 0, second to 1)) {
                        assertEquals(RaChapterState.EXTRACTED, f.builds.getBuild(bookKey, "src", index)?.state)
                        val recovered = f.runner().convergeExisting(bookKey, "src", listOf(input))
                        assertEquals(listOf(index), recovered.ready)
                    }
                } else assertEquals(listOf(0, 1), run.getOrThrow().ready)
                val identity = f.characters.charactersRaw(bookKey).single()
                val profile = f.characters.voiceProfiles(bookKey).single()
                assertEquals(RaVoiceProfileKind.DEFAULT, profile.kind)
                assertEquals(identity.id, profile.characterId)
                assertTrue(f.characters.aliasesOf(identity.id).any { it.surface == "青衣客" })
                val scenes = (0..1).map { index ->
                    f.builds.segmentsOfChapter(bookKey, "src", index).single { it.seq == 1 }
                }
                assertEquals(listOf(identity.id, identity.id), scenes.map { it.characterId })
                f.characters.saveVoiceProfile(profile.copy(voiceTag = "single-default"))
                assertEquals(listOf("single-default", "single-default"),
                    BuildSpeechPlanUseCase(f.characters, voices)(bookKey, scenes).map { it.voice?.displayName })
            }
            assertEquals(3, f.requests.get())
        }
    }

    @Test fun `conflicting same response key respects each chapter evidence in all convergence orders`() = runBlocking {
        val first = chapter(0, "张三说：“到了。”")
        val second = chapter(1, "蒙面客正是李四。蒙面客说：“请进。”")
        val evidence = JSONObject().put("type", "ALIAS_EQUAL").put("subject", "B1").put("object", "李四")
            .put("ch", 2).put("p", 1).put("quote", "蒙面客正是李四")
        val response = batchResponse(entry(1, "张三", "1" to "B1"),
            entry(2, "蒙面客", "1" to "B1").put("evidence", JSONArray().put(evidence)))
        fixture(List(4) { response }) { f ->
            for (path in 0..3) {
                val book = "conflict-$path"
                suspend fun character(name: String, voice: String) = f.characters.ensureCharacter(
                    book, name, "核心", "男", "男青年", 0, emptyList(), "ACTIVE", "user", "default",
                ).also { f.characters.setDefaultVoice(it.id, voice, voice) }
                val a = character("张三", "张三的声线")
                val b = character("李四", "李四的声线")
                f.characters.saveCannotLink(book, a.id, b.id, "user")
                val cannot = f.characters.linksOfBook(book).single()
                val stop = IllegalStateException("模拟断流后重启")
                val outcome = runCatching {
                    f.runner().run(book, "src", listOf(first, second), "conflict", onChapterReady = { ch, ready ->
                        if (path == 1 && ch == 0 && !ready) {
                            assertEquals(listOf(0), f.runner().convergeExisting(book, "src", listOf(first), AiPriority.P0_CURRENT).ready)
                        }
                        if (path >= 2 && ch == 1 && !ready) throw stop
                    })
                }
                if (path >= 2) {
                    // 协程恢复堆栈时可能复制异常实例。
                    val interruption = outcome.exceptionOrNull()
                    assertEquals(stop.javaClass, interruption?.javaClass)
                    assertEquals(stop.message, interruption?.message)
                    val order = if (path == 2) listOf(first, second) else listOf(second, first)
                    for (input in order) {
                        assertEquals(RaChapterState.EXTRACTED, f.builds.getBuild(book, "src", input.chapterIndex)?.state)
                        assertEquals(listOf(input.chapterIndex), f.runner().convergeExisting(book, "src", listOf(input)).ready)
                    }
                } else {
                    assertEquals(listOf(0, 1), outcome.getOrThrow().ready)
                }
                val dialogue = (0..1).map { ch -> f.builds.segmentsOfChapter(book, "src", ch).single { it.seq == 1 } }
                assertEquals(listOf(a.id, b.id), dialogue.map { it.characterId })
                assertEquals(listOf("张三的声线", "李四的声线"),
                    BuildSpeechPlanUseCase(f.characters, voices)(book, dialogue).map { it.voice?.displayName })
                assertEquals(setOf("张三"), f.characters.aliasesOf(a.id).map { it.surface }.toSet())
                assertEquals(setOf("李四", "蒙面客"), f.characters.aliasesOf(b.id).map { it.surface }.toSet())
                assertEquals(listOf(cannot), f.characters.linksOfBook(book))
                assertEquals(2, f.characters.voiceProfiles(book).size)
                val storedEvidence = f.builds.evidence(f.builds.getBuild(book, "src", 1)!!.analysisId!!)
                    .single { it.type.storageValue == "ALIAS_EQUAL" }
                assertTrue(storedEvidence.verified)
                assertEquals("蒙面客正是李四。", storedEvidence.excerpt) // v1.1：摘录取整片原文，含句末标点
                println("R3-2 path=$path: 张三/李四, distinct playback voices, aliases and user CANNOT verified")
            }
            assertEquals(4, f.requests.get())
        }
    }

    @Test fun `late evidence revises only automatic batch bindings without republishing chapters`() = runBlocking {
        val texts = listOf(
            chapter(0, "张三说：“我先走了。”"),
            chapter(1, "蒙面客是守门人。蒙面客说：“请进。”", "蒙面客说：“等一下。”", "蒙面客说：“别着急。”"),
            chapter(2, "陆七就是蒙面客，但陆七绝不是张三。陆七说：“坐吧。”"),
        )
        fun proof(ch: Int, type: String, other: String, quote: String) = JSONObject()
            .put("type", type).put("subject", "B1").put("object", other).put("ch", ch).put("p", 1).put("quote", quote)
        val response = batchResponse(
            entry(1, "张三", "1" to "B1"),
            entry(2, "蒙面客", "1" to "B1", "2" to "B1", "3" to "B1").put("evidence", JSONArray()
                .put(proof(2, "ATTRIBUTE", "守门人", "蒙面客是守门人"))),
            entry(3, "陆七", "1" to "B1").put("evidence", JSONArray()
                .put(proof(3, "ALIAS_EQUAL", "蒙面客", "陆七就是蒙面客"))
                .put(proof(3, "CONTRADICTION", "张三", "陆七绝不是张三"))),
        )
        fixture(List(2) { response }) { f ->
            for (order in listOf(listOf(0, 1), listOf(1, 0))) {
                val book = "late-proof-$order"
                val runner = f.runner()
                val foreground = ArrayList<Int>()
                val background = ArrayList<Int>()
                val earlyBuilds = ArrayList<io.legado.app.domain.model.readaloud.v4.RaChapterBuild>()
                val seedChapter = order.first()
                var seedId = ""
                val outcome = runner.run(book, "src", texts, "late-proof", onChapterReady = { chapter, ready ->
                    if (ready) background.add(chapter)
                    if (ready || chapter != 1) return@run
                    for (index in order) {
                        assertNull(f.builds.getBuild(book, "src", 2))
                        assertEquals(listOf(index), runner.convergeExisting(book, "src", listOf(texts[index]), AiPriority.P0_CURRENT,
                            onChapterReady = { c, done -> if (done) foreground.add(c) }).ready)
                    }
                    earlyBuilds.addAll(f.builds.builds(book, "src"))
                    seedId = requireNotNull(f.line(book, seedChapter).characterId)
                    val other = f.builds.localSpeakers(requireNotNull(earlyBuilds[order.last()].analysisId)).single()
                    assertNotEquals("跨章同号不能自动挂接", seedId, other.characterId)
                    assertEquals(RaResolution.RESOLVED, other.resolution)
                    f.characters.setDefaultVoice(seedId, "locked-voice", "locked-entry")
                    f.characters.setVoiceProfileLocked(f.characters.voiceProfilesOf(seedId).single().id, true)
                    f.characters.attachAliases(book, seedId, listOf("手动别名"), seedChapter, "user")
                    if (seedChapter == 0) {
                        val lines = f.builds.segmentsOfChapter(book, "src", 1).filter { it.seq > 0 }
                        for ((position, narrator) in listOf(1 to false, 2 to true)) {
                            val line = lines[position]
                            f.builds.saveOverride(book, 1, line.paragraphIndex, MD5Utils.md5Encode16(line.text),
                                seedId.takeUnless { narrator }, narrator)
                        }
                    }
                })
                assertEquals(listOf(0, 1, 2), outcome.ready)
                assertEquals(order, foreground)
                assertEquals(listOf(2), background)
                val builds = f.builds.builds(book, "src")
                assertEquals(earlyBuilds, builds.take(2))
                val ids = builds.map { build -> f.builds.localSpeakers(requireNotNull(build.analysisId)).single().characterId }
                assertNotEquals(ids[0], ids[1])
                assertEquals(ids[1], ids[2])
                assertEquals(seedId, ids[seedChapter])
                val actors = f.characters.charactersRaw(book)
                assertEquals(ids.toSet(), actors.map { it.id }.toSet())
                val correctedActor = requireNotNull(ids[1])
                assertFalse(f.characters.aliasesOf(requireNotNull(ids[0])).any { it.surface == "蒙面客" })
                assertEquals(setOf("蒙面客", "陆七"), f.characters.aliasesOf(correctedActor)
                    .map { it.surface }.filterNot { it == "手动别名" }.toSet())
                assertEquals("user", f.characters.aliasesOf(seedId).single { it.surface == "手动别名" }.source)
                assertFalse(f.characters.attributesOf(requireNotNull(ids[0])).any { it.value == "守门人" })
                assertEquals(1, f.characters.attributesOf(correctedActor).count { it.value == "守门人" })
                val locked = f.characters.voiceProfilesOf(seedId).single()
                assertEquals("locked-voice", locked.voiceTag)
                assertTrue(locked.locked)
                val newId = requireNotNull((ids.toSet() - seedId).single())
                f.characters.setDefaultVoice(newId, "revised-voice", "revised-entry")
                val playback = texts.map { input ->
                    val lines = f.builds.segmentsOfChapter(book, "src", input.chapterIndex)
                    BuildSpeechPlanUseCase(f.characters, voices)(book, lines)
                }
                assertEquals(ids, playback.map { it.single { cue -> cue.segment.seq == 1 }.segment.characterId })
                val selectedVoices = playback.map { it.single { cue -> cue.segment.seq == 1 }.voice?.id }
                assertNotEquals(selectedVoices[0], selectedVoices[1])
                assertEquals(selectedVoices[1], selectedVoices[2])
                if (seedChapter == 0) {
                    assertEquals(2, f.builds.overrides(book, 1).size)
                    val assigned = playback[1].single { it.segment.text.contains("等一下") }
                    assertEquals(seedId, assigned.segment.characterId)
                    assertEquals("locked-voice", assigned.voice?.id)
                    val narrator = playback[1].single { it.segment.text.contains("别着急") }
                    assertEquals(SpeechRoleType.Narrator, narrator.segment.roleType)
                    assertNull(narrator.segment.characterId)
                }
            }
        }
    }

    @Test fun `verified alias confirms even a published weak binding and is usable by the next chapter`() = runBlocking {
        val texts = listOf(
            chapter(0, "张三说：“先走吧。”"),
            chapter(1, "蒙面客说：“请进。”"),
            chapter(2, "张三就是蒙面客。张三说：“坐吧。”"),
            chapter(3, "青衫客说：“你好。”"),
            chapter(4, "蒙面客说：“又见面了。”"),
        )
        val proof = JSONObject().put("type", "ALIAS_EQUAL").put("subject", "B1")
            .put("object", "蒙面客").put("ch", 3).put("p", 1).put("quote", "张三就是蒙面客")
        val response = batchResponse(entry(1, "张三", "1" to "B1"), entry(2, "蒙面客", "1" to "B1"),
            entry(3, "张三", "1" to "B1").put("evidence", JSONArray().put(proof)), entry(4, "青衫客", "1" to "B1"))
        val following = """{"seqmap":{"1":"L1"},"speakers":[{"key":"L1","name":"蒙面客","roletype":"核心"}]}"""
        fixture(listOf(response, following, response, following)) { f ->
            for (early in listOf(false, true)) {
                val book = "confirmed-$early"
                val runner = f.runner()
                val ready = runner.run(book, "src", texts.take(4), "confirmation", onChapterReady = { index, published ->
                    if (early && index == 1 && !published) {
                        for (i in 0..1) assertEquals(listOf(i), runner.convergeExisting(book, "src", listOf(texts[i])).ready)
                        val second = requireNotNull(f.builds.getBuild(book, "src", 1)?.analysisId)
                        assertEquals(RaResolution.RESOLVED, f.builds.localSpeakers(second).single().resolution)
                        assertNotEquals(f.line(book, 0).characterId, f.line(book, 1).characterId)
                    }
                })
                assertEquals((0..3).toList(), ready.ready)
                val actor = requireNotNull(f.line(book, 0).characterId)
                f.characters.setDefaultVoice(actor, "original-voice", "test")
                val aliases = f.characters.aliasesOf(actor).associate { it.surface to it.source }
                assertEquals(RaCharacterAlias.BATCH_PROOF_SOURCE, aliases["蒙面客"])
                assertNull("仅相同题号没有同人证据", aliases["青衫客"])
                val second = requireNotNull(f.builds.getBuild(book, "src", 1)?.analysisId)
                assertEquals(RaResolution.RESOLVED, f.builds.localSpeakers(second).single().resolution)
                assertNotNull(f.pipeline.run("fixture", book, book, "src", 4, texts[4].paragraphs, "", ""))
                val lines = (0..4).map { f.builds.segmentsOfChapter(book, "src", it).single { segment -> segment.seq == 1 } }
                assertEquals(listOf(0, 1, 2, 4), lines.indices.filter { lines[it].characterId == actor })
                assertEquals(listOf("original-voice", "original-voice", "original-voice", "d", "original-voice"),
                    BuildSpeechPlanUseCase(f.characters, voices)(book, lines).map { it.voice?.id })
            }
            assertEquals(4, f.requests.get())
        }
    }

    @Test fun `alias object needs no second speaker or duplicate alias field`() = runBlocking {
        val texts = listOf(chapter(0, "张三说：“出发。”"),
            chapter(1, "张三就是蒙面客。张三说：“正是我。”"), chapter(2, "蒙面客说：“再会。”"))
        val reveal = proof(2, "蒙面客", "张三就是蒙面客")
        for (duplicate in listOf(false, true)) {
            val row = entry(2, "张三", "1" to "B1").put("evidence", JSONArray().put(reveal))
            if (duplicate) row.getJSONObject("localSpeakers").getJSONObject("B1").getJSONArray("aliases").put("蒙面客")
            fixture(listOf(batchResponse(entry(1, "张三", "1" to "B1"), row), single("蒙面客"))) { f ->
                val book = "first-text-alias-$duplicate"
                assertEquals(listOf(0, 1), f.runner().run(book, "src", texts.take(2), "reveal").ready)
                val actor = f.characters.charactersRaw(book).single().id
                assertEquals(RaCharacterAlias.BATCH_PROOF_SOURCE, f.characters.aliasesOf(actor).single { it.surface == "蒙面客" }.source)
                f.characters.setDefaultVoice(actor, "original", "fixture")
                assertNotNull(f.pipeline.run("fixture", book, book, "src", 2, texts[2].paragraphs, "", ""))
                val lines = texts.indices.map { f.line(book, it) }
                assertEquals(List(3) { actor }, lines.map { it.characterId })
                assertEquals(List(3) { "original" }, BuildSpeechPlanUseCase(f.characters, voices)(book, lines).map { it.voice?.id })
                assertEquals(2, f.requests.get())
            }
        }
    }

    @Test fun `a duplicate optional alias cannot bypass ambiguity denial or the generic name filter`() = runBlocking {
        val source = chapter(0, "张三就是蒙面客。张三绝不是蒙面客。张三又称师兄。张三说：“走吧。”")
        val ambiguous = proof(1, "蒙面客", "张三就是蒙面客")
        val denied = JSONObject().put("type", "CONTRADICTION").put("subject", "B1").put("object", "蒙面客")
            .put("ch", 1).put("p", 1).put("quote", "张三绝不是蒙面客")
        val generic = proof(1, "师兄", "张三又称师兄")
        val responses = listOf(
            batchResponse(entry(1, "张三", "1" to "B1").put("evidence", JSONArray().put(ambiguous))),
            batchResponse(entry(1, "张三", "1" to "B1").put("evidence", JSONArray().put(ambiguous).put(denied).put(generic)).also {
                it.getJSONObject("localSpeakers").getJSONObject("B1").put("aliases", JSONArray(listOf("蒙面客", "师兄")))
            }),
        )
        fixture(responses) { f ->
            val ambiguousBook = "ambiguous-text-object"
            for (name in listOf("李四", "王五")) {
                f.characters.ensureCharacter(ambiguousBook, name, "核心", "男", "男青年", 0, listOf("蒙面客"),
                    "ACTIVE", "user", "default")
            }
            for (book in listOf(ambiguousBook, "denied-text-object")) {
                assertEquals(listOf(0), f.runner().run(book, "src", listOf(source), "guarded").ready)
                val actor = requireNotNull(f.line(book, 0).characterId)
                assertEquals(setOf("张三"), f.characters.aliasesOf(actor).map { it.surface }.toSet())
            }
            assertEquals(2, f.requests.get())
        }
    }

    @Test fun `remaining independent text proof keeps the binding when either proof chapter is deleted`() = runBlocking {
        val texts = listOf(chapter(0, "张三说：“出发。”"), chapter(1, "蒙面客说：“你好。”"),
            chapter(2, "张三就是蒙面客。张三说：“没错。”"),
            chapter(3, "众人记得张三就是蒙面客。张三说：“回来吧。”"), chapter(4, "蒙面客说：“再会。”"))
        val quote = "张三就是蒙面客"
        val response = batchResponse(entry(1, "张三", "1" to "B1"), entry(2, "蒙面客", "1" to "B1"),
            entry(3, "张三", "1" to "B1").put("evidence", JSONArray().put(proof(3, "蒙面客", quote))),
            entry(4, "张三", "1" to "B1").put("evidence", JSONArray().put(proof(4, "蒙面客", quote))))
        fixture(listOf(response, single("蒙面客"), response, single("蒙面客"))) { f ->
            for (deleted in listOf(2, 3)) {
                val book = "alternative-proof-$deleted"
                assertEquals((0..3).toList(), f.runner().run(book, "src", texts.take(4), "reveal").ready)
                val actor = requireNotNull(f.line(book, 0).characterId)
                f.characters.setDefaultVoice(actor, "original", "fixture")
                f.builds.deleteChapters(book, "src", listOf(deleted))
                val second = requireNotNull(f.builds.getBuild(book, "src", 1)?.analysisId)
                assertEquals(RaResolution.RESOLVED, f.builds.localSpeakers(second).single().resolution)
                assertEquals(RaCharacterAlias.BATCH_PROOF_SOURCE, f.characters.aliasesOf(actor).single { it.surface == "蒙面客" }.source)
                assertNotNull(f.pipeline.run("fixture", book, book, "src", 4, texts[4].paragraphs, "", ""))
                val lines = listOf(f.line(book, 1), f.line(book, 4))
                assertEquals(listOf(actor, actor), lines.map { it.characterId })
                assertEquals(listOf("original", "original"), BuildSpeechPlanUseCase(f.characters, voices)(book, lines).map { it.voice?.id })
            }
            assertEquals(4, f.requests.get())
        }
    }

    @Test fun `losing a necessary link in a real batch proof revokes its alias`() = runBlocking {
        val texts = listOf(chapter(0, "张三说：“出发。”"), chapter(1, "蒙面客说：“你好。”"),
            chapter(2, "张三就是白衣客。张三说：“没错。”"),
            chapter(3, "白衣客就是蒙面客。白衣客说：“回来吧。”"), chapter(4, "蒙面客说：“再会。”"))
        val response = batchResponse(entry(1, "张三", "1" to "B1"), entry(2, "蒙面客", "1" to "B1"),
            entry(3, "张三", "1" to "B1").put("evidence", JSONArray().put(proof(3, "白衣客", "张三就是白衣客"))),
            entry(4, "白衣客", "1" to "B1").put("evidence", JSONArray().put(proof(4, "蒙面客", "白衣客就是蒙面客"))))
        fixture(listOf(response, single("蒙面客"))) { f ->
            val book = "deleted-chain-link"
            assertEquals((0..3).toList(), f.runner().run(book, "src", texts.take(4), "chain").ready)
            val actor = requireNotNull(f.line(book, 0).characterId)
            val speaker = f.builds.localSpeakers(requireNotNull(f.builds.getBuild(book, "src", 1)?.analysisId)).single()
            assertEquals(RaResolution.RESOLVED, speaker.resolution)
            assertEquals(listOf(2), f.characters.decisionsForCharacter(actor).filter { it.localSpeakerId == speaker.id }
                .map { it.evidenceIds.size })
            f.builds.deleteChapters(book, "src", listOf(2))
            val after = f.builds.localSpeakers(speaker.analysisId).single()
            assertEquals(actor, after.characterId)
            assertEquals(RaResolution.BATCH_LINKED, after.resolution)
            assertEquals(RaCharacterAlias.BATCH_LINK_SOURCE, f.characters.aliasesOf(actor).single { it.surface == "蒙面客" }.source)
            assertNotNull(f.pipeline.run("fixture", book, book, "src", 4, texts[4].paragraphs, "", ""))
            assertNotEquals(actor, f.line(book, 4).characterId)
            assertEquals(2, f.requests.get())
        }
    }

    @Test fun `deleting proof and binding owners does not let later occurrences prove an alias`() = runBlocking {
        val texts = listOf(chapter(0, "张三说：“出发。”"), chapter(1, "蒙面客说：“你好。”"),
            chapter(2, "张三就是蒙面客。张三说：“没错。”"), chapter(3, "蒙面客说：“后来。”"),
            chapter(4, "蒙面客说：“再会。”"))
        val response = batchResponse(entry(1, "张三", "1" to "B1"), entry(2, "蒙面客", "1" to "B1"),
            entry(3, "张三", "1" to "B1").put("evidence", JSONArray().put(proof(3, "蒙面客", "张三就是蒙面客"))))
        fixture(listOf(response, single("蒙面客"), single("蒙面客"), response, single("蒙面客"), single("蒙面客"))) { f ->
            for (manual in listOf(false, true)) {
                val book = "deleted-owner-$manual"
                assertEquals((0..2).toList(), f.runner().run(book, "src", texts.take(3), "reveal").ready)
                val actor = requireNotNull(f.line(book, 0).characterId)
                assertNotNull(f.pipeline.run("fixture", book, book, "src", 3, texts[3].paragraphs, "", ""))
                val existing = f.line(book, 3)
                assertEquals(actor, existing.characterId)
                if (manual) f.characters.attachAliases(book, actor, listOf("蒙面客"), 2, "user")
                f.builds.deleteChapters(book, "src", listOf(1, 2))
                assertEquals(existing, f.line(book, 3))
                assertEquals(if (manual) "user" else RaCharacterAlias.BATCH_LINK_SOURCE,
                    f.characters.aliasesOf(actor).single { it.surface == "蒙面客" }.source)
                assertTrue(f.characters.decisionsForCharacter(actor).isEmpty())
                assertNotNull(f.pipeline.run("fixture", book, book, "src", 4, texts[4].paragraphs, "", ""))
                assertEquals(manual, actor == f.line(book, 4).characterId)
            }
            assertEquals(6, f.requests.get())
        }
    }

    @Test fun `sequential evidence can extend a confirmed alias and loses it when disconnected`() = runBlocking {
        val book = "sequential-evidence"
        val names = listOf("张三", "张三", "青衣客", "蒙面客", "蒙面客")
        val first = "张三就是青衣客"
        val second = "青衣客就是蒙面客"
        val lines = listOf("张三说：“出发。”", "$first。张三说：“是我。”", "$second。青衣客说：“你好。”",
            "蒙面客说：“再会。”", "蒙面客说：“回来了。”")
        fun revealed(ch: Int, name: String, alias: String, quote: String) = JSONObject(single(name))
            .put("evidence", JSONArray().put(proof(ch, alias, quote).put("subject", "L1"))).toString()
        val replies = listOf(single(names[0]), revealed(2, names[1], names[2], first),
            revealed(3, names[2], names[3], second), single(names[3]), single(names[4]))
        fixture(replies) { f ->
            suspend fun analyze(i: Int) = requireNotNull(f.pipeline.run("fixture", book, book, "src", i,
                chapter(i, lines[i]).paragraphs, "", ""))
            for (i in 0..3) analyze(i)
            val actor = requireNotNull(f.line(book, 0).characterId)
            f.characters.setDefaultVoice(actor, "original", "fixture")
            val linesBeforeDelete = (0..3).map { f.line(book, it) }
            assertEquals(List(4) { actor }, linesBeforeDelete.map { it.characterId })
            assertEquals(List(4) { "original" }, BuildSpeechPlanUseCase(f.characters, voices)(book, linesBeforeDelete).map { it.voice?.id })
            f.builds.deleteChapters(book, "src", listOf(1))
            assertEquals(listOf(second + "。"), f.builds.evidence(linesBeforeDelete[2].analysisId).filter { it.type.storageValue == "ALIAS_EQUAL" }.map { it.excerpt })
            assertEquals(actor, f.line(book, 3).characterId)
            val aliases = f.characters.aliasesOf(actor).associate { it.surface to it.source }
            assertEquals(RaCharacterAlias.BATCH_LINK_SOURCE, aliases[names[2]])
            assertEquals(RaCharacterAlias.BATCH_LINK_SOURCE, aliases[names[3]])
            analyze(4)
            assertNotEquals(actor, f.line(book, 4).characterId)
        }
    }

    @Test fun `each branch of a diamond can be removed but losing both revokes the binding`() = runBlocking {
        val names = listOf("张三", "蒙面客", "张三", "白衣客", "张三", "青衣客", "蒙面客", "蒙面客")
        val aliases = mapOf(2 to "白衣客", 3 to "蒙面客", 4 to "青衣客", 5 to "蒙面客")
        val quotes = aliases.mapValues { (i, name) -> "${names[i]}就是$name" }
        val texts = names.mapIndexed { i, name ->
            chapter(i, quotes[i]?.let { "$it。" }.orEmpty() + "${name}说：“第${i + 1}次见面。”")
        }
        val response = batchResponse(*(0..5).map { i -> entry(i + 1, names[i], "1" to "B1").apply {
            aliases[i]?.let { put("evidence", JSONArray().put(proof(i + 1, it, quotes.getValue(i)))) }
        } }.toTypedArray())
        fixture(List(2) { listOf(response, single(names[6]), single(names[7])) }.flatten()) { f ->
            for ((first, second) in listOf(3 to 5, 5 to 3)) {
                val book = "diamond-$first"
                assertEquals((0..5).toList(), f.runner().run(book, "src", texts.take(6), "diamond").ready)
                val original = f.line(book, 1)
                val id = requireNotNull(original.characterId)
                f.characters.setDefaultVoice(id, "original", "fixture")
                f.builds.deleteChapters(book, "src", listOf(first))
                assertEquals(RaResolution.RESOLVED, f.builds.localSpeakers(original.analysisId).single().resolution)
                assertNotNull(f.pipeline.run("fixture", book, book, "src", 6, texts[6].paragraphs, "", ""))
                val lines = listOf(original, f.line(book, 6))
                assertEquals(listOf(id, id), lines.map { it.characterId })
                assertEquals(listOf("original", "original"), BuildSpeechPlanUseCase(f.characters, voices)(book, lines).map { it.voice?.id })
                f.builds.deleteChapters(book, "src", listOf(second))
                assertEquals(RaResolution.BATCH_LINKED, f.builds.localSpeakers(original.analysisId).single().resolution)
                assertEquals(RaCharacterAlias.BATCH_LINK_SOURCE, f.characters.aliasesOf(id).single { it.surface == names[1] }.source)
                assertEquals(original, f.line(book, 1))
                assertEquals(id, f.line(book, 6).characterId)
                assertNotNull(f.pipeline.run("fixture", book, book, "src", 7, texts[7].paragraphs, "", ""))
                assertNotEquals(id, f.line(book, 7).characterId)
            }
        }
    }

    @Test fun `verified alias chain preserves one voice across responses, separate batches and recovery`() = runBlocking {
        val reveal = chapter(1, "张三就是青衣客。", "青衣客说：“过来。”")
        val disguise = chapter(3, "青衣客就是蒙面客。", "青衣客说：“先走。”", "蒙面客说：“等我。”")
        val follow = chapter(5, "蒙面客说：“我回来了。”")
        // Nonconsecutive chapters give each card its own HTTP response and its own B1 namespace.
        val texts = listOf(reveal, disguise, follow)
        val indices = texts.map { it.chapterIndex }
        fun answer(name: String, paragraph: Int) = JSONObject().put("name", name).put("ref", "B1")
            .put("basis", "direct").put("at", "p$paragraph").put("quote", "${name}说")
        fun equality(other: String, quote: String) = JSONObject().put("type", "ALIAS_EQUAL").put("subject", "B1")
            .put("object", other).put("at", "p1").put("detail", "就是").put("quote", quote)
        fun sheet(ch: Int, name: String, aliases: List<String>, answers: List<JSONObject>, evidence: List<JSONObject>) =
            JSONObject().put("c$ch", JSONObject().put("people", JSONArray().put(JSONObject()
                .put("key", "B1").put("name", name).put("aliases", JSONArray(aliases)).put("roleType", "核心")
                .put("gender", "未知").put("age", "未知").put("genderSource", "default").put("ageSource", "default")))
                .put("mentions", JSONArray()).put("answers", JSONObject().apply {
                    answers.forEachIndexed { i, row -> put("s${i + 1}", row) }
                }).put("evidence", JSONArray(evidence))).toString()
        val replies = listOf(
            sheet(2, "青衣客", listOf("张三"), listOf(answer("青衣客", 2)), listOf(equality("张三", "张三就是青衣客"))),
            sheet(4, "青衣客", listOf("蒙面客"), listOf(answer("青衣客", 2), answer("蒙面客", 3)),
                listOf(equality("蒙面客", "青衣客就是蒙面客"))),
            sheet(6, "蒙面客", emptyList(), listOf(answer("蒙面客", 1)), emptyList()),
        )
        fixture(List(3) { replies }.flatten()) { f ->
            // New in-memory book for each path, with the same existing voice binding.
            for (path in listOf("together", "separate", "recovered")) {
                val book = "strict-alias-$path"
                val actor = f.characters.ensureCharacter(book, "张三", "核心", "男", "男青年", 0,
                    emptyList(), "ACTIVE", "user", "default")
                f.characters.setDefaultVoice(actor.id, "original", "user")
                val runner = f.runner()
                val firstRequest = f.captured.size
                val ready = when (path) {
                    "separate" -> texts.flatMap { runner.run(book, "src", listOf(it), "split-${it.chapterIndex}").ready }
                    "recovered" -> {
                        val interrupted = runCatching {
                            runner.run(book, "src", texts, "interrupted", onChapterReady = { ch, identityReady ->
                                if (ch == indices.last() && !identityReady) error("模拟末章提取后停播")
                            })
                        }
                        assertEquals("模拟末章提取后停播", interrupted.exceptionOrNull()?.message)
                        val before = indices.map { f.builds.getBuild(book, "src", it) }
                        assertTrue(before.all { it?.state == RaChapterState.EXTRACTED })
                        val calls = f.captured.size
                        f.runner().convergeExisting(book, "src", texts.reversed()).ready.also {
                            assertEquals(calls, f.captured.size)
                            assertEquals(before.map { it?.analysisId }, indices.map { ch -> f.builds.getBuild(book, "src", ch)?.analysisId })
                        }
                    }
                    else -> runner.run(book, "src", texts, "together").ready
                }
                assertEquals(path, indices, ready)
                val expectedObservationChapters = when (path) {
                    "separate" -> listOf(listOf(2), listOf(4), listOf(6))
                    else -> listOf(listOf(2, 4, 6), listOf(4, 6), listOf(6))
                }
                assertEquals(path, expectedObservationChapters, f.captured.drop(firstRequest)
                    .filter(AnswerCardHttpFixture::isPlainObservation).map(AnswerCardHttpFixture::chapters))
                val segments = indices.flatMap { ch -> f.builds.segmentsOfChapter(book, "src", ch).filter { it.seq > 0 } }
                assertEquals(4, segments.size)
                assertEquals(path, List(4) { actor.id }, segments.map { it.characterId })
                assertEquals(path, List(4) { "original" }, BuildSpeechPlanUseCase(f.characters, voices)(book, segments).map { it.voice?.id })
                assertEquals(setOf("青衣客", "蒙面客"), f.characters.aliasesOf(actor.id)
                    .filter { it.source == RaCharacterAlias.BATCH_PROOF_SOURCE }.map { it.surface }.toSet())
            }
        }
    }

    @Test fun `same batch alias from an earlier chapter links another chapters independent B key`() = runBlocking {
        val second = chapter(1, "张三说：“是我。”", "原来张三就是青衣客。")
        val third = chapter(2, "李四说：“谁？”", "青衣客说：“别慌。”")
        fun person(key: String, name: String, aliases: List<String> = emptyList()) = JSONObject()
            .put("key", key).put("name", name).put("aliases", JSONArray(aliases)).put("roleType", "核心")
            .put("gender", "未知").put("age", "未知").put("genderSource", "default").put("ageSource", "default")
        fun answer(ref: String, name: String, at: String, quote: String) = JSONObject()
            .put("ref", ref).put("name", name).put("basis", "direct").put("at", at).put("quote", quote)
        fun card(ch: Int, people: List<JSONObject>, answers: List<JSONObject>, evidence: List<JSONObject>) =
            JSONObject().put("c$ch", JSONObject().put("people", JSONArray(people)).put("mentions", JSONArray())
                .put("evidence", JSONArray(evidence))
                .put("answers", JSONObject(answers.mapIndexed { i, row -> "s${i + 1}" to row }.toMap())))
        val reply = card(
            2, listOf(person("B1", "张三", listOf("青衣客"))),
            listOf(answer("B1", "张三", "p1", "张三说")),
            listOf(JSONObject().put("type", "ALIAS_EQUAL").put("subject", "B1").put("object", "青衣客")
                .put("detail", "就是").put("at", "p2").put("quote", "原来张三就是青衣客")),
        ).put("c3", JSONObject().put("people", JSONArray(listOf(person("B1", "李四"), person("B2", "青衣客"))))
            .put("mentions", JSONArray()).put("evidence", JSONArray())
            .put("answers", JSONObject().put("s1", answer("B1", "李四", "p1", "李四说"))
                .put("s2", answer("B2", "青衣客", "p2", "青衣客说")))).toString()

        fixture(listOf(reply)) { f ->
            val zhang = f.characters.ensureCharacter("batch-alias", "张三", "核心", "男", "男青年", 0,
                emptyList(), "ACTIVE", "user", "default")
            f.characters.setDefaultVoice(zhang.id, "zhang", "user")
            f.characters.ensureCharacter("batch-alias", "李四", "核心", "男", "男青年", 0,
                emptyList(), "ACTIVE", "user", "default").also { f.characters.setDefaultVoice(it.id, "li", "user") }
            val outcome = f.runner().run("batch-alias", "src", listOf(second, third), "batch-r4-alias")
            assertEquals(listOf(1, 2), outcome.ready)
            val segments = f.builds.segmentsOfChapter("batch-alias", "src", 2).filter { it.seq > 0 }
            assertEquals("c3 青衣客 must keep 张三 characterId", zhang.id, segments[1].characterId)
            val plan = BuildSpeechPlanUseCase(f.characters, voices)("batch-alias", segments)
            assertEquals("zhang", plan[1].voice?.id)
        }
    }

    @Test fun `same batch multi hop alias chain keeps the seed character`() = runBlocking {
        val second = chapter(1, "张三说：“是我。”", "原来张三就是青衣客。")
        val third = chapter(2, "蒙面客说：“跟我来。”", "蒙面客就是青衣客。")
        val reply = aliasCard(
            2,
            listOf(cardPerson("B1", "张三", listOf("青衣客"))),
            listOf(cardAnswer("B1", "张三", 1, "张三说")),
            listOf(aliasProof("B1", "青衣客", 2, "原来张三就是青衣客")),
        ).put("c3", JSONObject()
            .put("people", JSONArray(listOf(cardPerson("B1", "蒙面客", listOf("青衣客")))))
            .put("mentions", JSONArray())
            .put("evidence", JSONArray(listOf(aliasProof("B1", "青衣客", 2, "蒙面客就是青衣客"))))
            .put("answers", JSONObject().put("s1", cardAnswer("B1", "蒙面客", 1, "蒙面客说")))).toString()

        fixture(listOf(reply)) { f ->
            val zhang = f.characters.ensureCharacter("batch-multi-hop", "张三", "核心", "男", "男青年", 0,
                emptyList(), "ACTIVE", "user", "default")
            f.characters.setDefaultVoice(zhang.id, "zhang", "user")
            val outcome = f.runner().run("batch-multi-hop", "src", listOf(second, third), "batch-r5-multihop")
            assertEquals(listOf(1, 2), outcome.ready)
            val segments = f.builds.segmentsOfChapter("batch-multi-hop", "src", 2).filter { it.seq > 0 }
            assertEquals("c3 蒙面客 must chain to 张三 via c2 青衣客 proof", zhang.id, segments.single().characterId)
            val plan = BuildSpeechPlanUseCase(f.characters, voices)("batch-multi-hop", segments)
            assertEquals("zhang", plan.single().voice?.id)
        }
    }

    @Test fun `deleting the only same batch alias proof revokes the hinted alias`() = runBlocking {
        val second = chapter(1, "张三说：“是我。”", "原来张三就是青衣客。")
        val third = chapter(2, "李四说：“谁？”", "青衣客说：“别慌。”")
        val fourth = chapter(3, "青衣客说：“另起一行。”")
        val reply = aliasCard(
            2,
            listOf(cardPerson("B1", "张三", listOf("青衣客"))),
            listOf(cardAnswer("B1", "张三", 1, "张三说")),
            listOf(aliasProof("B1", "青衣客", 2, "原来张三就是青衣客")),
        ).put("c3", JSONObject()
            .put("people", JSONArray(listOf(cardPerson("B1", "李四"), cardPerson("B2", "青衣客"))))
            .put("mentions", JSONArray()).put("evidence", JSONArray())
            .put("answers", JSONObject()
                .put("s1", cardAnswer("B1", "李四", 1, "李四说"))
                .put("s2", cardAnswer("B2", "青衣客", 2, "青衣客说")))).toString()
        val later = aliasCard(
            4,
            listOf(cardPerson("B1", "青衣客")),
            listOf(cardAnswer("B1", "青衣客", 1, "青衣客说")),
        ).toString()

        fixture(listOf(reply, later)) { f ->
            val zhang = f.characters.ensureCharacter("batch-revoke", "张三", "核心", "男", "男青年", 0,
                emptyList(), "ACTIVE", "user", "default")
            f.characters.setDefaultVoice(zhang.id, "zhang", "user")
            f.characters.ensureCharacter("batch-revoke", "李四", "核心", "男", "男青年", 0,
                emptyList(), "ACTIVE", "user", "default")
            val outcome = f.runner().run("batch-revoke", "src", listOf(second, third), "batch-r5-proof")
            assertEquals(listOf(1, 2), outcome.ready)
            assertTrue("同批证明链必须把青衣客提升为证明别名",
                f.characters.aliasesOf(zhang.id).any {
                    it.surface == "青衣客" && it.source == RaCharacterAlias.BATCH_PROOF_SOURCE
                })

            f.builds.deleteChapters("batch-revoke", "src", listOf(1), null, "")
            assertFalse("删唯一证明章后青衣客不得仍是强别名",
                f.characters.aliasesOf(zhang.id).any {
                    it.surface == "青衣客" && it.source != RaCharacterAlias.BATCH_LINK_SOURCE
                })

            val after = f.runner().run("batch-revoke", "src", listOf(fourth), "batch-r5-after")
            assertEquals(listOf(3), after.ready)
            val segment = f.builds.segmentsOfChapter("batch-revoke", "src", 3).single { it.seq == 1 }
            assertNotEquals("无证据章节不得再继承张三声线", zhang.id, segment.characterId)
        }
    }

    private fun cardPerson(key: String, name: String, aliases: List<String> = emptyList()) = JSONObject()
        .put("key", key).put("name", name).put("aliases", JSONArray(aliases)).put("roleType", "核心")
        .put("gender", "未知").put("age", "未知").put("genderSource", "default").put("ageSource", "default")

    private fun cardAnswer(ref: String, name: String, at: Int, quote: String) = JSONObject()
        .put("ref", ref).put("name", name).put("basis", "direct").put("at", "p$at").put("quote", quote)

    private fun aliasProof(subject: String, alias: String, at: Int, quote: String) = JSONObject()
        .put("type", "ALIAS_EQUAL").put("subject", subject).put("object", alias)
        .put("detail", "就是").put("at", "p$at").put("quote", quote)

    private fun aliasCard(
        chapter: Int,
        people: List<JSONObject>,
        answers: List<JSONObject>,
        evidence: List<JSONObject> = emptyList(),
    ) = JSONObject().put("c$chapter", JSONObject()
        .put("people", JSONArray(people)).put("mentions", JSONArray()).put("evidence", JSONArray(evidence))
        .put("answers", JSONObject(answers.mapIndexed { index, row -> "s${index + 1}" to row }.toMap())))

    private fun proof(ch: Int, alias: String, quote: String) = JSONObject().put("type", "ALIAS_EQUAL")
        .put("subject", "B1").put("object", alias).put("ch", ch).put("p", 1).put("quote", quote)

    private fun single(name: String) =
        """{"seqmap":{"1":"L1"},"speakers":[{"key":"L1","name":"$name","roletype":"核心"}]}"""

    private suspend fun Fixture.line(book: String, chapter: Int) =
        builds.segmentsOfChapter(book, "src", chapter).single { it.seq == 1 }

    @Test fun `batch rebuild and recovery apply matching user overrides before playback`() = runBlocking {
        val old = chapter(0, "张三说：“你好。”", "张三说：“我来。”", "张三说：“旧句。”")
        val new = chapter(0, "张三说：“你好。”", "张三说：“我来。”", "张三说：“新句。”")
        val response = batchResponse(entry(1, "张三", "1" to "B1", "2" to "B1", "3" to "B1"))
        fixture(List(4) { response }) { f ->
            for (recover in listOf(false, true)) {
                val bookKey = "override-$recover"
                val b = f.characters.ensureCharacter(bookKey, "李四", "核心", "男", "男青年", 0,
                    emptyList(), "ACTIVE", "ai", "default")
                assertEquals(listOf(0), f.runner().run(bookKey, "src", listOf(old), "old").ready)
                val oldPointer = f.builds.getBuild(bookKey, "src", 0)!!.analysisId
                val actor = f.characters.charactersRaw(bookKey).single { it.displayName == "张三" }
                val oldLines = f.builds.segmentsOfChapter(bookKey, "src", 0).filter { it.seq > 0 }
                for ((segment, person, narrator) in listOf(
                    Triple(oldLines[0], null, true), Triple(oldLines[1], b.id, false), Triple(oldLines[2], b.id, false),
                )) {
                    f.builds.saveOverride(bookKey, 0, segment.paragraphIndex,
                        MD5Utils.md5Encode16(segment.text), person, narrator)
                }
                assertTrue(f.builds.segmentsOfChapter(bookKey, "src", 0)
                    .first { it.text == oldLines[0].text }.roleType == SpeechRoleType.Narrator)
                val stop = IllegalStateException("模拟 EXTRACTED 后中断")
                val rebuild = runCatching {
                    f.runner().run(bookKey, "src", listOf(new.copy(loadedAt = System.currentTimeMillis() + 1)),
                        "new", onChapterReady = { _, ready -> if (recover && !ready) throw stop })
                }
                if (recover) {
                    assertEquals(stop.message, rebuild.exceptionOrNull()?.message)
                    assertEquals(RaChapterState.EXTRACTED, f.builds.getBuild(bookKey, "src", 0)?.state)
                    assertEquals(listOf(0), f.runner().convergeExisting(bookKey, "src", listOf(new)).ready)
                } else assertEquals(listOf(0), rebuild.getOrThrow().ready)
                val current = requireNotNull(f.builds.getAnalysis(bookKey, "src", 0, new.contentHash,
                    SpeechAnalysisPipelineV4.RESOLVER_VERSION))
                assertNotEquals(oldPointer, current.id)
                assertEquals(RaAnalysisStatus.RESOLVED, current.status)
                f.casting.ensureDefaultProfiles(bookKey, listOf(b), "测试")
                f.characters.voiceProfiles(bookKey).forEach { profile ->
                    f.characters.saveVoiceProfile(profile.copy(voiceTag = if (profile.characterId == b.id) "other" else "original"))
                }
                val items = BuildSpeechPlanUseCase(f.characters, voices)(bookKey, f.builds.segments(current.id))
                val changedNarrator = items.single { it.segment.text.contains("你好") }
                val changedPerson = items.single { it.segment.text.contains("我来") }
                val revised = items.single { it.segment.text.contains("新句") }
                assertEquals(listOf("旁白", "other", "original"),
                    listOf(changedNarrator, changedPerson, revised).map { it.voice?.displayName })
                assertEquals(listOf(null, b.id, actor.id),
                    listOf(changedNarrator, changedPerson, revised).map { it.segment.characterId })
                assertEquals(SpeechResolutionSource.User, changedNarrator.segment.source)
                assertEquals(0, changedNarrator.segment.seq)
                assertEquals(SpeechResolutionSource.User, changedPerson.segment.source)
                assertEquals(3, f.builds.overrides(bookKey, 0).size)
            }
            assertEquals(4, f.requests.get())
        }
    }

    @Test fun `observation rejects batch boundary citations without losing the chapter`() = runBlocking {
        val first = chapter(1, "张三说：“你好。”").copy(prevText = "前情的甲")
        val middle = chapter(2, "青衣客说：“我来。”").copy(prevText = "未发送的乙")
        val last = chapter(3, "张三说：“请进。”").copy(nextText = "后续的丁")
        val response = batchResponse(entry(2, "张三", "1" to "B1"),
            entry(3, "青衣客", "1" to "B1").put("evidence", JSONArray()
                .put(JSONObject("""{"type":"ATTRIBUTE","subject":"B1","object":"甲","ch":1,"p":1,"quote":"前情的甲"}"""))
                .put(JSONObject("""{"type":"ATTRIBUTE","subject":"B1","object":"乙","ch":2,"p":1,"quote":"未发送的乙"}"""))
                .put(JSONObject("""{"type":"ATTRIBUTE","subject":"B1","object":"说话者","ch":3,"p":1,"quote":"青衣客说"}"""))),
            entry(4, "张三", "1" to "B1"))
        fixture(listOf(response)) { f ->
            val result = f.runner().run("clean", "src", listOf(first, middle, last), "good")
            assertEquals(listOf(1, 2, 3), result.ready)
            val requests = f.captured.filter(AnswerCardHttpFixture::isPlainObservation)
            assertEquals(1, requests.size)
            val prompt = JSONObject(AnswerCardHttpFixture.prompt(requests.single()))
            val bodies = prompt.getJSONObject("chapters")
            val rowTexts = ArrayList<String>()
            val contexts = HashSet<String>()
            bodies.keys().forEach { key ->
                val body = bodies.getJSONObject(key)
                val rows = body.getJSONArray("rows")
                for (i in 0 until rows.length()) rowTexts.add(rows.getJSONArray(i).getString(2))
                contexts.add(body.optString("contextBefore"))
                contexts.add(body.optString("contextAfter"))
            }
            assertTrue("边界原文不得进入编号行", rowTexts.none { "前情的甲" in it || "未发送的乙" in it })
            assertTrue("边界原文只能出现在 contextBefore/contextAfter", "前情的甲" in contexts && "未发送的乙" in contexts)
            val analysis = f.builds.getBuild("clean", "src", 2)!!.analysisId!!
            val allEvidence = f.builds.evidence(analysis)
            // v1.2 新增 name/gender/age 证物；旧断言仍精确检验唯一业务观察且不准混入边界引文。
            assertTrue(allEvidence.none { "前情的甲" in it.excerpt || "未发送的乙" in it.excerpt })
            val evidence = allEvidence.single { it.objectText == "说话者" }
            assertTrue(evidence.excerpt.startsWith("青衣客说"))
            assertEquals(RaEvidenceScope.MAIN_TEXT, evidence.scope)
            assertFalse(evidence.verified)
        }
    }

    @Test fun `foreground consumes previously published line performance with no legacy emotion call`() = runBlocking {
        val text = chapter(0, "张三说：“你好。”", "张三说：“我来。”")
        fixture(listOf(batchResponse(entry(1, "张三", "1" to "B1", "2" to "B1"))), emotion = true) { f ->
            assertEquals(listOf(0), f.runner().run("bk", "src", listOf(text), "one").ready)
            val analysisId = f.builds.getBuild("bk", "src", 0)!!.analysisId!!
            val direction = requireNotNull(f.direction.plan(analysisId, PrepareChapterSpeechPlanUseCase.LINE_MODULE))
            assertEquals(2, f.direction.lines(direction.id).size)
            val narrator = f.builds.segments(analysisId).single { it.seq == 1 }
            f.builds.saveOverride("bk", 0, narrator.paragraphIndex, MD5Utils.md5Encode16(narrator.text), null, true)
            val prepare = PrepareChapterSpeechPlanUseCase(BuildSpeechPlanUseCase(f.characters, voices), f.builds,
                f.direction, f.catalog, f.pipeline, f.config)
            repeat(2) {
                val plan = (prepare("fixture", "bk", "src", 0, text.paragraphs) as PlanOutcome.Ready).items
                assertEquals("温柔", plan.single { it.segment.seq == 2 }.emotionTag)
                assertEquals("", plan.single { it.segment.text == narrator.text }.emotionTag)
            }
            assertEquals(2, f.captured.size)
            assertEquals(1, f.requests.get())
        }
    }

    @Test fun `broken observation prefix retries only the uncommitted suffix without re-requesting committed chapters`() = runBlocking {
        val chapters = listOf(chapter(0, "张三说：“先走。”"), chapter(1, "李四说：“再会。”"), chapter(2, "周七说：“等一下。”"))
        val good = """{"mentions":[],"facts":[]}"""
        fixture(listOf("""{"c1":$good}""", """{"c2":$good,"c3":$good}""")) { f ->
            val result = f.runner().run("strict-prefix", "src", chapters, "first-attempt")
            assertEquals(listOf(0, 1, 2), result.ready)
            assertTrue(result.failed.isEmpty())
            assertEquals(listOf(listOf(1, 2, 3), listOf(2, 3)),
                f.captured.filter(AnswerCardHttpFixture::isPlainObservation).map(AnswerCardHttpFixture::chapters))
            assertEquals(setOf("张三", "李四", "周七"), f.characters.charactersRaw("strict-prefix").map { it.displayName }.toSet())
        }
    }

    @Test fun `single card stopped by length is discarded and retried with no content retake hint`() = runBlocking {
        val text = chapter(0, "客人离开后，蒙面客说：“走吧。”")
        val card = single("蒙面客")
        fixture(listOf(card, card), firstReplyFinish = "length", requestAttempts = 2) { f ->
            val book = "strict-single-length"
            val character = f.characters.ensureCharacter(book, "旧名甲", "核心", "男", "男青年", 0,
                listOf("蒙面客"), "ACTIVE", "user", "default")
            val result = f.runner().run(book, "src", listOf(text), "length-retry")
            assertEquals(listOf(0), result.ready)
            assertEquals(character.id, f.line(book, 0).characterId)
            assertEquals(listOf(character.id), f.characters.charactersRaw(book).map { it.id })
            assertEquals(0, f.builds.getBuild(book, "src", 0)?.attempts)
            val calls = f.captured.toList()
            // v1.1：无选段/行归属前置；首个 S1 被 length 截断后按响应失败重试同一提示词，再进入 S2。
            assertEquals(3, calls.size)
            assertFalse(AnswerCardHttpFixture.isPlainObservation(calls[0]))
            assertFalse(AnswerCardHttpFixture.isPlainObservation(calls[1]))
            assertTrue(AnswerCardHttpFixture.isPlainObservation(calls[2]))
            val (first, retry) = calls.take(2)
            assertEquals(AnswerCardHttpFixture.schema(first).toString(), AnswerCardHttpFixture.schema(retry).toString())
            val prompt = AnswerCardHttpFixture.prompt(first)
            assertEquals(prompt, AnswerCardHttpFixture.prompt(retry))
            assertTrue("S1 提示词必须带原文", prompt.contains("蒙面客说"))
            assertFalse("不得把角色主名泄露给 S1", prompt.contains("旧名甲"))
            assertFalse(retry.getJSONArray("messages").getJSONObject(0).getString("content").contains("上一次本章本阶段失败"))
        }
    }

    @Test fun `server side length and http 400 split batches while keeping committed chapters`() = runBlocking {
        for (mode in listOf("length", "http400")) {
            val stage2Calls = AtomicInteger()
            val batchSizes = CopyOnWriteArrayList<Int>()
            splitFixture(handler = { request, exchange ->
                if (AnswerCardHttpFixture.isSelection(request)) {
                    AnswerCardHttpFixture.reply(exchange, AnswerCardHttpFixture.selection(request))
                } else if (!AnswerCardHttpFixture.isPlainObservation(request)) {
                    // S1：完整剧本回包；批尺寸只统计 S2（与旧 1A/1B 不计数的口径对齐）。
                    val chapters = AnswerCardHttpFixture.chapters(request)
                    AnswerCardHttpFixture.reply(exchange,
                        batchResponse(*chapters.map { entry(it, "张三", "1" to "B1") }.toTypedArray()))
                } else {
                    stage2Calls.incrementAndGet()
                    val chapters = AnswerCardHttpFixture.chapters(request)
                    batchSizes.add(chapters.size)
                    if (chapters.size > 2) {
                        if (mode == "length") {
                            val full = AnswerCardHttpFixture.compatContent(request,
                                batchResponse(entry(chapters.first(), "张三", "1" to "B1")))
                            val firstBody = JSONObject(full).getJSONObject("chapters").getJSONObject("c1")
                            val partial = "{\"chapters\":{\"c1\":$firstBody,\"c2\":"
                            val bytes = (AnswerCardHttpFixture.event(partial) +
                                AnswerCardHttpFixture.end("length")).toByteArray()
                            exchange.responseHeaders.set("Content-Type", "text/event-stream")
                            exchange.sendResponseHeaders(200, bytes.size.toLong())
                            exchange.responseBody.use { it.write(bytes) }
                        } else {
                            exchange.sendResponseHeaders(400, 0)
                        }
                    } else {
                        AnswerCardHttpFixture.reply(exchange,
                            batchResponse(*chapters.map { entry(it, "张三", "1" to "B1") }.toTypedArray()))
                    }
                }
            }) { f ->
                val chapters = (0 until 5).map { index ->
                    chapter(index, "张三说：“第${index + 1}句。”")
                }
                val committed = CopyOnWriteArrayList<Int>()
                val result = withTimeout(60_000) {
                    f.runner().run("split-$mode", "src", chapters, "split-batch",
                        onChapterReady = { index, ready -> if (ready) committed.add(index) })
                }
                assertEquals(listOf(0, 1, 2, 3, 4), result.ready)
                assertTrue(result.failed.isEmpty())
                assertEquals(listOf(0, 1, 2, 3, 4), committed.toList())
                assertEquals(5, batchSizes.first())
                assertEquals(if (mode == "length") listOf(5, 2, 2) else listOf(5, 3, 2, 1, 2), batchSizes.toList())
                assertTrue(batchSizes.last() <= 2)
                assertEquals(batchSizes.size, stage2Calls.get())
            }
        }
    }

    private fun chapter(index: Int, vararg lines: String): BatchAnalysisRunner.ChapterText {
        val paragraphs = lines.mapIndexed { i, line -> CanonicalSpeechParagraph(i, line, i * 30) }
        return BatchAnalysisRunner.ChapterText(index, "第${index + 1}章", paragraphs, "", "",
            SpeechIdentity.chapterContentHash(paragraphs))
    }

    private fun entry(ch: Int, name: String, vararg seq: Pair<String, String>) = JSONObject()
        .put("type", "chapter").put("ch", ch).put("seqmap", JSONObject(seq.toMap()))
        .put("localSpeakers", JSONObject().put("B1", JSONObject().put("name", name).put("aliases", JSONArray())))

    private fun batchResponse(vararg chapters: JSONObject): String = listOf(
        """{"type":"entities","entities":[{"bkey":"B1","name":"张三","roletype":"核心"}]}""",
        *chapters.map(JSONObject::toString).toTypedArray(),
        """{"type":"end"}""",
    ).joinToString("\n", postfix = "\n")

    private class Fixture(app: Application, db: AppDatabase) {
        val captured = CopyOnWriteArrayList<JSONObject>()
        val requests = AtomicInteger()
        /** 首个 S1 请求专用：用于模拟首个回包被 length 截断。 */
        val firstScriptServed = AtomicBoolean(false)
        val planA = io.legado.app.data.repository.RaPlanARepository(db, db.raPlanADao)
        val builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        private val words = WordLibraryRepository(app)
        val characters = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, words)
        val casting = VoiceCastingService(ReadAloudVoicePoolRepository(app), characters)
        private val resolver = IdentityResolver(characters, words)
        private val models = AiModelRepository(app)
        val config = AnalysisConfigStore(app)
        private val ai = AiSpeechClient(models, config, AiRequestScheduler())
        val direction = RaDirectionRepository(db.raDirectionDao)
        val catalog = ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds)
        val pipeline = SpeechAnalysisPipelineV4(RaBookIdentityRepository(db, db.raBuildDao, db.bookDao, builds),
            builds, characters, direction, catalog, resolver, casting, words, models, ai, config, planA)

        suspend fun configure(port: Int, requestAttempts: Int = 1) {
            val provider = AiProvider("fixture", "fixture", "http://127.0.0.1:$port", "fixture-key")
            val model = AiModelEntry("fixture", provider.id, "fixture", "fixture", requestAttempts = requestAttempts)
            assertTrue(models.save(AiModelsConfig(listOf(provider), listOf(model), AiStageAssignments(
                stage1 = listOf(model.id), stage2 = listOf(model.id),
            ))))
            assertTrue(config.save(AnalysisConfigStore.Config(prevLimit = 200, nextLimit = 200)))
        }

        fun runner() = BatchAnalysisRunner(builds, characters, resolver, casting, models, ai, config, words, pipeline, catalog, planA)
    }

    private suspend fun splitFixture(
        handler: (JSONObject, com.sun.net.httpserver.HttpExchange) -> Unit,
        test: suspend (Fixture) -> Unit,
    ) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val fixture = Fixture(app, db)
            fixture.configure(server.address.port)
            server.createContext("/chat/completions") { exchange ->
                try {
                    val request = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    fixture.captured.add(request)
                    AnswerCardHttpFixture.withRequest(request) {
                        if (AnswerCardHttpFixture.isLines(request)) AnswerCardHttpFixture.sse(exchange,
                            AnswerCardHttpFixture.lineReply(request, emptyList(), selectName = { "张三" }))
                        else handler(request, exchange)
                    }
                } finally {
                    exchange.close()
                }
            }
            server.start()
            withTimeout(60_000) { test(fixture) }
        } finally {
            server.stop(0)
            db.close()
        }
    }

    private suspend fun fixture(
        replies: List<String>, emotion: Boolean = false, firstReplyFinish: String = "stop", requestAttempts: Int = 1,
        test: suspend (Fixture) -> Unit,
    ) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        AnswerCardHttpFixture.defaultEmotion = if (emotion) "温柔" else "平静"
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val fixture = Fixture(app, db)
            fixture.configure(server.address.port, requestAttempts)
            server.createContext("/chat/completions") { exchange ->
                try {
                    val request = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    fixture.captured.add(request)
                    AnswerCardHttpFixture.withRequest(request) {
                        if (AnswerCardHttpFixture.isSelection(request)) {
                            AnswerCardHttpFixture.reply(exchange, AnswerCardHttpFixture.selection(request))
                        } else if (AnswerCardHttpFixture.isLines(request)) {
                            AnswerCardHttpFixture.sse(exchange, AnswerCardHttpFixture.lineReply(request, replies.drop(fixture.requests.get()),
                                emotion = { if (emotion) "温柔" else "平静" }))
                        } else {
                            // 旧口径：1B 与 2 共用同一份回包；每完成一次 S2 才前进到下一份。
                            val index = fixture.requests.get()
                            val observation = AnswerCardHttpFixture.isPlainObservation(request)
                            if (observation) fixture.requests.incrementAndGet()
                            val payload = replies.getOrNull(index) ?: error("额外的模型请求 $index")
                            val length = payload.startsWith("LENGTH:")
                            val firstScript = !observation && fixture.firstScriptServed.compareAndSet(false, true)
                            val finish = when {
                                length -> "length"
                                firstScript -> firstReplyFinish
                                else -> "stop"
                            }
                            AnswerCardHttpFixture.reply(exchange, payload.removePrefix("LENGTH:"), finish)
                        }
                    }
                } finally {
                    exchange.close()
                }
            }
            server.start()
            withTimeout(60_000) { test(fixture) }
        } finally {
            server.stop(0)
            db.close()
        }
    }
}
