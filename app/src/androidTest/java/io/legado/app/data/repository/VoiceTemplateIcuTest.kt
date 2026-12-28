package io.legado.app.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Use Android's java.util.regex (ICU), not the host JDK's more permissive parser. */
@RunWith(AndroidJUnit4::class)
class VoiceTemplateIcuTest {
    @Test fun importPreviewSaveAndCloudRoutesOnDevice() {
        val source = """{
            "version":2,"id":"user.preview","name":"预览保存","kind":"voice_design","auth":"xi-api-key",
            "models":{"method":"GET","path":"/v1/models"},
            "design":{
                "create":{"method":"POST","path":"/v1/voice-previews/design",
                    "body":{"voice_description":{"${'$'}var":"instruction"}},
                    "response":{"mode":"json","previewIdPath":"/previews/0/generated_voice_id"}},
                "save":{"method":"POST","path":"/v1/voice-previews/{previewId}/save","body":{},
                    "response":{"mode":"json","voiceIdPath":"/voice_id"}}
            },
            "synthCloud":{"method":"POST","path":"/v1/text-to-speech/{voiceId}",
                "body":{"text":{"${'$'}var":"text"}},"response":{"mode":"raw"}}
        }"""
        val template = VoiceTemplate.parse(source.encodeToByteArray())
        assertTrue(template.supportsCloudSynth)
        assertEquals(template, VoiceTemplate.parse(template.source.encodeToByteArray()))
    }

    @Test fun importV1WithSharedKeyValidationOnDevice() {
        val source = """{
            "version":1,"id":"user.simple","name":"固定路径","kind":"voice_design","auth":"none",
            "request":{"method":"POST","path":"/voice/design","headers":{},"body":{
                "model":{"${'$'}var":"model"},"text":{"${'$'}var":"text"},"prompt":{"${'$'}var":"instruction"}
            }},"response":{"mode":"raw","paths":[]}
        }"""
        assertEquals("/voice/design", VoiceTemplate.parse(source.encodeToByteArray()).path)
    }
}
