package io.legado.app.help.readaloud.cardfirst

import io.legado.app.data.repository.BookExportDestination
import io.legado.app.data.repository.ExportDirectory
import java.io.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class BookExportDestinationTest {
    private class Provider(val fault: String) : ExportDirectory {
        val calls = mutableListOf<String>()
        val existing = byteArrayOf(1,4,9)
        var name = ""
        var data: ByteArray? = null
        var pending: String? = null
        override fun children() = buildList {
            add(ExportDirectory.Child("old","archive.zip",existing.size.toLong(),true,true))
            add(ExportDirectory.Child("zero","empty.zip",0,true,true))
            data?.let { add(ExportDirectory.Child("own",name,it.size.toLong(),true,true)) }
        }
        override fun create(name: String): String {
            calls += "create"
            if (fault == "old" || fault == "zero") return fault
            this.name = name
            data = byteArrayOf()
            return "own"
        }
        override fun input(id: String): InputStream {
            assertEquals("own",id)
            calls += "read"
            return requireNotNull(data).inputStream()
        }
        override fun output(id: String): OutputStream {
            assertEquals("own",id)
            assertEquals(id,pending)
            calls += "write"
            return object : ByteArrayOutputStream() {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    super.write(b,off,len)
                    if (fault == "interrupt" || fault == "retain") throw IOException("out of space")
                    if (fault == "cancel") throw CancellationException("cancel")
                }
                override fun close() {
                    super.close()
                    data = toByteArray().also { if (fault == "corrupt") it[0] = 0 }
                    calls += "close"
                }
            }
        }
        override fun remove(id: String): Boolean {
            assertEquals("own",id)
            calls += "remove"
            if (fault == "retain") return false
            data = null
            return true
        }
    }

    @Test fun onlyCreatedFilesCanBeWrittenAndOnlyVerifiedBytesSucceed() = runBlocking {
        val temp = File.createTempFile("fixture",".zip")
        val original = ByteArray(98000) { (it+1).toByte() }
        try {
            temp.writeBytes(original)
            for (mode in listOf("old","zero","interrupt","cancel","corrupt","retain","valid","collision")) {
                val p = Provider(mode)
                val error = runCatching { BookExportDestination(p).publish(temp,
                    if (mode=="collision") "archive.zip" else "new.zip") { p.pending = it } }.exceptionOrNull()
                assertArrayEquals(byteArrayOf(1,4,9),p.existing)
                when (mode) {
                    "collision" -> { assertTrue(p.calls.isEmpty()); assertEquals("目标已存在，旧文件未改动",error?.message) }
                    "old","zero" -> { assertEquals(listOf("create"),p.calls); assertEquals("提供方返回已有文件，拒绝写入",error?.message) }
                    "valid" -> {
                        assertNull(error); assertArrayEquals(original,p.data)
                        assertEquals(listOf("create","read","write","close","read"),p.calls)
                    }
                    "retain" -> { assertTrue(error?.message.orEmpty().startsWith("本次新建文件清理待确认")); assertNotNull(p.data) }
                    else -> {
                        assertEquals("remove",p.calls.last()); assertNull(p.data)
                        when (mode) {
                            "interrupt" -> assertEquals("out of space",error?.message)
                            "cancel" -> assertTrue(error is CancellationException)
                            "corrupt" -> assertEquals("写入长度或回读摘要不符",error?.message)
                        }
                    }
                }
                assertEquals(if (mode == "retain") "own" else null,p.pending)
            }
        } finally { temp.delete() }
    }
}
