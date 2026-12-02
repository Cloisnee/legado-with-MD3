package io.legado.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterLabelsTest {
    @Test fun `volume and special pages do not consume chapter numbers`() {
        val resolved = ChapterLabels.resolveBook(listOf(
            ChapterLabels.ChapterInput(0, "第一卷 风起", isVolume = true),
            ChapterLabels.ChapterInput(1, "序章 雪夜"),
            ChapterLabels.ChapterInput(2, "盛夏"),
            ChapterLabels.ChapterInput(3, "雨夜"),
        ))
        assertEquals("第一卷", resolved.getValue(0).shortLabel)
        assertEquals("第一卷 风起", resolved.getValue(0).fullTitle)
        assertEquals("序章", resolved.getValue(1).shortLabel)
        assertEquals("序章 雪夜", resolved.getValue(1).fullTitle)
        assertEquals("第1章", resolved.getValue(2).shortLabel)
        assertEquals("第1章 盛夏", resolved.getValue(2).fullTitle)
        assertEquals("第2章 雨夜", resolved.getValue(3).fullTitle)
    }

    @Test fun `explicit numbers set the sequence and gaps continue from the last number`() {
        val resolved = ChapterLabels.resolveBook(listOf(
            ChapterLabels.ChapterInput(0, "第一章 初见"),
            ChapterLabels.ChapterInput(1, "无题"),
            ChapterLabels.ChapterInput(2, "第五章 重逢"),
            ChapterLabels.ChapterInput(3, "余波"),
            ChapterLabels.ChapterInput(4, "番外1 后日谈"),
        ))
        assertEquals("第一章", resolved.getValue(0).shortLabel)
        assertEquals("第2章 无题", resolved.getValue(1).fullTitle)
        assertEquals("第五章", resolved.getValue(2).shortLabel)
        assertEquals("第6章 余波", resolved.getValue(3).fullTitle)
        assertEquals("番外1", resolved.getValue(4).shortLabel)
    }

    @Test fun `pure decimal headings are normalized and years are not numbers`() {
        val resolved = ChapterLabels.resolveBook(listOf(
            ChapterLabels.ChapterInput(0, "3. 归途"),
            ChapterLabels.ChapterInput(1, "2077年的夏天"),
            ChapterLabels.ChapterInput(2, "4、新的开始"),
        ))
        assertEquals("第3章 归途", resolved.getValue(0).fullTitle)
        assertEquals("第3章", resolved.getValue(0).shortLabel)
        assertEquals("第4章 2077年的夏天", resolved.getValue(1).fullTitle)
        assertEquals("第4章", resolved.getValue(2).shortLabel)
        assertEquals("第4章 新的开始", resolved.getValue(2).fullTitle)
    }

    @Test fun `fallback and passerby suffix use the resolved short label`() {
        assertEquals("第5章", ChapterLabels.of("盛夏", 4))
        assertEquals("第12章", ChapterLabels.of("第12章 雨夜", 11))
        assertEquals("门卫【第1章】", ChapterLabels.passerbyName("门卫", "第1章"))
        assertEquals("门卫【序章】", ChapterLabels.passerbyName("门卫", "序章"))
        assertEquals("门卫【番外1】", ChapterLabels.passerbyName("门卫【番外1】", "第9章"))
        assertTrue(ChapterLabels.hasPasserbySuffix("门卫【序章】"))
        assertFalse(ChapterLabels.hasPasserbySuffix("门卫"))
        assertEquals("门卫", ChapterLabels.stripPasserbySuffix("门卫【番外1】"))
        assertEquals("门卫", ChapterLabels.stripPasserbySuffix("门卫"))
    }
}
