package io.legado.app.feature.characterdetail

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.help.readaloud.analysis.ChapterTextProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class ArchiveSourceSliceTest {
    private val text = "\u3000\u3000宫理醒来时，窗外雨声不断。  "
    private val row = RaEvidence("e", "b", "a", 1, 0, 0, text.length, text, RaEvidenceType.ATTRIBUTE,
        grade = "A", refsJson = "[29]")
    private val body = ChapterTextProvider.Text(0, "第一章 雨夜", listOf(CanonicalSpeechParagraph(0, text, 0)),
        "h", "", "", 0, { true }, ChapterTextProvider.CachedBody("url", "h"))

    @Test fun V37_highlightSkipsFullWidthAndAsciiWhitespace() {
        val result = archiveSourceSlice(row, "h", body)!!
        assertEquals(text, result.first)
        assertEquals(2, result.second.first)
        assertEquals("宫理醒来时，窗外雨声不断。", result.first.substring(result.second))
        assertNull(archiveSourceSlice(row, "changed", body))
        assertNull(archiveSourceSlice(row.copy(locator = "UNLOCATED"), "h", body))
        assertNull(archiveSourceSlice(row.copy(excerpt = "伪造原文"), "h", body))
    }

    @Test fun V38_realChapterAndAllLineRefsNeverUseOrdinalPlaceholders() {
        assertEquals("[第一章 雨夜·29]", evidenceReference(row, mapOf(0 to "第一章 雨夜")).label)
        assertEquals("[第1章·2-4,7,9-10]", evidenceReference(row.copy(refsJson = "[2,3,4,7,9,10]"), emptyMap()).label)
        assertEquals("[第1章·原文]", evidenceReference(row.copy(refsJson = "[]"), emptyMap()).label)
    }
}
