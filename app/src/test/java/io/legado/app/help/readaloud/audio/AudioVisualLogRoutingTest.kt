package io.legado.app.help.readaloud.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AudioVisualLogRoutingTest {
    private fun source(path: String): String {
        var root:File?=File(System.getProperty("user.dir")).absoluteFile
        while(root!=null&&!File(root,"app/src/main/java/$path").isFile) root=root.parentFile
        val repository=requireNotNull(root) { "Cannot locate production source: $path" }
        return File(repository,"app/src/main/java/$path").readText()
    }

    @Test fun soundEffectAndWordnetOwnersNeverWriteToAudioCacheCategory() {
        val files = listOf(
            "io/legado/app/help/readaloud/audio/AudioChapterPrelude.kt",
            "io/legado/app/help/readaloud/audio/AudioBuiltinSfxRules.kt",
            "io/legado/app/help/readaloud/audio/AudioRuleEngine.kt",
            "io/legado/app/help/readaloud/audio/AudioNetStore.kt",
            "io/legado/app/help/readaloud/audio/CloudWordnetReceiptWatcher.kt",
            "io/legado/app/ui/ttssrv/AiModelManageScreen.kt",
        )
        files.forEach { path ->
            val text = source(path)
            assertFalse("$path writes to AUDIO", Regex("AppLog\\.putAudio\\s*\\(").containsMatchIn(text))
        }
        listOf(files[0],files[1],files[2],files[3],files[4]).forEach { path ->
            assertTrue("$path lacks AUDIO_VISUAL routing", "AppLog.putAudioVisual(" in source(path))
        }
        val http = source("io/legado/app/service/HttpReadAloudService.kt")
        val audioCalls = Regex("AppLog\\.putAudio\\s*\\(\\s*\\\"([^\\\"]*)").findAll(http).map { it.groupValues[1] }
        assertTrue("TTS AUDIO entries must not carry visual log prefixes", audioCalls.none { it.contains("【视听·") || it.contains("音效与背景音") })
        assertTrue("visual engine-ready log must use the visual category", "AppLog.putAudioVisual(" in http && "【视听·引擎】" in http)
    }
}
