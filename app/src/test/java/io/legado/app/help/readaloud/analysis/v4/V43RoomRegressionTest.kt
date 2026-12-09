package io.legado.app.help.readaloud.analysis.v4

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.AppDatabase
import io.legado.app.data.repository.*
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaBuildInput
import io.legado.app.domain.gateway.RaIdentityCommit
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.v4.RaAnalysis
import io.legado.app.domain.model.readaloud.v4.RaAnalysisStatus
import io.legado.app.domain.model.readaloud.v4.RaChapterState
import io.legado.app.domain.model.readaloud.v4.RaCharacterAlias
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfileKind
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.domain.usecase.PrepareChapterSpeechPlanUseCase
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.help.readaloud.playback.SpeechVoiceSource
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V43RoomRegressionTest {
    @Test fun `director runs before same provider stream ends and chapters can recover`() = playbackBeforeStreamEnds("audioDirector")
        @Test fun `emotion runs before same provider stream ends and chapters can recover`() = playbackBeforeStreamEnds("emotion")
    @Test fun `remote identity verdict runs before same provider stream ends and plan returns`() = playbackBeforeStreamEnds("resolve")

    private fun playbackBeforeStreamEnds(stage: String) = runBlocking {
        val name = if (stage == "resolve") "青衣客" else "张三"
        val first = chapter(0, "${name}说：“到了。”")
        val second = chapter(1, "陆无双说：“请进。”")
        val third = chapter(2, "陆无双说：“坐吧。”")
        val firstRow = row(1, name).put("evidence", JSONArray().put(JSONObject()
            .put("type", "ATTRIBUTE").put("subject", "B1").put("object", "开门者")
            .put("ch", 1).put("p", 1).put("quote", "${name}说")))
        val firstTwo = batch(firstRow, row(2, "陆无双", "B2"))
        val tail = CountDownLatch(1)
        val extractionCalls = AtomicInteger()
        val foregroundCalls = AtomicInteger()
        val heldStream = java.util.concurrent.atomic.AtomicBoolean(false)
        fixture(stage, handler = { request, exchange ->
            when (request.getString("model")) {
                "extract", "card-select" -> if (request.getString("model") == "extract" &&
                    AnswerCardHttpFixture.isPlainObservation(request) &&
                    AnswerCardHttpFixture.chapters(request).size > 1 &&
                    heldStream.compareAndSet(false, true)
                ) {
                    extractionCalls.incrementAndGet()
                    // S1 已完成；S2 先送第 0 章的闭合槽（章对象之外尚未闭合），让后台把本章推进到
                    // EXTRACTED，然后按住流：前台必须能在它结束前独立收敛并发布本章。
                    exchange.responseHeaders.set("Content-Type", "text/event-stream")
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { output ->
                        val full = JSONObject(AnswerCardHttpFixture.compatContent(request, firstTwo))
                        val chapters = full.getJSONObject("chapters")
                        val firstCard = chapters.getJSONObject("c1").toString()
                        val rest = chapters.keys().asSequence().filter { it != "c1" }
                            .joinToString(",") { "\"$it\":${chapters.getJSONObject(it)}" }
                        // 首槽后发送合法且非重复下一键，才满足v1.1安全前缀门禁。
                        val nextSlot = chapters.keys().asSequence().first { it != "c1" }
                        val nextPrefix = ",\"$nextSlot\":"
                        output.write(AnswerCardHttpFixture.event("{\"chapters\":{\"c1\":$firstCard$nextPrefix").toByteArray())
                        output.flush()
                        check(tail.await(90, TimeUnit.SECONDS))
                        output.write((AnswerCardHttpFixture.event(rest.removePrefix("\"$nextSlot\":") + "}}") +
                            AnswerCardHttpFixture.end()).toByteArray())
                    }
                } else {
                    exchange.reply(batch(*AnswerCardHttpFixture.chapters(request).map { ch ->
                        row(ch, if (ch == 1) name else "陆无双")
                    }.toTypedArray()))
                }
                stage -> {
                    val result = when (stage) {
                        "audioDirector" -> """{"items":[{"para":1,"frag":1,"type":"sfx","tag":"风铃","pos":"前"}]}"""
                        "emotion" -> """{"emotions":{"1":"温柔"}}"""
                        else -> """{"decisions":[{"q":"Q1","target":"none","verdict":"UNKNOWN","confidence":0.4}]}"""
                    }
                    // 声景升级在发布后异步发起；等本轮 1A/1B/2 流尾部打开再写入，证明首声不等它。
                    if (stage == "audioDirector") check(tail.await(90, TimeUnit.SECONDS))
                    foregroundCalls.incrementAndGet()
                    exchange.reply(result)
                }
                else -> error("Unexpected test model")
            }
        }) { f -> coroutineScope {
            val book = "playback-$stage"
            if (stage == "resolve") {
                f.person(book, "张三", listOf(name))
                f.person(book, "李四", listOf(name))
            }
            val registry = ChapterJobRegistry()
            val key = ChapterJobRegistry.Key(book, "src", 0, first.contentHash, SpeechAnalysisPipelineV4.RESOLVER_VERSION)
            val control = AiRequestControl()
            val ticket = checkNotNull(registry.acquireBackground(key))
            ticket.bindControl(control)
            val runner = f.runner()
            val background = launch(Dispatchers.IO) {
                control.bind(currentCoroutineContext()[Job])
                runner.run(book, "src", listOf(first, second, third), "held-stream", control = control)
            }
            try {
                withTimeout(20_000) { while (extractionCalls.get() == 0) delay(10) }
                withTimeout(20_000) {
                    while (f.builds.getBuild(book, "src", 0)?.state != RaChapterState.EXTRACTED) delay(10)
                }
                registry.withForeground(key) {
                    assertTrue(control.protected && control.running)
                    assertEquals(listOf(0), withTimeout(20_000) {
                        runner.convergeExisting(book, "src", listOf(first), AiPriority.P0_CURRENT)
                    }.ready)
                }
                val plan = withTimeout(20_000) { f.plan("fixture", book, "src", 0, first.paragraphs) }
                assertNotNull(plan.single { it.segment.seq == 1 }.segment.characterId)
                when (stage) {
                    "emotion" -> {
                        assertEquals("阶段 1B 已直接产出情绪，不得再发旧情绪请求", 0, foregroundCalls.get())
                        assertEquals("温柔", plan.single { it.segment.seq == 1 }.emotionTag)
                    }
                    "audioDirector" -> {
                        assertEquals("声景升级异步，不得阻塞首声", 0, foregroundCalls.get())
                        val direction = requireNotNull(f.direction.plan(
                            requireNotNull(f.builds.getBuild(book, "src", 0)).analysisId!!, "PLAYBACK_BASE"))
                        assertTrue(f.direction.audio(direction.id).none { it.tag == "风铃" })
                    }
                    else -> assertEquals("阶段 3 裁决必须在发布前完成", 1, foregroundCalls.get())
                }
                assertEquals(1L, tail.count)
                val current = requireNotNull(f.builds.getBuild(book, "src", 0))
                assertEquals(RaChapterState.IDENTITY_READY, current.state)
            } finally {
                tail.countDown()
                withContext(NonCancellable) { background.cancelAndJoin() }
                registry.releaseControl(key, control)
            }
            // 后台取消后，后续章节仍可独立建库，并沿用同一人物。
            suspend fun recover(input: BatchAnalysisRunner.ChapterText): List<Int> {
                val resumed = runner.convergeExisting(book, "src", listOf(input)).ready
                return resumed.ifEmpty {
                    runner.run(book, "src", listOf(input), "recover-${input.chapterIndex}").ready
                }
            }
            assertEquals(listOf(1), recover(second))
            assertEquals(listOf(2), recover(third))
            assertEquals(1, (1..2).map { index -> f.builds.segmentsOfChapter(book, "src", index)
                .single { it.seq == 1 }.characterId }.distinct().size)
            if (stage == "audioDirector") {
                withTimeout(30_000) { while (foregroundCalls.get() == 0) delay(10) }
                val upgraded = requireNotNull(f.direction.plan(
                    requireNotNull(f.builds.getBuild(book, "src", 0)).analysisId!!, "PLAYBACK_BASE"))
                withTimeout(30_000) { while (f.direction.audio(upgraded.id).none { it.tag == "风铃" }) delay(10) }
                assertEquals(1, foregroundCalls.get())
            }
            println("R3-1 $stage: foreground published while background stage2 held; recovery kept one voice")
        } }
    }

    @Test fun `verified contradiction splits new identities in every batch recovery order`() = runBlocking {
        val first = chapter(0, "张三正是白衣客。张三说：“我来了。”")
        val second = chapter(1, "蒙面客绝不是白衣客。蒙面客说：“请进。”")
        val firstRow = row(1, "张三").put("evidence", JSONArray().put(JSONObject()
            .put("type", "ALIAS_EQUAL").put("subject", "B1").put("object", "白衣客")
            .put("ch", 1).put("p", 1).put("quote", "张三正是白衣客")))
        val secondRow = row(2, "蒙面客").put("evidence", JSONArray().put(JSONObject()
            .put("type", "CONTRADICTION").put("subject", "B1").put("object", "白衣客")
            .put("ch", 2).put("p", 1).put("quote", "蒙面客绝不是白衣客")))
        fixture(handler = { _, exchange -> exchange.reply(batch(firstRow, secondRow)) }) { f ->
            for (path in listOf("whole", "take-first", "recover-forward", "recover-reverse")) {
                val book = "fresh-contradiction-$path"
                val runner = f.runner()
                assertTrue(f.people.charactersRaw(book).isEmpty())
                val result = runCatching {
                    runner.run(book, "src", listOf(first, second), "response", onChapterReady = { ch, ready ->
                        if (!ready && ch == 0 && path == "take-first") {
                            assertEquals(listOf(0), runner.convergeExisting(book, "src", listOf(first), AiPriority.P0_CURRENT).ready)
                        }
                        if (!ready && ch == 1 && path.startsWith("recover-")) error("stream interrupted")
                    })
                }
                if (path.startsWith("recover-")) {
                    assertEquals("stream interrupted", result.exceptionOrNull()?.message)
                    val order = if (path == "recover-reverse") listOf(second, first) else listOf(first, second)
                    for (input in order) {
                        assertEquals(listOf(input.chapterIndex), runner.convergeExisting(book, "src", listOf(input)).ready)
                    }
                } else assertEquals(listOf(0, 1), result.getOrThrow().ready)
                val builds = (0..1).map { requireNotNull(f.builds.getBuild(book, "src", it)) }
                assertTrue(builds.all { it.state == RaChapterState.IDENTITY_READY })
                val evidence = f.builds.evidence(builds[1].analysisId!!).single { it.type == RaEvidenceType.CONTRADICTION }
                assertTrue(evidence.verified && evidence.scope == RaEvidenceScope.MAIN_TEXT)
                assertEquals(RaEvidenceType.CONTRADICTION, evidence.type)
                assertEquals("白衣客", evidence.objectText)
                val people = f.people.charactersRaw(book).associateBy { it.displayName }
                assertEquals(setOf("张三", "蒙面客"), people.keys)
                val ids = listOf(people.getValue("张三").id, people.getValue("蒙面客").id)
                assertEquals(ids, builds.map { f.builds.segments(it.analysisId!!).single { it.seq == 1 }.characterId })
                assertEquals(listOf(setOf("张三", "白衣客"), setOf("蒙面客")), ids.map { id -> f.people.aliasesOf(id).map { it.surface }.toSet() })
                assertEquals("batch_proof", f.people.aliasesOf(ids[0]).single { it.surface == "白衣客" }.source)
                val defaults = f.people.voiceProfiles(book)
                assertEquals(ids.toSet(), defaults.map { it.characterId }.toSet())
                assertEquals(listOf(RaVoiceProfileKind.DEFAULT, RaVoiceProfileKind.DEFAULT), defaults.map { it.kind })
                ids.forEachIndexed { i, id -> f.people.setDefaultVoice(id, "voice-$i", "manual") }
                val voices = listOf(first, second).map { input ->
                    f.plan("url", book, "src", input.chapterIndex, input.paragraphs).single { it.segment.seq == 1 }.voice?.displayName
                }
                assertEquals(listOf("voice-0", "voice-1"), voices)
                println("R4-1 $path: 张三/蒙面客, ids=2, defaults=2, voices=$voices")
            }
        }
    }

    @Test fun `every order uses stored alias evidence without publishing other chapters`() = runBlocking {
        val texts = listOf(
            chapter(0, "张三说：“我先走了。”"),
            chapter(1, "蒙面客绝不是张三。蒙面客说：“请进。”"),
            chapter(2, "陆七正是昨天请客进门的蒙面客。陆七说：“坐吧。”"),
        )
        fun evidence(type: String, ch: Int, name: String, quote: String) = JSONArray().put(JSONObject()
            .put("type", type).put("subject", "B1").put("object", name)
            .put("ch", ch).put("p", 1).put("quote", quote))
        val response = batch(row(1, "张三"),
            row(2, "蒙面客").put("evidence", evidence("CONTRADICTION", 2, "张三", "蒙面客绝不是张三")),
            row(3, "陆七").put("evidence", evidence("ALIAS_EQUAL", 3, "蒙面客", "陆七正是昨天请客进门的蒙面客")))
        fixture(handler = { _, exchange -> exchange.reply(response) }) { f ->
            val orders = texts.indices.flatMap { first -> texts.indices.filter { it != first }.map { second ->
                listOf(first, second, 3 - first - second)
            } }
            for (order in listOf(emptyList<Int>()) + orders) {
                val book = "alias-conflict-$order"
                val runner = f.runner()
                val result = runCatching { runner.run(book, "src", texts, "response", onChapterReady = { ch, ready ->
                    if (order.isNotEmpty() && ch == 2 && !ready) error("interrupted after extraction")
                }) }
                if (order.isEmpty()) assertEquals(listOf(0, 1, 2), result.getOrThrow().ready)
                else {
                    assertEquals("interrupted after extraction", result.exceptionOrNull()?.message)
                    val published = ArrayList<Int>()
                    for (index in order) {
                        val recovered = runner.convergeExisting(book, "src", listOf(texts[index]), AiPriority.P0_CURRENT,
                            onChapterReady = { ch, ready -> if (ready) published.add(ch) })
                        assertEquals(listOf(index), recovered.ready)
                        assertEquals(order.take(published.size), published)
                        assertEquals(published.toSet(), f.builds.builds(book, "src")
                            .filter { it.state == RaChapterState.IDENTITY_READY }.map { it.chapterIndex }.toSet())
                    }
                    assertEquals(order, published)
                }
                val profiles = f.people.voiceProfiles(book)
                assertEquals(2, profiles.size)
                profiles.forEachIndexed { i, profile -> f.people.setDefaultVoice(profile.characterId, "voice-$i", "manual") }
                val lines = texts.map { f.plan("url", book, "src", it.chapterIndex, it.paragraphs).single { cue -> cue.segment.seq == 1 } }
                assertEquals(lines[1].segment.characterId, lines[2].segment.characterId)
                assertNotEquals(lines[0].segment.characterId, lines[1].segment.characterId)
                val voiceIds = lines.map { requireNotNull(it.voice).id }
                assertEquals(voiceIds[1], voiceIds[2])
                assertNotEquals(voiceIds[0], voiceIds[1])
            }
        }
    }

    @Test fun `first source switch supplements playback effects without a donor plan`() = reusedPlaybackEffects(false)
    @Test fun `first source switch supplements playback effects even with a donor plan`() = reusedPlaybackEffects(true)

    private fun reusedPlaybackEffects(played: Boolean) = runBlocking {
        val text = chapter(0, "张三推开门说：“请进。”")
        val requests = AtomicInteger()
        val effects = AtomicInteger()
        fixture("audioDirector", handler = { request, exchange ->
            if (request.getString("model") == "audioDirector") {
                effects.incrementAndGet()
                exchange.reply("""{"items":[{"para":1,"frag":1,"type":"sfx","tag":"开门","pos":"前"}]}""")
            } else {
                requests.incrementAndGet()
                exchange.reply(batch(row(1, "张三")))
            }
        }) { f ->
            val name = "shared-director-$played"
            val url = "https://fixture.invalid/$name"
            val copyUrl = "$url/b"
            val book = f.keyOf(url, "src")
            val input = RaBuildInput(f.builds.generation())
            assertEquals(listOf(0), f.runner().run(book, "src", listOf(text), "donor").ready)
            val donor = requireNotNull(f.builds.getBuild(book, "src", 0))
            if (played) {
                f.plan(url, book, "src", 0, text.paragraphs, bookName = name)
                f.awaitAudio(book, url, 0) { plan -> plan.sfx.any { it.tag == "开门" } }
            }
            assertEquals(if (played) 1 else 0, effects.get())
            assertEquals("src", f.builds.reuseAnalysis(donor.copy(sourceKey = "copy", analysisId = null),
                SpeechAnalysisPipelineV4.RESOLVER_VERSION, input))
            val id = requireNotNull(f.builds.getBuild(book, "copy", 0)?.analysisId)
            // P1-3：跨源复用必须连同逐句演绎一起复制，而不是留下一份空的旧指针。
            val copied = requireNotNull(f.direction.plan(id, PrepareChapterSpeechPlanUseCase.LINE_MODULE))
            assertTrue(f.direction.lines(copied.id).isNotEmpty())
            val actor = f.builds.segments(donor.analysisId!!).single { it.seq == 1 }.characterId
            repeat(2) {
                assertEquals(actor, f.plan(copyUrl, book, "copy", 0, text.paragraphs, bookName = name)
                    .single { it.segment.seq == 1 }.segment.characterId)
                f.awaitAudio(book, copyUrl, 0) { plan -> plan.sfx.any { it.tag == "开门" } }
                val audio = requireNotNull(f.direction.plan(id, "PLAYBACK_BASE"))
                assertEquals(listOf("开门"), f.direction.audio(audio.id).map { it.tag })
                assertEquals(listOf("开门"), AudioPlanStore.load(book, copyUrl, 0)?.sfx?.map { it.tag })
            }
            f.awaitAudio(book, copyUrl, 0) { plan -> plan.sfx.any { it.tag == "开门" } }
            assertEquals(if (played) 2 else 1, effects.get())
            // v1.1 两阶段：S1 剧本 + S2 观察 = 2 次请求（旧 1A/1B/2 三请求口径迁移）。
            assertEquals(2, requests.get())
        }
    }

    @Test fun `the same source at a new address restores all playback tracks from Room`() = runBlocking {
        val text = chapter(0, "张三推开门说：“请进。”")
        val references = AtomicInteger()
        val director = AtomicInteger()
        fixture("audioDirector", handler = { request, exchange ->
            if (request.getString("model") == "audioDirector") {
                director.incrementAndGet()
                exchange.reply("""{"items":[{"type":"sfx","para":1,"frag":1,"tag":"开门","pos":"中","delayMs":360},
                    {"type":"amb","para":1,"frag":1,"tag":"客栈大堂"},
                    {"type":"bgm","para":1,"frag":1,"theme":"武侠","scene":"日常","mood":"平静","speed":"慢速","hold":19}]}""")
            } else {
                references.incrementAndGet()
                exchange.reply(batch(row(1, "张三")))
            }
        }) { f ->
            val name = "same-source-urls"
            val oldUrl = "https://fixture.invalid/$name/1"
            val newUrl = "https://fixture.invalid/$name/2"
            val book = f.keyOf(oldUrl, "src")
            assertEquals(listOf(0), f.runner().run(book, "src", listOf(text), "batch").ready)
            val donor = requireNotNull(f.builds.getBuild(book, "src", 0))
            assertEquals("src", f.builds.reuseAnalysis(donor.copy(sourceKey = "copy", analysisId = null),
                SpeechAnalysisPipelineV4.RESOLVER_VERSION, RaBuildInput(f.builds.generation())))
            // Both reader addresses refer to the same copy for this source.
            f.plan(oldUrl, book, "copy", 0, text.paragraphs, bookName = name)
            f.awaitAudio(book, oldUrl, 0) { it.ambience.isNotEmpty() && it.sfx.isNotEmpty() && it.bgm.isNotEmpty() }
            val expected = requireNotNull(AudioPlanStore.load(book, oldUrl, 0))
            assertEquals("客栈大堂", expected.ambience.single().tag)
            assertEquals("开门", expected.sfx.single().tag)
            assertEquals(360L, expected.sfx.single().delayMs)
            assertEquals(19, expected.bgm.single().hold)
            repeat(2) {
                f.plan(newUrl, book, "copy", 0, text.paragraphs, bookName = name)
                assertEquals(expected, AudioPlanStore.load(book, newUrl, 0))
            }
            // v1.1 两阶段：S1 剧本 + S2 观察 = 2 次请求。
            assertEquals(2, references.get())
            assertEquals(1, director.get())
        }
    }

    @Test fun `legacy BGM duration survives repeat playback and a new address`() = runBlocking {
        val text = chapter(0, "张三说：“咱们又见面了。”")
        val requests = AtomicInteger()
        fixture("audioDirector", handler = { request, exchange ->
            requests.incrementAndGet()
            val reply = if (request.getString("model") == "audioDirector") {
                """{"items":[{"type":"bgm","para":1,"frag":1,"theme":"武侠","scene":"日常","mood":"平静","speed":"慢速","hold":19}]}"""
            } else """{"seqmap":{"1":"L1"},"speakers":[{"key":"L1","name":"张三"}]}"""
            exchange.reply(reply)
        }) { f ->
            val book = "v42-upgrade-audio"
            val url = "https://fixture.invalid/$book"
            val analysis = requireNotNull(f.pipeline().run(url, book, book, "src", 0, text.paragraphs, "", "")).analysis
            f.awaitAudio(book, url, 0) { plan -> plan.bgm.any { it.hold == 19 } }
            val currentFile = requireNotNull(AudioPlanStore.load(book, url, 0))
            assertEquals(19, currentFile.bgm.single().hold)
            val plan = requireNotNull(f.direction.plan(analysis.id, "PLAYBACK_BASE"))
            repeat(2) {
                f.plan(url, book, "src", 0, text.paragraphs, bookName = book)
                assertEquals(19, AudioPlanStore.load(book, url, 0)?.bgm?.single()?.hold)
            }
            val alternate = "$url/alternate"
            f.plan(alternate, book, "src", 0, text.paragraphs, bookName = book)
            assertEquals(19, AudioPlanStore.load(book, alternate, 0)?.bgm?.single()?.hold)
            assertEquals(19, f.direction.audio(plan.id).single().hold)
            // v1.1：S1 + S2 + 音频导演 = 3 次请求。
            assertEquals(3, requests.get())
        }
    }

    @Test fun `existing user constraint keeps two speaking keys through stage 2 and playback`() = runBlocking {
        val text = chapter(0, "张三就是李四。张三说：“坐吧。”李四说：“请进。”")
        val reply = """{"seqmap":{"1":"L1","2":"L2"},
            "speakers":[{"key":"L1","name":"张三","aliases":["李四"]},{"key":"L2","name":"李四"}],
            "evidence":[{"type":"ALIAS_EQUAL","subject":"L1","object":"李四","ch":1,"p":1,"quote":"张三就是李四"}]}"""
        fixture(handler = { _, exchange -> exchange.reply(reply) }) { f ->
            val book = "both-names-with-denial"
            val a = f.person(book, "张三", emptyList())
            val b = f.person(book, "李四", emptyList())
            f.people.saveCannotLink(book, a.id, b.id, "user")
            f.people.setDefaultVoice(a.id, "zhang", "fixture")
            f.people.setDefaultVoice(b.id, "li", "fixture")
            val edition = requireNotNull(f.pipeline().run("fixture", book, book, "src", 0, text.paragraphs, "", ""))
            val dialogue = f.plan("fixture", book, "src", 0, text.paragraphs, bookName = book).filter { it.segment.seq > 0 }
            assertEquals(listOf(a.id, b.id), dialogue.map { it.segment.characterId })
            assertEquals(listOf("zhang", "li"), dialogue.map { it.voice?.id })
            assertEquals(2, f.builds.localSpeakers(edition.analysis.id).size)
            assertEquals(listOf("李四"), f.people.aliasesOf(b.id).map { it.surface })
            assertEquals(listOf("张三"), f.people.aliasesOf(a.id).map { it.surface })
            assertEquals("user", f.people.linksOfBook(book).single().source)
        }
    }

    @Test fun `recovered batch honors a user constraint saved after extraction`() = runBlocking {
        val text = chapter(0, "张三就是陆无双。张三说：“坐吧。”陆无双说：“请进。”")
        val reply = row(1, "张三").apply {
            getJSONObject("seqmap").put("2", "B2")
            getJSONObject("localSpeakers").put("B2", JSONObject().put("name", "陆无双"))
            put("evidence", JSONArray().put(JSONObject().put("type", "ALIAS_EQUAL").put("subject", "B1")
                .put("object", "B2").put("ch", 1).put("p", 1).put("quote", "张三就是陆无双")))
        }
        val requests = AtomicInteger()
        fixture(handler = { _, exchange -> requests.incrementAndGet(); exchange.reply(batch(reply)) }) { f ->
            for (excluded in listOf(false, true)) {
                val key = "recover-stage2-guard-$excluded"
                val first = f.person(key, "张三", emptyList())
                val second = f.person(key, "陆无双", emptyList())
                f.people.setDefaultVoice(first.id, "first", "fixture")
                f.people.setDefaultVoice(second.id, "second", "fixture")
                val interrupt = IllegalStateException("测试在观察包提交后中断")
                val initial = runCatching {
                    f.runner().run(key, "src", listOf(text), key, onChapterReady = { _, ready ->
                        if (!ready) throw interrupt
                    })
                }
                assertEquals(interrupt.message, initial.exceptionOrNull()?.message)
                val extracted = requireNotNull(f.builds.getBuild(key, "src", 0))
                assertEquals(RaChapterState.EXTRACTED, extracted.state)
                assertEquals(2, f.builds.localSpeakers(requireNotNull(extracted.analysisId)).size)
                if (excluded) f.people.saveCannotLink(key, first.id, second.id, "user")
                assertEquals(listOf(0), f.runner().convergeExisting(key, "src", listOf(text)).ready)
                val current = requireNotNull(f.builds.getBuild(key, "src", 0)?.analysisId)
                val read = f.plan("fixture", key, "src", 0, text.paragraphs, bookName = key)
                    .filter { it.segment.seq > 0 }
                if (excluded) {
                    assertEquals(listOf(first.id, second.id), read.map { it.segment.characterId })
                    assertEquals(listOf("first", "second"), read.map { it.voice?.id })
                    assertEquals(2, f.builds.localSpeakers(current).size)
                } else {
                    assertEquals(1, f.builds.localSpeakers(current).size)
                    assertEquals(1, read.map { it.segment.characterId }.distinct().size)
                }
            }
            // 两个 key 各 S1+S2 = 4 次；convergeExisting 复用断点，0 次。
            assertEquals(4, requests.get())
        }
    }

    @Test fun `verified narration keeps the original voice when both chapters are in one batch`() = runBlocking {
        narrationAndFollowingSpeaker(together = false, proof = true)
        narrationAndFollowingSpeaker(together = true, proof = true)
    }

    @Test fun `narration alias prepass needs proof and respects contradictions and different person constraints`() = runBlocking {
        narrationAndFollowingSpeaker(together = true, proof = false)
        narrationAndFollowingSpeaker(together = true, proof = true, contradiction = true)
        narrationAndFollowingSpeaker(together = true, proof = true, cannot = true)
    }

    private suspend fun narrationAndFollowingSpeaker(
        together: Boolean,
        proof: Boolean,
        contradiction: Boolean = false,
        cannot: Boolean = false,
    ) {
        val quote = "张三就是青衣客"
        val denial = "张三绝不是青衣客"
        val reveal = chapter(1, "$quote。${if (contradiction) "$denial。" else ""}李四说：“你好。”")
        val following = chapter(2, "青衣客说：“又见面了。”")
        val middle = row(2, "李四").put("mentions", JSONArray().put(JSONObject().put("key", "M1").put("name", "张三")))
        val evidence = JSONArray()
        if (proof) evidence.put(JSONObject().put("type", "ALIAS_EQUAL").put("subject", "M1")
            .put("object", "青衣客").put("ch", 2).put("p", 1).put("quote", quote))
        if (contradiction) evidence.put(JSONObject().put("type", "CONTRADICTION").put("subject", "M1")
            .put("object", "青衣客").put("ch", 2).put("p", 1).put("quote", denial))
        middle.put("evidence", evidence)
        val last = row(3, "青衣客", "B2")
        fixture(handler = { request, exchange ->
            val prompt = request.getJSONArray("messages").getJSONObject(1).getString("content")
            val requested = AnswerCardHttpFixture.chapters(request)
            exchange.reply(batch(*listOf(2 to middle, 3 to last).filter { (ch, _) -> ch in requested }
                .map { it.second }.toTypedArray()))
        }) { f ->
            val book = "mention-batch-$together-$proof-$contradiction-$cannot"
            val url = "https://fixture.invalid/$book"
            val actor = f.person(book, "张三", emptyList())
            f.people.setDefaultVoice(actor.id, "original-voice", "fixture")
            val excluded = if (cannot) f.person(book, "青衣客", emptyList()).also { other ->
                f.people.saveCannotLink(book, actor.id, other.id, "user", emptyList())
            } else null
            val runner = f.runner()
            val batches = if (together) listOf(listOf(reveal, following)) else listOf(listOf(reveal), listOf(following))
            for (texts in batches) {
                val result = runner.run(book, "src", texts, "narration-$together")
                assertEquals(texts.map { it.chapterIndex }, result.ready)
                assertTrue(result.failed.isEmpty())
            }
            val revealId = requireNotNull(f.builds.getBuild(book, "src", 1)?.analysisId)
            if (proof) {
                val mentions = f.builds.localMentions(revealId)
                assertEquals(if (contradiction) 2 else 1, mentions.size)
                val mention = mentions.single { it.primaryName == "张三" }
                assertEquals(actor.id, mention.characterId)
                val proofs = f.builds.evidence(revealId)
                val equalities = proofs.filter { it.type == RaEvidenceType.ALIAS_EQUAL }
                if (contradiction) {
                    // v1.2 splitRisk 对两端称呼绝对隔离：冲突别名只作线索，不准生成同人强锚。
                    assertTrue(equalities.isEmpty())
                    val denial = proofs.single { it.type == RaEvidenceType.CONTRADICTION && it.subjectLocalId == mention.id }
                    assertTrue(denial.verified)
                    assertEquals("A", denial.grade)
                    assertEquals(RaEvidenceScope.MAIN_TEXT, denial.scope)
                    assertEquals("DENY", denial.assertion)
                    assertTrue(denial.objectLocalId.isNotBlank())
                } else {
                    assertEquals(1, equalities.size)
                    val fact = equalities.single { it.subjectLocalId == mention.id }
                    assertTrue(fact.verified)
                    assertEquals(RaEvidenceScope.MAIN_TEXT, fact.scope)
                    assertEquals(mention.id, fact.subjectLocalId)
                }
            }
            val play = f.plan(url, book, "src", 2, following.paragraphs, bookName = book).single { it.segment.seq == 1 }
            val aliases = f.people.aliasesOf(actor.id).filter { it.surface == "青衣客" }
            if (proof && !contradiction && !cannot) {
                assertEquals(actor.id, play.segment.characterId)
                assertEquals("original-voice", play.voice?.id)
                assertEquals(RaCharacterAlias.BATCH_PROOF_SOURCE, aliases.single().source)
                assertEquals(1, f.people.retainedTextAliasProofs(actor.id).size)
                assertEquals(setOf("张三", "李四"), f.people.charactersRaw(book).map { it.displayName }.toSet())
                f.builds.deleteChapters(book, "src", listOf(1))
                assertEquals(RaCharacterAlias.BATCH_LINK_SOURCE,
                    f.people.aliasesOf(actor.id).single { it.surface == "青衣客" }.source)
            } else {
                assertNotEquals(actor.id, play.segment.characterId)
                assertNotEquals("original-voice", play.voice?.id)
                assertTrue(aliases.isEmpty())
                if (excluded != null) assertEquals(excluded.id, play.segment.characterId)
            }
        }
    }

    @Test fun `deleting narration proof revokes only its dependent aliases`() = runBlocking {
        val first = chapter(0, "张三说：“到了。”")
        val reveal = chapter(1, "张三就是青衣客。未报姓名的访客站在门口。李四说：“你好。”")
        val alias = chapter(2, "青衣客说：“又见面了。”")
        fun speaker(name: String) = """{"seqmap":{"1":"L1"},"speakers":[{"key":"L1","name":"$name"}]}"""
        val narration = JSONObject(speaker("李四")).apply {
            put("mentions", JSONArray().put(JSONObject().put("key", "M1").put("name", "张三"))
                .put(JSONObject().put("key", "M2").put("name", "未报姓名的访客")))
            put("evidence", JSONArray().put(JSONObject().put("type", "ALIAS_EQUAL").put("subject", "M1")
                .put("object", "青衣客").put("ch", 2).put("p", 1).put("quote", "张三就是青衣客")))
        }
        fixture(handler = { request, exchange ->
            val prompt = request.getJSONArray("messages").optJSONObject(1)?.optString("content").orEmpty()
            val reply = when {
                "你好" in prompt -> narration.toString()
                "到了" in prompt -> speaker("张三")
                else -> speaker("青衣客")
            }
            exchange.reply(reply)
        }) { f ->
            val book = "narration-proof-deletion"
            val fixed = f.person(book, "张三", emptyList())
            val url = "https://fixture.invalid/$book"
            requireNotNull(f.pipeline().run(url, book, book, "src", 0, first.paragraphs, "", ""))
            val fact = requireNotNull(f.pipeline().run(url, book, book, "src", 1, reveal.paragraphs, "", "")).analysis
            // v1.1 普通 JSON S2 的本槽人物键统一为 L*：旧答题卡 M1/M2 → L2/L3，语义不变。
            assertEquals(mapOf("L2" to fixed.id, "L3" to null),
                f.builds.localMentions(fact.id).associate { it.localKey to it.characterId })
            f.people.setDefaultVoice(fixed.id, "original", "fixture")
            val known = requireNotNull(f.pipeline().run(url, book, book, "src", 2, alias.paragraphs, "", ""))
            assertEquals(fixed.id, known.segments.single { it.seq == 1 }.characterId)
            f.builds.deleteChapters(book, "src", listOf(1))
            assertEquals(RaCharacterAlias.BATCH_LINK_SOURCE,
                f.people.aliasesOf(fixed.id).single { it.surface == "青衣客" }.source)
            assertEquals("original", f.plan(url, book, "src", 2, alias.paragraphs, bookName = book)
                .single { it.segment.seq == 1 }.voice?.id)
            val new = requireNotNull(f.pipeline().run(url, book, book, "src", 3, alias.paragraphs, "", ""))
            assertNotEquals(fixed.id, new.segments.single { it.seq == 1 }.characterId)
        }
    }

    @Test fun `new body with no director plan removes only its old playback file entry`() = runBlocking {
        val first = chapter(0, "张三推门说：“请进。”")
        val second = chapter(1, "张三推门说：“坐吧。”")
        fixture("audioDirector", handler = { request, exchange ->
            exchange.reply(if (request.getString("model") == "audioDirector")
                """{"items":[{"para":1,"frag":1,"type":"sfx","tag":"开门","pos":"前"}]}"""
            else """{"seqmap":{"1":"L1"},"speakers":[{"key":"L1","name":"张三","roletype":"核心"}]}""")
        }) { f ->
            val name = "replacement-sound"
            val url = "https://fixture.invalid/$name"
            val key = f.keyOf(url, "src")
            val pipeline = f.pipeline()
            for (text in listOf(first, second)) {
                assertNotNull(pipeline.run(url, name, key, "src", text.chapterIndex, text.paragraphs, "", ""))
                f.awaitAudio(key, url, text.chapterIndex) { plan -> plan.sfx.any { it.tag == "开门" } }
                assertEquals("开门", AudioPlanStore.load(key, url, text.chapterIndex)?.sfx?.single()?.tag)
            }
            val retained = AudioPlanStore.load(key, url, 1)
            f.disableDirector()
            val revised = chapter(0, "一加一等于二。")
            val result = requireNotNull(pipeline.run(url, name, key, "src", 0, revised.paragraphs, "", ""))
            val plan = requireNotNull(f.direction.plan(result.analysis.id, "PLAYBACK_BASE"))
            assertTrue(f.direction.audio(plan.id).isEmpty())
            // 旧文件必须被清掉；新文本只允许留下空的本地规则计划。
            assertTrue(AudioPlanStore.load(key, url, 0)?.sfx.orEmpty().isEmpty())
            assertEquals(retained, AudioPlanStore.load(key, url, 1))
        }
    }

    @Test fun `late foreground plans are rejected and finished plans are removed on chapter deletion`() =
        directorDeletion(whole = false, background = false)

    @Test fun `late background director supplement cannot restore plans after whole book deletion`() =
        directorDeletion(whole = true, background = true)

    private fun directorDeletion(whole: Boolean, background: Boolean) = runBlocking {
        val first = chapter(0, "张三推开门说：“请进。”")
        val second = chapter(1, "张三推开门说：“坐吧。”")
        fixture("audioDirector", handler = { request, exchange ->
            val prompt = request.getJSONArray("messages").getJSONObject(1).getString("content")
            exchange.reply(when {
                request.getString("model") == "audioDirector" ->
                    """{"items":[{"para":1,"frag":1,"type":"sfx","tag":"开门","pos":"前"}]}"""
                !AnswerCardHttpFixture.isPlainObservation(request) -> batch(row(1, "张三"))
                else -> """{"seqmap":{"1":"L1"},"speakers":[{"key":"L1","name":"张三","roletype":"核心"}]}"""
            })
        }) { f -> coroutineScope {
            val name = "director-delete-$whole"
            val url = "https://fixture.invalid/$name"
            val key = f.keyOf(url, "src")
            val regular = f.pipeline()
            val installed = requireNotNull(regular.run(url, name, key, "src", 1, second.paragraphs, "", ""))
            f.awaitAudio(key, url, 1) { plan -> plan.sfx.any { it.tag == "开门" } }
            val retainedPlan = requireNotNull(AudioPlanStore.load(key, url, 1))
            assertEquals("开门", retainedPlan.sfx.single().tag)
            val extracted = if (background) {
                assertEquals(listOf(0), f.runner().run(key, "src", listOf(first), "bg").ready)
                requireNotNull(f.builds.getAnalysis(key, "src", 0, first.contentHash, SpeechAnalysisPipelineV4.RESOLVER_VERSION))
            } else {
                requireNotNull(regular.run(url, name, key, "src", 0, first.paragraphs, "", "")).analysis
            }
            val candidate = CompletableDeferred<RaAnalysis>()
            val release = CompletableDeferred<Unit>()
            val gated = f.pipeline(object : RaBuildGateway by f.builds {
                override suspend fun commitDirection(analysis: RaAnalysis, input: RaBuildInput, write: suspend () -> Unit): Boolean {
                    candidate.complete(analysis)
                    release.await()
                    return f.builds.commitDirection(analysis, input, write)
                }
            })
            val pending = async {
                if (background) gated.ensureLegacyForReady(url, name, extracted, first.paragraphs)
                else gated.run(url, name, key, "src", 0, first.paragraphs, "", "", force = true)
            }
            try {
                val obsolete = withTimeout(20_000) { candidate.await() }
                if (whole) f.maintenance.deleteBook(key, name)
                else f.maintenance.deleteChapters(key, "src", name, listOf(0), false)
                release.complete(Unit)
                withTimeout(20_000) { pending.await() }
                assertNull(f.direction.latestPlan(key, 0, "PLAYBACK_BASE"))
                assertTrue(f.direction.audio("dp_${obsolete.id}_PLAYBACK_BASE").isEmpty())
                assertTrue(f.direction.audio("dp_${extracted.id}_PLAYBACK_BASE").isEmpty())
                assertNull(AudioPlanStore.load(key, url, 0))
                assertEquals(if (whole) null else retainedPlan, AudioPlanStore.load(key, url, 1))
                assertEquals(!whole, f.direction.plan(installed.analysis.id, "PLAYBACK_BASE") != null)
                // 删书会删掉身份记录，重建分析必须落在新的 bookKey 上。
                val newKey = f.keyOf(url, "src")
                assertNotNull(regular.run(url, name, newKey, "src", 0, first.paragraphs, "", "", force = true))
                f.awaitAudio(newKey, url, 0) { plan -> plan.sfx.any { it.tag == "开门" } }
                assertEquals("开门", AudioPlanStore.load(newKey, url, 0)?.sfx?.single()?.tag)
            } finally { release.complete(Unit); pending.cancelAndJoin() }
        } }
    }

    @Test fun `deleting chapter or book invalidates an in flight force analysis including its history`() = runBlocking {
        val seed = chapter(0, "张三说：“此前来过。”")
        val fresh = chapter(0, "沈孤鸿说：“刚到。”")
        val other = chapter(1, "庭院里落着雨。")
        fixture(handler = { request, exchange ->
            val body = request.getJSONArray("messages").getJSONObject(1).getString("content").substringAfterLast("=== 待分析文本 ===")
            val name = if ("刚到" in body) "沈孤鸿" else "张三"
            exchange.reply("""{"seqmap":{"1":"L1"},"speakers":[{"key":"L1","name":"$name","roletype":"核心"}]}""")
        }) { f ->
            for (whole in listOf(false, true)) coroutineScope {
                val url = "fixture-delete-$whole"
                val source = "src"
                val book = f.keyOf(url, source)
                val pipeline = f.pipeline()
                assertNotNull(pipeline.run(url, "fixture", book, source, 0, seed.paragraphs, "", "", skipLegacyAudio = true))
                assertNotNull(pipeline.run(url, "fixture", book, source, 1, other.paragraphs, "", "", skipLegacyAudio = true))
                val retained = f.builds.getBuild(book, source, 1)
                val gate = BeforeIdentityCommit(f.builds)
                val callbacks = AtomicInteger()
                val pending = async(Dispatchers.IO) {
                    f.pipeline(gate).run(url, "fixture", book, source, 0, fresh.paragraphs, "", "", force = true,
                        skipLegacyAudio = true, onPublished = { callbacks.incrementAndGet() })
                }
                try {
                    val candidate = withTimeout(20_000) { gate.reached.await() }.single().analysis.id
                    if (whole) f.maintenance.deleteBook(book, "fixture")
                    else f.maintenance.deleteChapters(book, source, "fixture", listOf(0), false)
                    assertNull(f.builds.getBuild(book, source, 0))
                    gate.release.complete(Unit)
                    assertNull(withTimeout(20_000) { pending.await() })
                    assertNull(f.builds.getBuild(book, source, 0))
                    assertNull(f.builds.analysisById(candidate))
                    assertEquals(if (whole) null else retained, f.builds.getBuild(book, source, 1))
                    assertTrue(f.people.charactersRaw(book).isEmpty())
                    assertTrue(f.people.aliasesOfBook(book).isEmpty())
                    assertTrue(f.people.voiceProfiles(book).isEmpty())
                    assertEquals(0, callbacks.get())
                    val remaining = f.builds.builds(book, source).map { it.chapterIndex }
                    assertEquals(if (whole) emptyList<Int>() else listOf(1), remaining)
                    val newKey = f.keyOf(url, source)
                    val rebuilt = pipeline.run(url, "fixture", newKey, source, 0, fresh.paragraphs, "", "", force = true, skipLegacyAudio = true)
                    assertEquals(RaAnalysisStatus.RESOLVED, rebuilt?.analysis?.status)
                    assertEquals("沈孤鸿", f.people.charactersRaw(newKey).single().displayName)
                    println("R4-3 whole=$whole: retained=$remaining; late builds/actors/aliases/defaults/callbacks=0; new request READY")
                } finally { gate.release.complete(Unit); pending.cancelAndJoin() }
            }
        }
    }

    @Test fun `rollback invalidates a batch chapter that has no observation yet`() = runBlocking {
        val first = chapter(0, "张三说：“到了。”")
        val last = chapter(1, "李四说：“请进。”")
        val received = CompletableDeferred<Unit>()
        val tail = CountDownLatch(1)
        fixture(handler = { _, exchange ->
            received.complete(Unit)
            check(tail.await(60, TimeUnit.SECONDS))
            exchange.reply(batch(row(1, "张三"), row(2, "李四", "B2")))
        }) { f -> coroutineScope {
            val book = "rollback-inflight"
            val worker = async(Dispatchers.IO) { f.runner().run(book, "src", listOf(first, last), "before-rollback") }
            try {
                withTimeout(45_000) { received.await() }
                assertTrue(f.builds.builds(book, "src").isEmpty())
                f.maintenance.deleteChapters(book, "src", "fixture", listOf(1), true)
                tail.countDown()
                val result = withTimeout(20_000) { worker.await() }
                assertEquals(listOf(0), result.ready)
                assertTrue(result.failed.isEmpty())
                assertTrue(result.extracted.isEmpty())
                assertNull(f.builds.getBuild(book, "src", 1))
                val analysisId = SpeechIdentity.analysisId(book, "src", 1, last.contentHash, SpeechAnalysisPipelineV4.RESOLVER_VERSION)
                assertNull(f.builds.analysisById(analysisId))
                assertEquals(listOf("张三"), f.people.charactersRaw(book).map { it.displayName })
            } finally { tail.countDown(); worker.cancelAndJoin() }
        } }
    }

    @Test fun `late batch and single chapters cannot create global identities`() = runBlocking {
        val old = chapter(0, "沈孤鸿说：“你好。”")
        val fresh = chapter(0, "庭院只余风声。")
        fixture(handler = { request, exchange ->
            if (!AnswerCardHttpFixture.isPlainObservation(request)) exchange.reply(batch(row(1, "沈孤鸿")))
            else exchange.reply("""{"seqmap":{"1":"L1"},"speakers":[{"key":"L1","name":"沈孤鸿","roletype":"核心"}]}""")
        }) { f ->
            for (single in listOf(false, true)) coroutineScope {
                val book = "late-single-$single"
                val gate = BeforeIdentityCommit(f.builds)
                val callbacks = AtomicInteger()
                val late = async(Dispatchers.IO) {
                    if (single) f.pipeline(gate).run("url", "fixture", book, "src", 0, old.paragraphs, "", "",
                        taskStartedAt = old.loadedAt, skipLegacyAudio = true, onPublished = { callbacks.incrementAndGet() }) != null
                    else f.runner(gate).run(book, "src", listOf(old), "old", onChapterReady = { _, ready ->
                        if (ready) callbacks.incrementAndGet()
                    }).ready.isNotEmpty()
                }
                try {
                    val originalTarget = withTimeout(20_000) { gate.reached.await() }.single()
                    assertEquals(old.contentHash, originalTarget.analysis.contentHash)
                    assertTrue(f.people.charactersRaw(book).isEmpty())
                    assertEquals(listOf(0), f.runner().run(book, "src", listOf(fresh.copy(loadedAt = old.loadedAt + 1)), "fresh").ready)
                    val current = requireNotNull(f.builds.getBuild(book, "src", 0))
                    gate.release.complete(Unit)
                    assertFalse(withTimeout(10_000) { late.await() })
                    assertEquals(0, callbacks.get())
                    assertEquals(current, f.builds.getBuild(book, "src", 0))
                    assertEquals(fresh.contentHash, current.contentHash)
                    assertTrue(f.people.charactersRaw(book).isEmpty())
                    assertTrue(f.people.aliasesOfBook(book).isEmpty())
                    assertTrue(f.people.voiceProfiles(book).isEmpty())
                    assertEquals(RaAnalysisStatus.EXTRACTED, f.builds.analysisById(originalTarget.analysis.id)?.status)
                    assertNull(f.plan("url", book, "src", 0, fresh.paragraphs).single().segment.characterId)
                    println("R3-3 single=$single: obsolete callbacks=0, characters/aliases/defaults=0, old snapshot retained")
                } finally { gate.release.complete(Unit); late.cancelAndJoin() }
            }
        }
    }

    @Test fun `partially superseded batch cannot attach old names or replace a shared manual voice`() = runBlocking {
        val seed = chapter(2, "张三说：“之前来过。”")
        val old = chapter(0, "沈孤鸿说：“你好。”")
        val current = chapter(1, "张三说：“请进。”")
        val narration = chapter(0, "庭院只余风声。")
        fixture(handler = { request, exchange ->
            val requested = AnswerCardHttpFixture.chapters(request)
            exchange.reply(if (3 in requested) batch(row(3, "张三"))
                else batch(row(1, "沈孤鸿"), row(2, "张三")))
        }) { f -> coroutineScope {
            val book = "partial-release"
            assertEquals(listOf(2), f.runner().run(book, "src", listOf(seed), "seed").ready)
            val person = f.people.charactersRaw(book).single()
            f.people.setDefaultVoice(person.id, "manual-voice", "manual")
            val voice = f.people.voiceProfiles(book).single()
            f.people.setVoiceProfileLocked(voice.id, true)
            val locked = f.people.voiceProfiles(book).single()
            val aliases = f.people.aliasesOfBook(book)
            val gate = BeforeIdentityCommit(f.builds)
            val callbacks = mutableListOf<Int>()
            val late = async(Dispatchers.IO) {
                f.runner(gate).run(book, "src", listOf(old, current), "partial", onChapterReady = { ch, ready ->
                    if (ready) callbacks.add(ch)
                })
            }
            try {
                assertEquals(setOf(0, 1), withTimeout(20_000) { gate.reached.await() }.map { it.build.chapterIndex }.toSet())
                assertEquals(listOf(0), f.runner().run(book, "src", listOf(narration.copy(loadedAt = old.loadedAt + 1)), "new").ready)
                gate.release.complete(Unit)
                assertEquals(listOf(1), withTimeout(10_000) { late.await() }.ready)
                assertEquals(listOf(1), callbacks)
                assertEquals(listOf(person.id), f.people.charactersRaw(book).map { it.id })
                assertEquals(aliases, f.people.aliasesOfBook(book))
                assertEquals(locked, f.people.voiceProfiles(book).single())
                assertEquals(2, f.people.character(person.id)?.appearanceCount)
                for (text in listOf(current, seed)) {
                    val line = f.plan("url", book, "src", text.chapterIndex, text.paragraphs).single { it.segment.seq == 1 }
                    assertEquals(person.id, line.segment.characterId)
                    assertEquals("manual-voice", line.voice?.displayName)
                }
                println("R3-3 partial: callbacks=$callbacks, old alias absent, shared locked voice retained, appearances=2")
            } finally { gate.release.complete(Unit); late.cancelAndJoin() }
        } }
    }

    @Test fun `a retryable chapter failure waits for the foreground retry instead of the quick chain`() = runBlocking {
        val text = chapter(0, "张三说：“请坐。”")
        fixture(handler = { _, exchange -> exchange.reply(batch(row(1, "张三"))) }) { f -> coroutineScope {
            val book = "retryable-open"
            val actor = f.person(book, "张三", emptyList())
            f.people.setDefaultVoice(actor.id, "zhang", "test")
            // Seed the persisted result of one failed background attempt. A single malformed HTTP
            // reply would not establish this state: the production card runner retakes whole cards.
            val failed = io.legado.app.domain.model.readaloud.v4.RaChapterBuild(
                book, "src", 0, text.contentHash, RaChapterState.FAILED, attempts = 1)
            assertTrue(f.builds.transitionBuild(null, failed))
            assertEquals(failed, f.builds.getBuild(book, "src", 0))
            // 非终局 FAILED：开播必须等待在途的前台重析，而不是立刻退回本地快速链。
            val pending = async(Dispatchers.IO) { f.plan("fixture", book, "src", 0, text.paragraphs) }
            delay(300)
            val retry = async(Dispatchers.IO) { f.pipeline().run("fixture", book, book, "src", 0, text.paragraphs, "", "") }
            val plan = withTimeout(30_000) { pending.await() }
            assertEquals("zhang", plan.single { it.segment.seq == 1 }.voice?.id)
            assertEquals(actor.id, plan.single { it.segment.seq == 1 }.segment.characterId)
            retry.await()
            println("AC-R6 retryable failure: attempts=1 -> foreground retry consumed, voice=zhang")
        } }
    }

    private class BeforeIdentityCommit(private val builds: RaBuildGateway) : RaBuildGateway by builds {
        val reached = CompletableDeferred<List<RaIdentityCommit>>()
        val release = CompletableDeferred<Unit>()
        override suspend fun <T> commitIdentity(
            targets: List<RaIdentityCommit>, write: suspend (List<RaIdentityCommit>) -> T,
        ): T {
            reached.complete(targets)
            release.await()
            return builds.commitIdentity(targets, write)
        }
    }

    private class Fixture(app: Application, db: AppDatabase) {
        val planA = io.legado.app.data.repository.RaPlanARepository(db, db.raPlanADao)
        val builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        val direction = RaDirectionRepository(db.raDirectionDao)
        private val words = WordLibraryRepository(app)
        val people = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, words)
        private val casting = VoiceCastingService(ReadAloudVoicePoolRepository(app), people)
        private val identity = RaBookIdentityRepository(db, db.raBuildDao, db.bookDao, builds)
        private val catalog = ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds)
        val maintenance = RaBookMaintenanceRepository(app, db, db.raBuildDao, db.raCharacterDao, ReadAloudAudioCacheRepository(app), catalog, builds, planA, db.raDirectionDao)
        private val models = AiModelRepository(app)
        private val config = AnalysisConfigStore(app)
        private val ai = AiSpeechClient(models, config, AiRequestScheduler())
        private val cards = CharacterCardProjector()
        private val resolver = IdentityResolver(people, words, cards, AiIdentityArbiter(models, ai, config, cards))
        suspend fun keyOf(url: String, source: String) =
            requireNotNull(identity.keyOf(url, source, builds.generation()))

        fun pipeline(gateway: RaBuildGateway = builds) = SpeechAnalysisPipelineV4(identity, gateway, people,
            direction, catalog, resolver, casting, words, models, ai, config, planA)
        fun runner(gateway: RaBuildGateway = builds) = BatchAnalysisRunner(gateway, people, resolver,
            casting, models, ai, config, words, pipeline(gateway), catalog, planA)
        val prepare = PrepareChapterSpeechPlanUseCase(BuildSpeechPlanUseCase(people, object : SpeechVoiceSource {
            override suspend fun byTag(tag: String) = ReadAloudVoice(tag, "tts_server", "e", tag, tag)
            override suspend fun narrator() = ReadAloudVoice("n", "tts_server", "e", "n", "旁白")
            override suspend fun defaultDialog(gender: String, seed: Int) = ReadAloudVoice("d", "tts_server", "e", "d", "默认")
        }), builds, direction, catalog, pipeline(), config)

        suspend fun plan(
            bookUrl: String,
            book: String,
            source: String,
            index: Int,
            paragraphs: List<CanonicalSpeechParagraph>,
            bookName: String = "",
        ): List<io.legado.app.domain.model.readaloud.SpeechPlanItem> =
            when (val outcome = prepare(bookUrl, book, source, index, paragraphs, bookName = bookName)) {
                is io.legado.app.domain.usecase.PlanOutcome.Ready -> outcome.items
                is io.legado.app.domain.usecase.PlanOutcome.QuickFallback -> outcome.items
                is io.legado.app.domain.usecase.PlanOutcome.Blocked -> throw AssertionError(outcome.message)
            }

        suspend fun configure(port: Int, stage: String?) {
            val provider = AiProvider("fixture", "fixture", "http://127.0.0.1:$port", "fixture-key", maxConcurrency = 1)
            fun model(id: String) = AiModelEntry(id, provider.id, id, id, requestAttempts = 1, validateRetries = 1, timeoutMs = 90_000)
            val primary = model("extract")
            val extra = stage?.let { listOf(model(it)) }.orEmpty()
            val select = model("card-select")
            assertTrue(models.save(AiModelsConfig(listOf(provider), listOf(select, primary) + extra, AiStageAssignments(
                stage1 = listOf(select.id), stage2 = listOf(primary.id), resolve = listOfNotNull(stage?.takeIf { it == "resolve" }),
                audioDirector = listOfNotNull(stage?.takeIf { it == "audioDirector" }),
            ))))
            assertTrue(config.save(AnalysisConfigStore.Config(prevLimit = 0, nextLimit = 0, timeoutSec = 90)))
        }

        /** 等异步声景升级落到当前章（轮询到条件成立或超时；不用固定 sleep）。 */
        suspend fun awaitAudio(
            bookKey: String,
            url: String,
            chapter: Int,
            predicate: (io.legado.app.help.readaloud.audio.AudioPlan) -> Boolean,
        ) {
            withTimeout(30_000) {
                while (true) {
                    val plan = AudioPlanStore.load(bookKey, url, chapter)
                    if (plan != null && predicate(plan)) return@withTimeout
                    delay(10)
                }
            }
        }

        suspend fun disableDirector() {
            val config = models.load()
            assertTrue(models.save(config.copy(stages = config.stages.copy(audioDirector = emptyList()))))
        }

        suspend fun person(book: String, name: String, aliases: List<String>) = people.ensureCharacter(
            book, name, "核心", "男", "男青年", 0, aliases, "ACTIVE", "user", "default",
        )
    }

    private suspend fun fixture(stage: String? = null, handler: (JSONObject, HttpExchange) -> Unit, test: suspend (Fixture) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        AudioPlanStore.remember(app)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val pool = Executors.newCachedThreadPool()
        AnswerCardHttpFixture.defaultEmotion = if (stage == "emotion") "温柔" else "平静"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/chat/completions") { exchange ->
                try {
                    val request = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    AnswerCardHttpFixture.withRequest(request) {
                        if (AnswerCardHttpFixture.isSelection(request)) exchange.reply(AnswerCardHttpFixture.selection(request))
                        else if (AnswerCardHttpFixture.isLines(request)) {
                            AnswerCardHttpFixture.sse(exchange, AnswerCardHttpFixture.lineReply(request, emptyList(),
                                emotion = { if (stage == "emotion") "温柔" else "平静" }))
                        } else handler(request, exchange)
                    }
                } finally { exchange.close() }
            }
        }
        try {
            val fixture = Fixture(app, db)
            fixture.configure(server.address.port, stage)
            server.start()
            withTimeout(90_000) { test(fixture) }
        } finally { server.stop(0); pool.shutdownNow(); db.close() }
    }

    private fun HttpExchange.reply(payload: String) = AnswerCardHttpFixture.reply(this, payload)

    private fun chapter(index: Int, text: String): BatchAnalysisRunner.ChapterText {
        val paragraphs = listOf(CanonicalSpeechParagraph(0, text, 0))
        return BatchAnalysisRunner.ChapterText(index, "第${index + 1}章", paragraphs, "", "", SpeechIdentity.chapterContentHash(paragraphs))
    }

    private fun row(ch: Int, name: String, key: String = "B1") = JSONObject()
        .put("type", "chapter").put("ch", ch).put("seqmap", JSONObject().put("1", key))
        .put("localSpeakers", JSONObject().put(key, JSONObject().put("name", name).put("aliases", JSONArray())))

    private fun batch(vararg rows: JSONObject): String = listOf(
        """{"type":"entities","entities":[{"bkey":"B1","name":"张三","roletype":"核心"},{"bkey":"B2","name":"陆无双","roletype":"核心"}]}""",
        *rows.map(JSONObject::toString).toTypedArray(), """{"type":"end"}""",
    ).joinToString("\n", postfix = "\n")
}
