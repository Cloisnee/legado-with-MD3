package io.legado.app.help.readaloud.voice

import io.legado.app.data.repository.*
import io.legado.app.help.readaloud.playback.isUsableCacheFile
import io.legado.app.help.readaloud.analysis.AiSpeechClient.ModelRef
import kotlinx.coroutines.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.TimeUnit

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class VoiceWireR2Test {
    private fun fixture(file: String) = javaClass.getResourceAsStream("/r2/$file.json")!!.use { it.readBytes() }
    private val frame = requireNotNull(javaClass.getResourceAsStream("/r3/quiet.mp3")).use { it.readBytes() }
    private fun wav(seconds: Int = 1): ByteArray {
        val size = 16000*seconds
        return ByteBuffer.allocate(54 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".encodeToByteArray()); putInt(size+46); put("WAVEJUNK".encodeToByteArray()); putInt(1); putShort(0)
            put("fmt ".encodeToByteArray()); putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000)
            putShort(2); putShort(16); put("data".encodeToByteArray()); putInt(size)
        }.array()
    }
    private val b64 = Base64.getEncoder().encodeToString(frame)
    private fun MockWebServer.next(target: String) = requireNotNull(takeRequest(2,TimeUnit.SECONDS)).also { assertEquals(target, it.target) }
    private fun MockWebServer.reply(bytes: ByteArray) = enqueue(MockResponse.Builder().body(Buffer().write(bytes)).build())
    private fun MockWebServer.ref(id: String): ModelRef {
        val design = id.endsWith("_vd")
        val kind = if (design) "voice_design" else "voice_clone"
        val template = VoiceSynthPlatforms.templates(kind).first { it.id == id }
        val m = template.models.first()
        val p = AiProvider(id,id,template.baseUrl+"/","local-demo",kind = kind,platform = "custom")
        assertEquals(id,VoiceSynthPlatforms.resolve(p,m)?.id)
        assertNull(VoiceSynthPlatforms.resolve(p.copy(baseUrl = "https://api.fish.audio.invalid/v1"),m))
        return ModelRef(AiModelEntry(m,id,m,m,timeoutMs=0),p.copy(voiceProtocol=id,baseUrl=url(template.baseUrl.substringAfter(".com",template.baseUrl.substringAfter(".cn",template.baseUrl.substringAfter(".audio")))).toString()))
    }
    @Test fun knownRoutesAndWireRejections() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            val d = VoiceDesignClients(); val synth = VoiceSynthClients()
            val moss = s.ref("moss_vd"); val fish = s.ref("fish_compat"); val native = s.ref("fish_vc")
            val mimo = s.ref("mimo_vd"); val vc = s.ref("mimo_vc")
            s.reply(frame)
            assertEquals(SAMPLE,d.design(moss,"低沉").refTranscript)
            val wire = s.next("/v1/audio/voice/generations")
            assertEquals("POST", wire.method); assertEquals("Bearer local-demo",wire.headers["Authorization"])
            val json = JSONObject(wire.body!!.utf8())
            assertEquals(6,json.length()); assertEquals("audio",json.getString("delivery_method")); assertEquals(48000,json.getInt("sample_rate"))
            assertEquals("低沉",json.getString("instruction")); assertEquals(SAMPLE,json.getString("input")); assertEquals("mp3",json.getString("response_format"))
            assertEquals(moss.model.modelId,json.getString("model")); assertFalse(json.has("create_voice"))
            assertTrue(runCatching { d.design(moss,"") }.isFailure)
            listOf(401,403,422,429,503,200).forEach { code ->
                s.enqueue(MockResponse.Builder().code(code).body("\uFEFF {\"error\":\"private\"}").build())
                val failure = runCatching { d.design(moss,"非公开") }.exceptionOrNull()!!
                assertFalse(failure.message.orEmpty().contains("private")); assertFalse(failure.message.orEmpty().contains("非公开"))
                if (code != 200) assertTrue("HTTP $code" in failure.message.orEmpty())
                s.next("/v1/audio/voice/generations")
            }
            s.reply("""{"data":[{"id":"fish-audio/s3-pro-free"}]}""".encodeToByteArray())
            assertEquals(listOf(fish.model.modelId),VoiceHttp.catalog(fish.provider)); assertEquals("GET",s.next("/compat/v1/models").method)
            s.enqueue(MockResponse.Builder().code(401).build()); assertFalse(VoiceSynthPlatforms.probeProvider(fish.provider).ok)
            assertEquals("GET",s.next("/compat/v1/models").method)
            val wav = wav(); val data = Base64.getEncoder().encodeToString(wav)
            val fd = s.ref("fish_vd")
            s.reply("""{"candidates":[{"audio_base64":"$data","transcript":"$SAMPLE"}]}""".encodeToByteArray())
            val result = d.design(fd,"清朗"); assertEquals("",result.cloudVoiceId); assertArrayEquals(wav,result.audioBytes)
            val f = s.next("/v1/voice-design"); assertEquals("voice-design-1",f.headers["model"])
            val body = JSONObject(f.body!!.utf8()); assertEquals(4,body.length()); assertEquals("清朗",body.getString("instruction"))
            assertEquals(SAMPLE,body.getString("reference_text")); assertEquals(1,body.getInt("n")); assertEquals("zh",body.getString("language"))
            for (c in listOf("[]", """[{"audio_base64":"$data","transcript":"错误"}]""")) {
                s.reply("""{"candidates":$c}""".encodeToByteArray()); assertTrue(runCatching { d.design(fd,"清朗") }.isFailure); s.next("/v1/voice-design")
            }
            suspend fun line(r: ModelRef) = synth.synthesize(r,"纯原文","惊喜","慢",wav,result.refTranscript,"",0)
            val official = native.provider.copy(baseUrl = "https://api.fish.audio/v1")
            assertNull(VoiceSynthPlatforms.resolve(official, fish.model.modelId))
            assertNull(VoiceSynthPlatforms.resolve(official, "s3-pro-fre"))
            for (invalid in listOf(fish.model.modelId, "s3-pro-fre")) {
                val offline = VoiceHttp.Offline()
                val mismatch = withContext(offline) {
                    runCatching { line(native.copy(provider=official,model=native.model.copy(modelId=invalid))) }.exceptionOrNull()
                }
                assertTrue(mismatch is VoiceFailure)
                assertEquals("人声合成：协议或模型不匹配，请重新选择", mismatch?.message)
                assertEquals(0, offline.calls.get())
            }
            assertEquals("fish_vc", VoiceSynthPlatforms.resolve(native.provider, "fish-s3-pro")?.id)
            s.reply(frame); assertArrayEquals(frame,line(fish))
            val q = JSONObject(s.next("/compat/v1/audio/speech").body!!.utf8()); assertEquals(4,q.length()); assertEquals("mp3",q.getString("response_format"))
            assertEquals("[慢] 纯原文",q.getString("input")); assertEquals(fish.model.modelId,q.getString("model"))
            val x = q.getJSONObject("provider").getJSONObject("options").getJSONObject("fish-audio").getJSONArray("references").getJSONObject(0)
            assertEquals(data,x.getString("audio")); assertEquals(SAMPLE,x.getString("text"))
            s.enqueue(MockResponse.Builder().addHeader("Fish-Ignored-Provider-Options","references").body(Buffer().write(frame)).build())
            assertTrue(runCatching { line(fish) }.isFailure); s.next("/compat/v1/audio/speech")
            repeat(2) { s.reply("""{"choices":[{"message":{"audio":{"data":"$b64"}}}]}""".encodeToByteArray()) }
            assertArrayEquals(frame,d.design(mimo,"清朗").audioBytes); s.next("/v1/chat/completions")
            assertArrayEquals(frame,line(vc)); assertEquals("data:audio/wav;base64,$data",JSONObject(s.next("/v1/chat/completions").body!!.utf8()).getJSONObject("audio").getString("voice"))
            assertEquals(16,s.requestCount)
        }
    }
    @Test fun rejectAllTemplatesAndBindOnce() {
        val cases = JSONArray(fixture("J_模板拒绝集").decodeToString())
        assertEquals(18,cases.length())
        repeat(18) { i ->
            val item = cases.getJSONObject(i)
            val e = runCatching { VoiceTemplate.parse(item.getJSONObject("template").toString().encodeToByteArray()) }.exceptionOrNull()
            assertTrue(item.getString("id"), e?.message?.startsWith("$") == true)
            println("J03 ${item.getString("id")} rejected")
        }
        val source = fixture("01_design").decodeToString()
        for (bad in listOf(source.replaceFirst("{", "{\"version\":1,"), source.replace("\"n\": 1", "\"n\": [".plus("[".repeat(20))+"0"+"]".repeat(21))," ".repeat(262145))) {
            assertTrue(runCatching { VoiceTemplate.parse(bad.encodeToByteArray()) }.isFailure)
        }
        assertTrue(runCatching { VoiceTemplate.parse(byteArrayOf(-1)) }.isFailure)
        val t = VoiceTemplate.parse(fixture("01_design"))
        val line = "甲说：“{字}”\n{{model}}😀"
        val body = JSONObject(t.body(mapOf("model" to "X", "text" to line, "instruction" to "\"")))
        assertEquals(line,body.getString("sample")); assertEquals(false,body.get("stream")); assertEquals(1,body.get("n"))
    }
    @Test fun packagingMediaAndDownloadBoundary() = runBlocking {
        suspend fun read(text: String, mode: String="auto") = VoiceHttp.unpack(VoiceHttp.Reply(text.encodeToByteArray(),"application/json"),mode,
            listOf("/a", "/~1~0/0/audio"),0,SAMPLE)
        assertArrayEquals(frame,read("""{"a":"","/~":[{"audio":"$b64"}]}""","base64").bytes)
        assertArrayEquals(frame,read("""{"error":false,"a":"data:audio/mpeg;base64,$b64"}""","data_url").bytes)
        for (v in listOf("""{"a":1,"/~":[{"audio":"$b64"}]}""", """{"a":"$b64","success":false}""", """{"a":"data:audio/wav;base64,$b64"}""")) assertTrue(runCatching { read(v) }.isFailure)
        for (v in listOf("http://relay.example/a","https://a@relay.example/a","https://relay.example.invalid","https://127.0.0.1/","file:///a"))
            assertTrue(runCatching { read("""{"a":"$v"}""","audio_url") }.isFailure)
        assertEquals("q=1",VoiceHttp.downloadUrl("https://relay.example/x?q=1").query)
        for (ip in listOf("127.0.0.1", "::1", "10.1.2.3", "169.254.1.1", "192.168.0.2", "100.64.0.1")) assertFalse(VoiceHttp.publicAddress(java.net.InetAddress.getByName(ip)))
        assertEquals("汉".repeat(49)+"😀a",boundedInstruction("汉".repeat(49)+"😀a饱"))
        assertEquals(SHORT_SAMPLE,sampleFor(SHORT_SAMPLE.length)); assertTrue(runCatching { sampleFor(2) }.isFailure)
        (7..11).forEach { n ->
            val bytes = wav(n); val clip = VoiceRefAudioProcessor.normalize(bytes)
            assertEquals(n.toDouble(),clip.seconds,0.0); assertArrayEquals(bytes,clip.bytes)
            assertTrue(runCatching { VoiceRefAudioProcessor.normalize(bytes.copyOf(bytes.size-1)) }.isFailure)
        }
        for (h in listOf(0xf3,0xfb,0xe3)) {
            val n = if (h == 0xfb) 384 else if (h == 0xe3) 384 else 192
            val baseFrame = ByteArray(n).apply { this[0] = -1; this[1] = h.toByte(); this[2] = (if (h == 0xfb) 0x94 else 0x84).toByte() }
            val intact = ByteArray(n*3) { baseFrame[it%n] }
            val header = byteArrayOf(73,68,51,4,0,0,0,0,0,0)
            assertArrayEquals(header+intact,VoiceRefAudioProcessor.normalize(header+intact).bytes)
            ByteBuffer.wrap(intact).apply { position(if (h==0xfb) 36 else 21) }.put("Info".encodeToByteArray()).putInt(1).putInt(350)
            assertTrue(runCatching { VoiceRefAudioProcessor.normalize(intact) }.isFailure)
        }
    }
    @Test fun cloudRegionResumeNotDeployedAndReleaseEvidence() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            val client = VoiceDesignClients()
            val template = VoiceSynthPlatforms.DESIGN_TEMPLATES.first { it.id=="dashscope_vd" }
            val p = AiProvider("cloud","云端","https://space.cn-beijing.maas.aliyuncs.com/api/v1/","loopback",kind="voice_design",platform="custom")
            val name = template.models.first()
            val target = requireNotNull(VoiceSynthPlatforms.resolve(p,name))
            assertEquals(p.baseUrl.trimEnd('/'),target.base)
            assertEquals(target,VoiceSynthPlatforms.resolve(p.copy(baseUrl=target.base+CUSTOMIZE),name))
            assertNull(VoiceSynthPlatforms.resolve(p.copy(baseUrl="https://space.cn-beijing.maas.aliyuncs.com.invalid/api/v1"),name))
            val endpoint = p.copy(baseUrl=s.url("/tenant/api/v1/").toString(),voiceProtocol=target.id)
            val ref = ModelRef(AiModelEntry("a","cloud","a",name,timeoutMs=0),endpoint)
            fun command(op:String):JSONObject {
                val req=s.next("/tenant/api/v1$CUSTOMIZE")
                assertEquals("POST",req.method);assertEquals("Bearer loopback",req.headers["Authorization"])
                val body=JSONObject(req.body!!.utf8());assertEquals("voice-enrollment",body.getString("model"))
                val input=body.getJSONObject("input");assertEquals(op,input.getString("action"));assertFalse(input.has("voice"))
                if (op!="create_voice") assertEquals("test-slot",input.getString("voice_id"))
                return body
            }
            fun response(text:String,code:Int=200) = s.enqueue(MockResponse.Builder().code(code).body(text).build())
            assertTrue(runCatching { client.design(ref,"汉".repeat(501)) }.isFailure)
            assertEquals(0,s.requestCount)
            response("""{"output":{"voice_id":"test-slot"}}""")
            response("""{"output":{"status":"UNDEPLOYED"}}""")
            var slot:String?=null
            assertTrue(runCatching { client.design(ref,"汉".repeat(500)) { slot=it } }.exceptionOrNull()?.message.orEmpty().contains("未部署"))
            assertEquals("test-slot",slot)
            val create=command("create_voice")
            assertEquals(24000,create.getJSONObject("parameters").getInt("sample_rate"))
            assertEquals("mp3",create.getJSONObject("parameters").getString("response_format"))
            assertEquals("zh",create.getJSONObject("input").getJSONArray("language_hints").getString(0))
            command("query_voice")
            response("""{"output":{"status":"DEPLOYING"}}""")
            val polling = async(Dispatchers.IO) { client.design(ref,"重入",slot) }
            command("query_voice");polling.cancelAndJoin();assertTrue(polling.isCancelled)
            response("""{"output":{"status":"OK"}}""")
            val resumed=client.design(ref,"重入",slot);assertEquals(slot,resumed.cloudVoiceId);assertTrue(resumed.audioBytes.isEmpty())
            assertEquals("",resumed.refTranscript);command("query_voice")
            for ((code,body) in listOf(404 to "{}",200 to """{"success":false,"request_id":"r"}""",200 to """{"output":{"status":"FAILED"}}""",200 to "<html>")) {
                response(body,code);assertTrue(runCatching { client.delete(endpoint,requireNotNull(slot)) }.isFailure);command("delete_voice")
            }
            response("""{"code":"VoiceNotFound"}""",404);client.delete(endpoint,requireNotNull(slot));command("delete_voice")
            assertTrue(runCatching { client.delete(s.ref("fish_vd").provider,"irrelevant") }.isFailure)
            assertEquals(9,s.requestCount)
            println("A10/A11/A13 create=1 query=3 delete=5 refused=4 alreadyGone=1")
        }
    }

    @Test fun signedAudioGetIsCredentialFreeAndNeverFollowsRedirects() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            val prefix="https://dashscope-result-cn-beijing.oss-cn-beijing.aliyuncs.com"
            val url="$prefix/d/clip.mp3?sig=fixture"
            suspend fun unpack(value:String,mode:String="auto") = VoiceHttp.unpack(
                VoiceHttp.Reply("""{"output":{"audio":{"url":"$value"}}}""".encodeToByteArray(),"application/json"),mode,
                listOf("/output/audio/data","/output/audio/url"),0,SAMPLE) { request,idle ->
                    assertEquals(url,request.url.toString());assertEquals("GET",request.method);assertEquals(0,request.headers.size)
                    assertEquals(0L,idle)
                    // Only the injected transport maps this exact reviewed address to a loopback fixture.
                    VoiceHttp.fetch(request.newBuilder().url(s.url("/d/clip.mp3?sig=fixture")),idle)
                }
            s.enqueue(MockResponse.Builder().addHeader("Content-Type","audio/mpeg").body(Buffer().write(frame)).build())
            assertArrayEquals(frame,unpack(url).bytes)
            s.enqueue(MockResponse.Builder().code(302).addHeader("Location",s.url("/other").toString()).build())
            s.reply("{}".encodeToByteArray())
            assertTrue(runCatching { unpack(url,"audio_url") }.isFailure)
            assertTrue(runCatching { unpack(url,"audio_url") }.isFailure)
            for (bad in listOf(url.replace("https:","http:"),url + "#frag", url.replace(prefix,"https://localhost"), url.replace(prefix,"https://a:b@relay.example"), url.replace(prefix,"https://[::1]"))) {
                assertTrue(runCatching { unpack(bad) }.isFailure)
            }
            repeat(3) {
                val seen=s.next("/d/clip.mp3?sig=fixture");assertEquals("GET",seen.method)
                for (key in listOf("Cookie","x-api-key","Authorization","model")) assertNull(seen.headers[key])
            }
            assertEquals(3,s.requestCount)
            println("J05/J06 A12 download=3 ok=1 rejected=2 offOrigin=0 redirects=0 credentials=0")
        }
    }
    @Test fun continuousDataOutlivesIdleTimeoutWithoutRepeatingThePost() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            val ref=s.ref("moss_vd")
            val bytes = ByteArray(frame.size*9) { frame[it % frame.size] }
            s.enqueue(MockResponse.Builder().body(Buffer().write(bytes))
                .throttleBody(frame.size.toLong(),125,TimeUnit.MILLISECONDS).build())
            val started=System.nanoTime()
            val result=VoiceDesignClients().design(ref.copy(model=ref.model.copy(timeoutMs=700)),"轻声")
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started)>700)
            assertArrayEquals(bytes,result.audioBytes);assertEquals(SAMPLE,result.refTranscript)
            assertEquals("POST",s.next("/v1/audio/voice/generations").method);assertEquals(1,s.requestCount)
        }
    }
    @Test fun mimoLineChecksEveryEchoButDesignStillRejectsPunctuationChange() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            val text = "温度-5，值3.14！"
            val vc = s.ref("mimo_vc")
            val client = VoiceSynthClients()
            suspend fun send(value: Any?, root: String? = null): Result<ByteArray> {
                val audio = JSONObject().put("data", b64).put("transcript", value)
                val body = JSONObject().put("transcript", root).put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("audio",audio))))
                s.reply(body.toString().encodeToByteArray())
                return runCatching { client.synthesize(vc,text,"平静","",frame,SAMPLE,"",2000) }
            }
            for (v in listOf(null, JSONObject.NULL, "  ", text, "温度-5 值3.14")) assertArrayEquals(frame,send(v).getOrThrow())
            for (v in listOf("温度5，值3.14！", "温度-5，值314！", "温度", "！", false, 42, JSONObject(), "温度-5，值3.14错"))
                assertTrue(send(v).exceptionOrNull()?.message.orEmpty().contains("逐句合成回显"))
            assertTrue(send(text,"错误").isFailure)
            s.reply("""{"choices":[{"message":{"audio":{"data":"$b64","transcript":"$SAMPLE！"}}}]}""".encodeToByteArray())
            assertTrue(runCatching { VoiceDesignClients().design(s.ref("mimo_vd"), "轻松") }.isFailure)
            assertEquals(15,s.requestCount)
        }
    }

    @Test fun fishDirectiveOnlyTouchesWireTextOnBothRoutes() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            val synth = VoiceSynthClients()
            for (directive in listOf("[低声]\n", "高声", "", "高声")) {
                val expected = when (directive) { "" -> "正文"; "高声" -> "[高声] 正文"; else -> "[低声] 正文" }
                for (id in listOf("fish_vc", "fish_compat")) {
                    s.reply(frame)
                    assertArrayEquals(frame,synth.synthesize(s.ref(id),"正文","平静",directive,frame,SAMPLE,"",2000))
                    val wire = requireNotNull(s.takeRequest(2,TimeUnit.SECONDS)).body!!
                    if (id == "fish_vc") assertArrayEquals(MinimalMsgpackEncoder.encode(mapOf("text" to expected,
                        "references" to listOf(mapOf("audio" to frame, "text" to SAMPLE)), "format" to "mp3")), wire.toByteArray())
                    else {
                        val body = JSONObject(wire.utf8()); assertFalse(body.has("instructions")); assertEquals(expected,body.getString("input"))
                        assertEquals(SAMPLE,body.getJSONObject("provider").getJSONObject("options").getJSONObject("fish-audio").getJSONArray("references").getJSONObject(0).getString("text"))
                    }
                }
            }
            assertEquals("声".repeat(50),boundedInstruction("声".repeat(51)))
        }
    }


    @Test fun stalledReadTimesOutAndZeroIdleStillHonorsCancellation() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            fun slow() = MockResponse.Builder().body(Buffer().write(frame)).bodyDelay(1200, TimeUnit.MILLISECONDS).build()
            s.enqueue(slow()); s.enqueue(slow())
            val req = okhttp3.Request.Builder().url(s.url("/stall"))
            val failure = runCatching { VoiceHttp.fetch(req, 250) }.exceptionOrNull()
            assertTrue(failure.toString(), failure is java.io.IOException)
            s.next("/stall")
            val pending = async(Dispatchers.IO) { VoiceHttp.fetch(okhttp3.Request.Builder().url(s.url("/cancel")), 0) }
            s.next("/cancel"); delay(300); assertTrue(pending.isActive)
            pending.cancelAndJoin(); assertTrue(pending.isCancelled)
            assertEquals(2, s.requestCount)
        }
    }

    @Test fun layerThreeFramesAreCheckedInsideCacheAndBookImport() {
        val file = java.io.File.createTempFile("r3-audio-", ".mp3")
        try {
            val tone = requireNotNull(javaClass.getResourceAsStream("/r3/calibration.mp3")).use { it.readBytes() }
            for (bytes in listOf(frame, tone)) {
                assertArrayEquals(bytes, VoiceRefAudioProcessor.normalize(bytes).bytes)
                file.writeBytes(bytes); BookMedia.inspectReference(file); assertTrue(file.isUsableCacheFile())
            }
            val pseudo = ByteArray(192 * 8) { if (it % 192 < 4) frame[it % 192] else -1 }.apply {
                for (i in 3 until size step 192) this[i] = 0
            }
            // V2 stereo: 8 reservoir bits, 2 private, 12 part2_3_length, then 9 big_values.
            val tooManyPairs = frame.copyOf().apply { this[6] = 3; this[7] = 0xfe.toByte() }
            for (bytes in listOf(pseudo, tooManyPairs, frame.copyOf().apply { this[4] = 1 },
                frame.copyOf().apply { this[5] = 0x3f; this[6] = 0xfc.toByte() }, tone.copyOf(tone.size - 1))) {
                assertThrows(IllegalArgumentException::class.java) { VoiceRefAudioProcessor.normalize(bytes) }
                file.writeBytes(bytes); assertFalse(file.isUsableCacheFile())
                assertTrue(runCatching { BookMedia.inspectReference(file) }.isFailure)
            }
        } finally { file.delete() }
    }

    @Test fun deletionNeedsFinalPositiveReceiptAndPreviewCannotSwitchOwner() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            val service = VoiceDesignClients()
            val ref = s.ref("dashscope_vd")
            val id = "this-slot"
            val bodies = listOf("""{"output":{}}""", """{"request_id":"r"}""", """{"output":{"code":"DeleteFailed"}}""",
                """{"success":true,"output":{"error":{"code":"PermissionDenied"}}}""", """{"success":true,"voice_id":"other"}""",
                """{"success":"true"}""", """{"success":true,"output":{"success":false}}""") +
                listOf("PROCESSING", "DELETING", "PENDING", "FAILED").map { """{"success":true,"output":{"status":"$it"}}""" }
            for (body in bodies) {
                s.reply(body.encodeToByteArray())
                assertTrue(body, runCatching { service.delete(ref.provider, id) }.isFailure)
            }
            s.enqueue(MockResponse.Builder().code(404).body("""{"code":"VoiceNotFound","voice_id":"other"}""").build())
            assertTrue(runCatching { service.delete(ref.provider, id) }.isFailure)
            for (body in listOf("""{"success":true}""", """{"output":{"success":true,"voice_id":"$id"}}""")) {
                s.reply(body.encodeToByteArray()); service.delete(ref.provider, id)
            }
            var callbacks = 0
            for ((out, preview) in listOf("other" to id, id to "other", id to id)) {
                s.reply("""{"output":{"status":"OK","voice_id":"$out","preview_audio":{"voice_id":"$preview","data":"$b64"}}}""".encodeToByteArray())
                val result = runCatching { service.design(ref, "回环", id, onPreview = { owner, bytes ->
                    assertEquals(id, owner); assertArrayEquals(frame, bytes); callbacks++
                }) }
                assertEquals(out == id && preview == id, result.isSuccess)
            }
            assertEquals(1, callbacks); assertEquals(bodies.size + 6, s.requestCount)
        }
    }

    @Test fun oppositeDirectionsAndReplayStayInMimoAndDashscopeFieldsOnly() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            val client = VoiceSynthClients()
            for (instruction in listOf("慢慢放低声音", "大声疾呼", "", "慢慢放低声音")) {
                s.reply("""{"choices":[{"message":{"audio":{"data":"$b64"}}}]}""".encodeToByteArray())
                assertArrayEquals(frame,client.synthesize(s.ref("mimo_vc"),"别走。","平静",instruction,frame,SAMPLE,"",3000))
                val messages = JSONObject(s.next("/v1/chat/completions").body!!.utf8()).getJSONArray("messages")
                assertEquals(if (instruction.isEmpty()) 1 else 2, messages.length())
                if (instruction.isNotEmpty()) assertEquals(instruction,messages.getJSONObject(0).getString("content"))
                assertEquals("别走。",messages.getJSONObject(messages.length()-1).getString("content"))
                s.reply("""{"output":{"audio":{"data":"$b64"}}}""".encodeToByteArray())
                assertArrayEquals(frame,client.synthesize(s.ref("dashscope_vd"),"别走。","平静",instruction,null,"","fixture",3000))
                val input = JSONObject(s.next("/api/v1/services/audio/tts/SpeechSynthesizer").body!!.utf8()).getJSONObject("input")
                assertEquals("别走。", input.getString("text")); assertEquals(instruction.isNotEmpty(),input.has("instruction"))
                assertEquals(instruction,input.optString("instruction"))
            }
            assertEquals(8,s.requestCount)
        }
    }
}
