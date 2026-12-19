package io.legado.app.help.readaloud.visual

import com.sun.net.httpserver.HttpServer
import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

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
                val bytes=if(hit.path=="/v1/download") byteArrayOf(0x89.toByte(),0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a) else text.toByteArray()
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
    private val png=byteArrayOf(0x89.toByte(),0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a)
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
            hit.path.endsWith("/images/generations")->200 to imgJson()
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
            val result = ImageSynthClients().synthesize(f.provider("gemini_image"), f.model(),
                ImageGenRequest("构图", referenceImages = refs, referenceLabels = labels))
            val parts = json(f.hits.single()).getValue("contents").jsonArray.first().jsonObject.getValue("parts").jsonArray
            assertEquals(2, result.refsUsed)
            assertEquals(5, parts.size)
            for (i in refs.indices) {
                assertEquals(labels[i], parts[2*i].jsonObject.getValue("text").jsonPrimitive.content)
                assertEquals(b64(refs[i]), parts[2*i+1].jsonObject.getValue("inlineData").jsonObject.getValue("data").jsonPrimitive.content)
            }
        }
    }
}
