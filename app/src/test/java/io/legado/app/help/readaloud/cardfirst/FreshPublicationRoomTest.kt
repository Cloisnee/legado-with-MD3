package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.RaChapterSliceEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class FreshPublicationRoomTest {
    @Test fun newDatabaseReopensWithQualifiedImmutableSlices() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val name = "publication-test-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(app, AppDatabase::class.java, name).allowMainThreadQueries().build()
        val row = RaChapterSliceEntity("cards_${UUID.randomUUID()}", "a", 0, 1, 0, 1, 0, 2, "好。")
        suspend fun <T> withDb(block: suspend (AppDatabase) -> T): T {
            val db = open()
            return try { block(db) } finally { db.close() }
        }
        try {
            withDb { db ->
                val sql = db.openHelper.writableDatabase
                assertEquals(120, sql.version)
                val pk = sortedMapOf<Int,String>()
                sql.query("PRAGMA table_info(ra_chapter_slice)").use { c ->
                    while (c.moveToNext()) if (c.getInt(5)>0) pk[c.getInt(5)] = c.getString(1)
                }
                assertEquals(listOf("bookKey","publishGen","analysisId","sliceNo"),pk.values.toList())
                sql.query("PRAGMA index_list(ra_chapter_slice)").use { c ->
                    var found = false
                    while(c.moveToNext()) if(c.getString(1)=="index_ra_chapter_slice_bookKey_analysisId_sliceNo") found=c.getInt(2)==1
                    assertTrue(found)
                }
                db.chapterCardDao.upsertSlices(listOf(row))
                db.chapterCardDao.upsertSlices(listOf(row))
                val changed = runCatching { db.chapterCardDao.upsertSlices(listOf(row.copy(text="错。"))) }
                assertEquals("切片重放与原件不符",changed.exceptionOrNull()?.message)
                val collision = runCatching { db.chapterCardDao.insertSlices(listOf(row.copy(publishGen="unrelated"))) }
                assertTrue(collision.exceptionOrNull() is android.database.sqlite.SQLiteConstraintException)
            }
            withDb { db ->
                assertEquals(120,db.openHelper.writableDatabase.version)
                assertEquals(listOf(row),db.chapterCardDao.slices("a", row.analysisId))
                assertTrue(db.chapterCardDao.slices("b", row.analysisId).isEmpty())
            }
        } finally { app.deleteDatabase(name) }
    }
}
