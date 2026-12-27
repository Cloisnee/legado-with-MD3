package io.legado.app.help.readaloud.visual

import mockwebserver3.MockWebServer
import mockwebserver3.MockResponse

import com.sun.net.httpserver.HttpServer
import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiProvider
import io.legado.app.help.readaloud.analysis.ModelAttempts
import io.legado.app.help.readaloud.analysis.ModelFailure
import io.legado.app.help.readaloud.analysis.FailureKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

private val TEST_PNG_1X1 = java.util.Base64.getDecoder().decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
)

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class ImageSynthClientsTest {
    private data class Hit(val path:String,val method:String,val headers:Map<String,String>,val bytes:ByteArray)
    private class Fixture(var answer:(Hit)->Pair<Int,String>) : AutoCloseable {
        val hits=CopyOnWriteArrayList<Hit>()
        private val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0).apply {
            createContext("/") { exchange ->
                val hit=Hit(exchange.requestURI.path,exchange.requestMethod,
                    exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") },
                    exchange.requestBody.use { it.readBytes() })
                hits+=hit
                val (code,text)=answer(hit)
                val bytes=if(hit.path=="/v1/download") TEST_PNG_1X1 else text.toByteArray()
                exchange.responseHeaders.add("Content-Type","application/json")
                try { exchange.sendResponseHeaders(code,bytes.size.toLong());exchange.responseBody.use { it.write(bytes) } }
                catch (_:Exception) { exchange.close() }
            }
            start()
        }
        val base="http://127.0.0.1:${server.address.port}/v1"
        fun provider(platform:String="openai_image",secret:String="fixture-secret")=
            AiProvider("p","fixture",base,secret,platform=platform,kind="image",supportsImg2Img=true)
        fun model()=AiModelEntry("m","p","fixture","fixture-image",timeoutMs=60_000)
        override fun close()=server.stop(0)
    }
    private val png=TEST_PNG_1X1
    private fun b64(bytes:ByteArray)=java.util.Base64.getEncoder().encodeToString(bytes)
    private fun imgJson(bytes:ByteArray=png)="""{"data":[{"b64_json":"${b64(bytes)}"}]}"""
    private fun json(hit:Hit)=Json.parseToJsonElement(hit.bytes.decodeToString()).jsonObject

    @Test fun agnesUsesExtraBodyForTextAndImageAndSupportsB64AndAnonymousUrl()=runBlocking {
        Fixture({ hit -> when {
            hit.path=="/v1/images/generations" && hit.headers["authorization"]=="Bearer fixture-secret" ->
                if(hit.bytes.decodeToString().contains("SECOND")) {
                    val url="http://${hit.headers["host"]}/v1/download"
                    200 to """{"data":[{"url":"$url"}]}"""
                } else 200 to imgJson()
            hit.path=="/v1/download" -> 200 to "downloaded image"
            else -> 404 to "{}"
        } }).use { f ->
            val client=ImageSynthClients();val provider=f.provider("agnes_image")
            val text=client.synthesize(provider,f.model(),ImageGenRequest("portrait"))
            assertArrayEquals(png,text.bytes)
            val request=json(f.hits.first { it.path.endsWith("generations") })
            assertFalse("top-level response_format", "response_format" in request)
            assertFalse("top-level image", "image" in request)
            assertEquals("url",request.getValue("extra_body").jsonObject.getValue("response_format").jsonPrimitive.content)

            val ref=client.synthesize(provider,f.model(),ImageGenRequest("SECOND portrait",referenceImages=listOf(byteArrayOf(1,2,3))))
            assertArrayEquals(png,ref.bytes)
            assertEquals(1,ref.refsUsed)
            val genHits=f.hits.filter { it.path.endsWith("generations") }
            val imageRequest=json(genHits.last()).getValue("extra_body").jsonObject
            assertTrue(imageRequest.getValue("image").jsonArray.single().jsonPrimitive.content.startsWith("data:image/jpeg;base64,"))
            assertFalse("reference image escaped extra_body", "image" in json(genHits.last()))
            val download=f.hits.single { it.path.endsWith("download") }
            assertFalse("credentials must not reach generated URLs",download.headers.containsKey("authorization"))
        }
    }

    @Test fun geminiNativeUsesGenerateContentAndInlineReferenceImage()=runBlocking {
        Fixture({ hit -> if(hit.path.contains("generateContent")) 200 to
            """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"image/png","data":"${b64(png)}"}}]}}]}"""
        else 404 to "{}" }).use { f ->
            val result=ImageSynthClients().synthesize(f.provider("gemini_image"),f.model(),ImageGenRequest("same face",aspect="9:16",referenceImages=listOf(byteArrayOf(4,5))))
            assertArrayEquals(png,result.bytes)
            val hit=f.hits.single();val request=json(hit)
            assertTrue(hit.path.endsWith(":generateContent"))
            assertEquals("fixture-secret",hit.headers["x-goog-api-key"])
            assertEquals("IMAGE",request.getValue("generationConfig").jsonObject.getValue("responseModalities").jsonArray.first().jsonPrimitive.content)
            val parts=request.getValue("contents").jsonArray.first().jsonObject.getValue("parts").jsonArray
            assertTrue(parts.any { it.jsonObject.containsKey("inlineData") })
            assertEquals("参考图1：", parts.first().jsonObject.getValue("text").jsonPrimitive.content)
        }
    }

    @Test fun openAiEdits404LearnsExtraBodyRouteForNextRequest()=runBlocking {
        Fixture({ hit -> when {
            hit.path.endsWith("/images/edits")->404 to """{"error":{"message":"not supported"}}"""
            hit.path.endsWith("/images/generations") && "extra_body" in json(hit) -> 200 to imgJson()
            hit.path.endsWith("/images/generations") -> 422 to """{"error":{"message":"unknown field: image"}}"""
            else->404 to "{}"
        } }).use { f ->
            val client=ImageSynthClients();val provider=f.provider()
            val input=ImageGenRequest("keep same character",referenceImages=listOf(byteArrayOf(1,2,3)))
            assertArrayEquals(png,client.synthesize(provider,f.model(),input).bytes)
            val first=f.hits.toList()
            assertTrue(first.first().path.endsWith("/images/edits"))
            val gen=json(first.last())
            assertTrue(gen.getValue("extra_body").jsonObject.getValue("image").jsonArray.isNotEmpty())
            f.hits.clear()
            assertArrayEquals(png,client.synthesize(provider,f.model(),input).bytes)
            assertEquals(1,f.hits.size)
            assertTrue(f.hits.single().path.endsWith("/images/generations"))
        }
    }

    @Test fun generations404FallsBackToChatImageDataUri()=runBlocking {
        Fixture({ hit -> if(hit.path.endsWith("/images/generations")) 404 to "{}" else
            200 to """{"choices":[{"message":{"content":"result data:image/png;base64,${b64(png)}"}}]}""" }).use { f ->
            val result=ImageSynthClients().synthesize(f.provider(),f.model(),ImageGenRequest("render"))
            assertArrayEquals(png,result.bytes)
            assertEquals(listOf("/v1/images/generations","/v1/chat/completions"),f.hits.map{it.path})
        }
    }

    @Test fun unsupportedImageEditFallsBackToTextAndProviderKeyNeverLeaks()=runBlocking {
        Fixture({ hit -> when {
            hit.path.endsWith("/images/edits")->404 to "{}"
            hit.path.endsWith("/images/generations")->404 to "{}"
            hit.path.endsWith("/chat/completions") && hit.bytes.decodeToString().contains("image_url")->404 to "{}"
            hit.path.endsWith("/chat/completions")->200 to imgJson()
            else->404 to "{}"
        } }).use { f ->
            val result=ImageSynthClients().synthesize(f.provider(),f.model(),ImageGenRequest("text-only fallback",referenceImages=listOf(byteArrayOf(8,9))))
            assertArrayEquals(png,result.bytes)
            assertEquals(0,result.refsUsed)
            assertTrue(f.hits.last().path.endsWith("/chat/completions"))
        }
        Fixture({ 401 to """{"error":{"message":"invalid fixture-secret"}}""" }).use { f ->
            val error=runCatching { ImageSynthClients().synthesize(f.provider(),f.model(),ImageGenRequest("x")) }.exceptionOrNull()
            assertNotNull(error)
            assertFalse(error.toString().contains("fixture-secret"))
        }
    }

    @Test fun geminiPairsEachLabelWithItsActualImage() = runBlocking {
        Fixture({ 200 to """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"image/png","data":"${b64(png)}"}}]}}]}""" }).use { f ->
            val refs = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4))
            val labels = listOf("参考图1（宫理）：", "参考图2（池昕）：")
            val bindings = listOf("宫理（银发）", "池昕（蓝眼）")
            val result = ImageSynthClients().synthesize(f.provider("gemini_image"), f.model(),
                ImageGenRequest("构图", referenceImages = refs, referenceLabels = labels, referenceBindings = bindings))
            val parts = json(f.hits.single()).getValue("contents").jsonArray.first().jsonObject.getValue("parts").jsonArray
            assertEquals(2, result.refsUsed)
            assertEquals(5, parts.size)
            for (i in refs.indices) {
                assertEquals("参考图${i + 1} = ${bindings[i]}", parts[2*i].jsonObject.getValue("text").jsonPrimitive.content)
                assertEquals(b64(refs[i]), parts[2*i+1].jsonObject.getValue("inlineData").jsonObject.getValue("data").jsonPrimitive.content)
            }
        }
    }

    @Test fun singleReferenceRouteRenumbersAcceptedImageAndNamesOmittedActors() = runBlocking {
        Fixture({ hit -> if (hit.path.endsWith("/images/generations")) 200 to imgJson() else 404 to "{}" }).use { f ->
            val request = ImageGenRequest("三人同框", referenceImages = listOf(byteArrayOf(1), byteArrayOf(2)),
                referenceBindings = listOf("乙方（白发）", "丙方（兽形）"),
                referenceKinds = listOf("human", "nonhuman"),
                unreferencedDescriptions = listOf("甲方（黑衣）"))
            val result = ImageSynthClients().synthesize(f.provider("siliconflow_image"),
                f.model().copy(modelId = "Qwen/Qwen-Image-Edit"), request)
            assertEquals(1, result.refsUsed)
            assertEquals("1", result.referenceLimit)
            val body = json(f.hits.single())
            val images = body.getValue("images").jsonArray
            assertEquals(1, images.size)
            assertEquals(setOf("url"), images.single().jsonObject.keys)
            assertTrue(images.single().jsonObject.getValue("url").jsonPrimitive.content.startsWith("data:image/jpeg;base64,"))
            val prompt = body.getValue("prompt").jsonPrimitive.content
            assertTrue(prompt, "参考图1 = 乙方（白发）" in prompt)
            assertFalse(prompt, "参考图2" in prompt)
            assertTrue(prompt, "无参考图角色：甲方（黑衣）；丙方（兽形）" in prompt)
            assertTrue(prompt, "人物五官、脸型与发色" in prompt)
        }
    }

    @Test fun siliconFlowUsesOnlyDocumentedModelReferenceCapacity() = runBlocking {
        Fixture({ hit -> if (hit.path.endsWith("/images/generations")) 200 to imgJson() else 404 to "{}" }).use { f ->
            val client = ImageSynthClients()
            val refs = List(5) { byteArrayOf(it.toByte()) }
            val cases = listOf(
                "Qwen/Qwen-Image-Edit" to (1 to "1"),
                "Qwen/Qwen-Image-Edit-2509" to (3 to "3"),
                "SenseNova/SenseNova-U1.6-8B-MoT" to (4 to "4"),
                "unlisted/edit-model" to (5 to "未知"),
            )
            for ((modelId, expected) in cases) {
                val result = client.synthesize(f.provider("siliconflow_image").copy(supportsImg2Img = false),
                    f.model().copy(modelId = modelId), ImageGenRequest("编辑", referenceImages = refs))
                assertEquals(modelId, expected.first, result.refsUsed)
                assertEquals(modelId, expected.second, result.referenceLimit)
                val body = json(f.hits.last()).getValue("images").jsonArray
                assertEquals(modelId, expected.first, body.size)
                assertTrue(body.all { it.jsonObject.keys == setOf("url") })
            }
        }
    }

    @Test fun senseNovaTextAndReferenceNeverNeedMultipart() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val provider = AiProvider("sense", "商汤", server.url("/v1").toString(), "fixture",
                platform = "sensenova_image", kind = "image", supportsImg2Img = true)
            val client = ImageSynthClients()
            for (edit in listOf(false, true)) {
                server.enqueue(MockResponse.Builder().body(imgJson()).build())
                val input = ImageGenRequest("基准图", referenceImages = if (edit) listOf(png) else emptyList())
                val result = client.synthesize(provider, AiModelEntry("m", "sense", "U1.5", "image"), input)
                val request = server.takeRequest()
                assertEquals(if (edit) "/v1/images/edits" else "/v1/images/generations", request.target)
                val obj = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                assertEquals(false, obj.getValue("watermark").jsonPrimitive.boolean)
                assertEquals("url", obj.getValue("response_format").jsonPrimitive.content)
                if (edit) {
                    assertEquals("openai_edits_json_objs", result.routeUsed)
                    assertEquals("data:image/jpeg;base64,${b64(png)}",
                        obj.getValue("images").jsonArray.single().jsonObject.getValue("image_url").jsonPrimitive.content)
                }
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun learnsEachOfEightReferenceRoutesAndSkipsFurtherProbes() = runBlocking {
        val routes = listOf("openai_edits_json_objs", "openai_edits", "openai_edits_array", "openai_edits_json_strs",
            "openai_top", "openai_extra", "openai_init_image", "openai_chat_ref")
        for ((i, route) in routes.withIndex()) {
            MockWebServer().use { server ->
                server.start()
                val provider = AiProvider("p", "兼容", server.url("/v1").toString(), "fixture", kind = "image", supportsImg2Img = true)
                val client = ImageSynthClients()
                repeat(i) { server.enqueue(MockResponse.Builder().code(if (it % 2 == 0) 400 else 415).body("""{"error":{"message":"unsupported parameter: images"}}""").build()) }
                repeat(2) {
                    server.enqueue(MockResponse.Builder().body(imgJson()).build())
                    assertEquals(route, client.synthesize(provider, AiModelEntry("m", "p", "编辑", "image"),
                        ImageGenRequest("同一人物", referenceImages = listOf(png))).routeUsed)
                }
                assertEquals(i + 2, server.requestCount)
                repeat(i) { server.takeRequest() }
                repeat(2) {
                    val body = server.takeRequest().body!!.utf8()
                    val field = listOf("\"images\"", "name=\"image\"", "name=\"image[]\"", "\"image\":[", "\"image\":[",
                        "extra_body", "init_image", "messages")[i]
                    assertTrue("$route requires $field", field in body)
                }
            }
        }
    }

    @Test fun generationDenialsAndUncertainTaskSubmissionsNeverNegotiateOrRetry() = runBlocking {
        for ((status, payload, platform) in listOf(
            Triple(400, """{"error":{"code":"content_policy_violation","message":"rejected image_size"}}""", "sensenova_image"),
            Triple(400, "{}", "sensenova_image"),
            Triple(200, """{"error":{"code":"permission_denied"}}""", "sensenova_image"),
            Triple(200, """{"output":{"error":{"code":"insufficient_quota"}}}""", "dashscope_wanx"),
            Triple(503, "{}", "dashscope_wanx"), Triple(200, "{}", "dashscope_wanx"), Triple(200, "<html>", "dashscope_wanx"),
        )) Fixture({ status to payload }).use { f ->
            val attempts = ModelAttempts(2, 1)
            val client = ImageSynthClients()
            val result = runCatching { attempts.run {
                client.synthesize(f.provider(platform), f.model(), ImageGenRequest("窗外", referenceImages = listOf(png)))
            } }
            assertEquals(FailureKind.TERMINAL, (result.exceptionOrNull() as ModelFailure).kind)
            assertEquals(1, f.hits.size); assertEquals(0, attempts.repeats)
        }
    }

    @Test fun asyncJobsSeparateBooksAndRetryOnlyTheSameDownloadOnBadBytesOrHttp503() = runBlocking {
        var submitted = 0
        var downloads = 0
        var base = ""
        Fixture({ hit -> when {
            hit.method == "POST" -> 200 to """{"output":{"task_id":"job${++submitted}"}}"""
            "/tasks/" in hit.path -> 200 to """{"output":{"task_status":"SUCCEEDED","results":[{"url":"$base/lost"}]}}"""
            else -> (if (++downloads == 1) 503 else 200) to "bad data"
        } }).use { f ->
            base = f.base
            val client = ImageSynthClients()
            val request = ImageGenRequest("同一画面", taskLabel = "镜1·行1-3", taskKey = "A|0|shot|1")
            suspend fun attempt(r: ImageGenRequest) = client.synthesize(f.provider("dashscope_wanx"), f.model(), r)
            val ledger = ModelAttempts(2, 1)
            assertTrue(runCatching { ledger.run { attempt(request) } }.isFailure)
            assertEquals(1, ledger.respFails); assertEquals(2, ledger.validFails); assertEquals(2, ledger.repeats)
            assertTrue(runCatching { attempt(request.copy(taskKey = "B|0|shot|1")) }.isFailure)
            assertEquals(2, submitted)
            assertEquals(listOf("job1", "job1", "job1", "job2"), f.hits.filter { "/tasks/" in it.path }.map { it.path.substringAfterLast('/') })
            assertTrue(f.hits.filter { it.path.endsWith("lost") }.all { "authorization" !in it.headers })
        }
    }

    @Test fun imageHttpErrorsKeepOnlySafeStepCodeAndRequestNumber() = runBlocking {
        Fixture({ 403 to """{"error":{"code":"AccessDenied","message":"private-echo fixture-secret"},"requestId":"r-403"}""" }).use { f ->
            val failure = runCatching {
                ImageSynthClients().synthesize(f.provider(), f.model(), ImageGenRequest("private-echo"))
            }.exceptionOrNull() as ModelFailure
            assertEquals(FailureKind.TERMINAL, failure.kind); assertEquals(403, failure.statusCode)
            assertEquals("生图 POST · HTTP 403 · code=AccessDenied · message=鉴权或权限不足 · request_id=r-403", failure.message)
            assertEquals(1, f.hits.size)
        }
    }

    @Test fun arrayCapabilityMatrixAlwaysBindsOnlyTheImagesActuallySent() = runBlocking {
        Fixture({ 200 to imgJson() }).use { f ->
            var limit: Int? = null
            val client = ImageSynthClients { route, model ->
                assertEquals("siliconflow_image", route); assertEquals("fixture-image", model); limit
            }
            for (n in listOf(1,2,3,5)) for (cap in listOf(0,1,2,5,null)) {
                limit = cap
                val refs = List(n) { byteArrayOf((it+1).toByte()) }
                val people = List(n) { "角色${it+1}（白衣）" }
                val output = client.synthesize(f.provider("siliconflow_image"), f.model(),
                    ImageGenRequest("同框", referenceImages = refs, referenceBindings = people))
                val expected = minOf(n, cap ?: n)
                assertEquals(expected, output.refsUsed); assertEquals(cap?.toString() ?: "未知", output.referenceLimit)
                assertEquals("未知", output.serverReferenceCount)
                val body = json(f.hits.last())
                val actual = body["images"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("url").jsonPrimitive.content }
                assertEquals(refs.take(expected).map { "data:image/jpeg;base64,${b64(it)}" }, actual)
                val prompt = body.getValue("prompt").jsonPrimitive.content
                people.forEachIndexed { i, name ->
                    assertTrue(name in prompt); assertEquals(i < expected, "参考图${i+1} = $name" in prompt)
                }
            }
            assertEquals(20,f.hits.size)
        }
    }

    @Test fun fallbackRecomputesBindingsAfterChangingFromArrayToOneImage() = runBlocking {
        Fixture({ hit -> if (hit.path.endsWith("generations") && "init_image" in json(hit)) 200 to imgJson() else 415 to "{}" }).use { f ->
            val people = listOf("林溪", "小雨", "小鱼")
            val req = ImageGenRequest("街道",referenceImages=List(3) { byteArrayOf(it.toByte()) },referenceBindings=people)
            val output = ImageSynthClients().synthesize(f.provider(),f.model(),req)
            assertEquals(7,f.hits.size); assertEquals(1,output.refsUsed); assertEquals("1",output.referenceLimit)
            val first = json(f.hits.first()); val last = json(f.hits.last())
            assertEquals(3,first.getValue("images").jsonArray.size)
            assertTrue("参考图3 = 小鱼" in first.getValue("prompt").jsonPrimitive.content)
            assertEquals(first.getValue("images").jsonArray.first().jsonObject.getValue("image_url"), last.getValue("init_image"))
            val prompt = last.getValue("prompt").jsonPrimitive.content
            assertTrue("参考图1 = 林溪" in prompt && "无参考图角色：小雨；小鱼" in prompt); assertFalse("参考图2" in prompt)
        }
    }
}
