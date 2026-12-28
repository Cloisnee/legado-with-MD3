package io.legado.app.help.readaloud.voice

import io.legado.app.data.repository.*
import io.legado.app.help.readaloud.analysis.AiSpeechClient.ModelRef
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64
import java.util.concurrent.TimeUnit

internal fun voiceFixture(name: String) = requireNotNull(VoiceProtocolsR4Test::class.java.getResourceAsStream("/$name")).use { it.readBytes() }
internal fun breeze(suffix: String = "design_and_cloud") = VoiceTemplate.parse(voiceFixture("r4/breezeblue_v2_$suffix.json"))
internal fun MockWebServer.jsonReply(body: String, code: Int = 200) = enqueue(MockResponse.Builder().code(code)
    .addHeader("Content-Type", "application/json").body(body).build())
internal fun MockWebServer.audioReply(bytes: ByteArray) = enqueue(MockResponse.Builder()
    .addHeader("Content-Type", "audio/mpeg").body(Buffer().write(bytes)).build())
internal fun MockWebServer.wire(method: String, target: String) = requireNotNull(takeRequest(5, TimeUnit.SECONDS)).also {
    assertEquals(method, it.method); assertEquals(target, it.target)
}

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class VoiceProtocolsR4Test {
    private val mp3 = voiceFixture("r3/quiet.mp3")
    private val encoded = Base64.getEncoder().encodeToString(mp3)
    private fun parse(text: String) = VoiceTemplate.parse(text.encodeToByteArray())
    private fun MockWebServer.ref(template: VoiceTemplate, kind: String = "voice_design") = ModelRef(
        AiModelEntry("m", "p", "试音", "custom/tts", timeoutMs = 5000),
        AiProvider("p", "回环", url("/v1/").toString(), "fixture", kind = kind, platform = "custom",
            voiceProtocol = template.id, voiceTemplate = template))

    @Test fun dualAndSingleKindsRoundTripWithoutChangingV1() {
        val dual = breeze()
        val clone = breeze("clone")
        val design = parse(JSONObject(dual.source).apply { remove("clone"); put("kind", "voice_design") }.toString())
        val v1 = listOf("01_design", "02_clone").map { VoiceTemplate.parse(voiceFixture("r2/$it.json")) }
        val templates = v1 + listOf(dual, clone, design)
        assertEquals(listOf(1,1,2,2,2), templates.map { it.version })
        for (item in templates) assertEquals(item, parse(item.source))
        assertEquals(listOf(v1.first(), dual, design), templates.filter { it.supportsKind("voice_design") })
        assertEquals(listOf(v1.last(), dual, clone), templates.filter { it.supportsKind("voice_clone") })
        assertFalse(dual.supportsKind("audio")); assertFalse(clone.supportsCloudSynth)
        assertTrue(dual.supportsCloudSynth); assertTrue(dual.supportsCloudDelete); assertTrue(clone.enrolls)
        for (capability in listOf("设计(2步保存)", "multipart", "云端复用", "支持清槽", "拉模型"))
            assertTrue(capability in dual.capabilities)
        val v1Text = v1.first().source.replace("\"prompt\":", "\"voice_description\":")
        assertTrue("voice_description" in parse(v1Text).source)
    }

    @Test fun templatePathsKeepLiteralBracesAndWholeSegmentRestrictions() {
        val template = JSONObject(breeze().source)
        val create = template.getJSONObject("design").getJSONObject("create")
        fun withPath(path: String): VoiceTemplate {
            create.put("path", path)
            return parse(template.toString())
        }
        val limit = "/" + "a".repeat(255)
        for (path in listOf("/v1/models", "/v1.2/a_b-c/{model}", limit)) {
            assertEquals(path, withPath(path).path)
        }
        for (path in listOf("/{model}/x", "/v1/{model", "/v1/model}", "/v1/p{model}", "/v1/{model}x",
            "/v1/{unknown}", "/v1/{taskId}", "/v1//x", "/v1/./x", "/v1/../x", "/v1/", "/v1?q=x", limit + "x")) {
            val error = assertThrows(path, IllegalArgumentException::class.java) { withPath(path) }
            assertTrue(path, error.message.orEmpty().startsWith("$.design.create"))
        }
    }

    @Test fun strictTreeChecksEverySlotBeforeAnyNetworkOperation() {
        val good = breeze().source
        val changed = mutableListOf(good + " ".repeat(VoiceTemplate.MAX_BYTES), "{\"version\":2," + good.drop(1))
        fun change(edit: JSONObject.() -> Unit) { changed += JSONObject(good).apply(edit).toString() }
        fun JSONObject.create() = getJSONObject("design").getJSONObject("create")
        for (key in listOf("api_key", "apiKey", "X-Api-Key", "Authorization", "client_ip", "realIP", "callBack", "script", "injectScript", "host", "stream"))
            change { create().getJSONObject("body").put(key, true) }
        for (key in listOf("Host", "Origin", "Forwarded", "X-Forwarded-For", "Cookie", "Connection", "Content-Length", "Proxy-Authorization", "X\r\nInjected"))
            change { put("auth", json("type" to "header", "header" to key)) }
        for (value in listOf("javascript:run()", "{{name}}", "\${name}")) change { create().getJSONObject("body").put("description", value) }
        change { put("extra", true) }; change { put("version", "2") }; change { remove("clone") }
        change { create().put("path", "/abc/../x") }; change { create().put("path", "//other.invalid") }
        change { create().getJSONObject("headers").put("xi-api-key", "no") }
        change { create().getJSONObject("body").put("more", json("\$var" to "refBase64")) }
        change { create().getJSONObject("body").remove("voice_description") }
        change { getJSONObject("clone").getJSONObject("request").getJSONArray("parts").getJSONObject(0).put("kind", "text") }
        change { getJSONObject("clone").getJSONObject("request").getJSONArray("parts").getJSONObject(1).put("value", json("\$var" to "text")) }
        change { getJSONObject("synthCloud").getJSONObject("body").getJSONObject("model_id").put("\$omitIfEmpty", "true") }
        change { remove("synthCloud") }; change { getJSONObject("deleteVoice").put("path", "/v1/voices/{taskId}") }
        changed.forEachIndexed { i, raw -> assertThrows("invalid template $i", IllegalArgumentException::class.java) { parse(raw) } }
        for (word in listOf("voice_description", "description", "transcript", "transcription")) assertTrue(VoiceTemplateRules.safeKey(word))
        println("R4-09: ${changed.size} invalid v2 declarations rejected")
    }

    @Test fun breezeBluePreviewSaveSynthesisAndReleaseUseTheSameProtocol() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            val ref = s.ref(breeze())
            val clients = VoiceDesignClients()
            fun next(method: String, path: String) = s.wire(method, "/v1/$path").also {
                assertEquals("fixture", it.headers["xi-api-key"]); assertNull(it.headers["Authorization"])
            }
            s.jsonReply("""[{"model_id":"custom/tts"}]""")
            assertTrue(VoiceSynthPlatforms.probeProvider(ref.provider, timeout = 5000).ok)
            next("GET", "models")
            val preview = """{"previews":[{"audio_base_64":"$encoded","generated_voice_id":"pre/17"}]}"""
            s.jsonReply(preview); s.jsonReply("""{"voice_id":"stable"}""")
            val phases = mutableListOf<String>()
            val result = clients.design(ref, "温和清亮", saveToCloud = true, beforeCreate = { phases += "submit" },
                onPreview = { id, bytes -> phases += "preview:$id"; assertArrayEquals(mp3, bytes) }) { phases += "saved:$it" }
            assertEquals(listOf("submit", "saved:stable", "preview:stable"), phases)
            assertEquals("stable", result.cloudVoiceId); assertEquals(SAMPLE, result.refTranscript); assertArrayEquals(mp3,result.audioBytes)
            val body = JSONObject(next("POST", "voice-previews/design?output_format=mp3").body!!.utf8())
            assertEquals("温和清亮", body.getString("voice_description")); assertEquals(SAMPLE, body.getString("text"))
            assertEquals("custom/tts", body.getString("model_id")); assertEquals("zh", body.getString("language_code"))
            val save = JSONObject(next("POST", "voice-previews/pre%2F17/save").body!!.utf8())
            assertTrue(save.getString("voice_name").matches(Regex("ra_[a-f0-9]{8}")))
            s.audioReply(mp3)
            assertArrayEquals(mp3, VoiceSynthClients().synthesize(ref, "一句话", "", "", null, "", result.cloudVoiceId, 5000))
            val line = JSONObject(next("POST", "text-to-speech/stable?output_format=mp3").body!!.utf8())
            assertEquals("一句话", line.getString("text")); assertFalse(line.has("instructions"))
            s.jsonReply("""{"deleted":true,"voice_id":"stable"}"""); clients.delete(ref.provider, "stable")
            next("DELETE", "voices/stable")
            s.jsonReply(preview)
            assertEquals("", clients.design(ref, "不占云端", saveToCloud = false).cloudVoiceId)
            next("POST", "voice-previews/design?output_format=mp3")
            assertEquals(6, s.requestCount)
        }
    }

    @Test fun arbitraryHeaderInlineCloneOptionalValuesAndBoundedPolling() = runBlocking {
        val inline = parse("""{"version":2,"id":"user.inline","name":"一阶段","kind":"voice_clone",
            "auth":{"type":"header","header":"X-Partner-Key","prefix":"Sample "},
            "models":{"method":"GET","path":"/catalog","query":{"type":"tts"},"itemsPath":"/models","headers":{"Accept":"application/json"}},
            "clone":{"mode":"inline","request":{"method":"POST","path":"/voice/{model}",
            "query":{"hint":{"${'$'}var":"instruction","${'$'}omitIfEmpty":true}},
            "body":{"line":{"${'$'}var":"text"},"audio":{"${'$'}var":"refDataUrl"},"transcript":{"${'$'}var":"refTranscript","${'$'}omitIfEmpty":true},
            "attrs":[{"${'$'}var":"emotion","${'$'}omitIfEmpty":true},"ok"]},
            "response":{"mode":"json","taskIdPath":"/ticket"},"poll":{"path":"/jobs/{taskId}","intervalMs":500,"maxAttempts":2,
            "statusPath":"/status","doneValues":["ready"],"failValues":["failed"],"response":{"mode":"base64","paths":["/result"]}}}}}""")
        MockWebServer().use { s ->
            s.start(); val ref = s.ref(inline, "voice_clone")
            s.jsonReply("""{"models":[{"id":"a"},{"id":"a"},{"id":"b"}]}""")
            assertEquals(listOf("a", "b"), VoiceTemplateClient(ref.provider, "", 5000).models())
            assertEquals("application/json",s.wire("GET","/v1/catalog?type=tts").headers["Accept"])
            s.jsonReply("""{"ticket":"t7","status":"pending"}"""); s.jsonReply("""{"status":"processing"}""")
            s.jsonReply("""{"status":"ready","result":"$encoded"}""")
            val result = VoiceSynthClients().synthesize(ref, "你好", "", "", mp3, "", "", 5000)
            assertArrayEquals(mp3, result)
            val post = s.wire("POST", "/v1/voice/custom%2Ftts")
            assertEquals("Sample fixture", post.headers["X-Partner-Key"]); assertNull(post.headers["Authorization"])
            val body = JSONObject(post.body!!.utf8())
            assertFalse(body.has("transcript")); assertEquals("你好", body.getString("line"))
            assertEquals("data:audio/mpeg;base64,$encoded", body.getString("audio")); assertEquals("[\"ok\"]",body.getJSONArray("attrs").toString())
            repeat(2) { assertEquals("Sample fixture",s.wire("GET", "/v1/jobs/t7").headers["X-Partner-Key"]) }
            assertEquals(4,s.requestCount)
        }
    }

    @Test fun mossOldAndNewHostsKeepLocalAndCloudPayloadsSeparateAndDownloadWithoutCredentials() = runBlocking {
        val defaults = VoiceSynthPlatforms.DESIGN_TEMPLATES.single { it.id == "moss_vd" }
        assertEquals("https://api.moss.cn/v1", defaults.baseUrl)
        MockWebServer().use { s ->
            s.start()
            for (host in listOf("api.moss.cn", "api.mosi.cn")) {
                val official = AiProvider("p", "MOSSLAND", "https://$host/v1/", "fixture", kind = "voice_design")
                val id = "moss-voice-design-2.0-2026-11-05"
                val t = requireNotNull(VoiceSynthPlatforms.resolve(official, id))
                assertTrue(t.cloud); assertFalse(t.isRelay); assertFalse(t.supportsCloudDelete)
                val ref = ModelRef(AiModelEntry("m", "p", "MOSS", id, timeoutMs = 5000),
                    official.copy(baseUrl = s.url("/v1").toString(), voiceProtocol = t.id))
                val url = "https://cdn.public-storage.example/sample.mp3?signature=fixture"
                s.jsonReply("""{"voice_id":"v1","url":"$url"}"""); s.audioReply(mp3)
                val result = VoiceDesignClients().design(ref,"平稳低沉",saveToCloud = true, download = { req, idle ->
                    assertEquals(url,req.url.toString()); assertEquals("GET",req.method); assertEquals(0,req.headers.size)
                    VoiceHttp.fetch(req.newBuilder().url(s.url("/sample.mp3?signature=fixture")), idle)
                })
                assertArrayEquals(mp3, result.audioBytes); assertEquals("v1",result.cloudVoiceId); assertEquals(SAMPLE,result.refTranscript)
                val create = JSONObject(s.wire("POST", "/v1/audio/voice/generations").body!!.utf8())
                assertEquals("url",create.getString("delivery_method")); assertTrue(create.getBoolean("create_voice"))
                assertEquals(48000,create.getInt("sample_rate")); assertEquals(id,create.getString("model"))
                val get = s.wire("GET", "/sample.mp3?signature=fixture")
                for (key in listOf("Authorization", "Cookie", "xi-api-key", "x-api-key")) assertNull(get.headers[key])
                s.audioReply(mp3)
                assertArrayEquals(mp3, VoiceSynthClients().synthesize(ref,"你好", "坚定", "慢一点",null,"",result.cloudVoiceId,5000))
                val line = JSONObject(s.wire("POST", "/v1/audio/speech").body!!.utf8())
                assertEquals("moss-tts-2.0-flash-preview",line.getString("model")); assertEquals("v1",line.getString("voice_id"))
                assertEquals("Chinese",line.getString("language")); assertEquals("你好",line.getString("input"))
                assertEquals("audio",line.getString("delivery_method")); assertEquals("mp3",line.getString("response_format")); assertEquals(6,line.length())
                assertFalse(line.has("instruction")); s.audioReply(mp3)
                val local = VoiceDesignClients().design(ref,"自然中文",saveToCloud = false)
                assertEquals("",local.cloudVoiceId); assertArrayEquals(mp3,local.audioBytes)
                val body = JSONObject(s.wire("POST", "/v1/audio/voice/generations").body!!.utf8())
                assertEquals("audio", body.getString("delivery_method")); assertFalse(body.has("create_voice"))
            }
            assertEquals(8,s.requestCount)
        }
    }

    @Test fun relaysClassifyAuthAndMissingCatalogSeparatelyWhileOfficialProbesStayReadOnly() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            for ((protocol,path) in listOf("fish_vc" to "/v1", "fish_compat" to "/compat/v1")) {
                val official = AiProvider("p", "fish", "https://api.fish.audio$path", "fixture", kind="voice_clone", voiceProtocol = protocol)
                val target = requireNotNull(VoiceSynthPlatforms.resolve(official))
                assertFalse(target.isRelay); assertNull(VoiceSynthPlatforms.resolve(official, "relay/s3"))
                val req = with(VoiceSynthPlatforms) { official.officialProbe(target.id).build() }
                assertEquals("https://api.fish.audio/apikey/self",req.url.toString()); assertEquals("GET",req.method)
                val relay = official.copy(baseUrl = s.url("/proxy").toString())
                assertTrue(requireNotNull(VoiceSynthPlatforms.resolve(relay,"relay/s3")).isRelay)
                for (bad in listOf("", " ", "换名", "a\nb")) assertNull(VoiceSynthPlatforms.resolve(relay,bad))
                for (code in listOf(401,403,404,405,429,200)) {
                    s.jsonReply("{}",code)
                    val result = VoiceSynthPlatforms.probeProvider(relay,"relay/s3",5000)
                    val call = s.wire("GET","/proxy$path/models")
                    assertEquals("Bearer fixture",call.headers["Authorization"])
                    assertEquals(code in setOf(404,405,200),result.ok)
                    if (code == 401 || code == 403) assertEquals(AiModelTestCategory.AUTH,result.category)
                    if (code == 404 || code == 405) assertTrue("中转站未提供模型查询端点" in result.message && "未验证合成" in result.message)
                }
            }
            val p = AiProvider("provider", "百炼", "https://dashscope.aliyuncs.com/api/v1", "fixture", kind="voice_design")
            val request = with(VoiceSynthPlatforms) { p.officialProbe(requireNotNull(resolve(p)).id).build() }
            val data = Buffer().also { requireNotNull(request.body).writeTo(it) }
            val list = JSONObject(data.readUtf8()).getJSONObject("input")
            assertEquals("list_voice", list.getString("action")); assertEquals(0,list.getInt("page_index")); assertEquals(1,list.getInt("page_size"))
            assertEquals(12,s.requestCount)
        }
    }

    @Test fun downloadRejectsPrivateHostsAndContentExceedingTwentyMiB() {
        for (host in listOf("127.0.0.1", "[::1]", "[fc00::1]", "169.254.1.2", "172.20.0.9", "100.80.0.1", "localhost", "10.0.0.2"))
            assertTrue(host, runCatching { VoiceHttp.downloadUrl("https://$host/voice.mp3") }.isFailure)
        for (url in listOf("http://public.example/a", "https://user:pass@public.example/a", "https://public.example/a#f", "file:///sample"))
            assertTrue(url, runCatching { VoiceHttp.downloadUrl(url) }.isFailure)
        val stream = object : java.io.InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int) = len
        }
        assertTrue(assertThrows(VoiceFailure::class.java) { VoiceHttp.readDownload(stream) }.message.orEmpty().contains("20 MiB"))
    }
}
