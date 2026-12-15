package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.DatabaseMigrations
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V12MigrationTest {
    @Test fun V26_realComplete114MigratesThroughRoom115Validator() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val copy = File(app.cacheDir, "v12-migration-${System.nanoTime()}.db")
        File("src/test/resources/fourstage-v12/full-room114.db").copyTo(copy)
        val db = Room.databaseBuilder(app, AppDatabase::class.java, copy.absolutePath)
            .addMigrations(DatabaseMigrations.migration_114_115, DatabaseMigrations.migration_115_116, DatabaseMigrations.migration_116_117).allowMainThreadQueries().build()
        try {
            val sql = db.openHelper.writableDatabase
            assertEquals(117, sql.version)
            assertEquals(3, sql.query("SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('ra_visual_asset','ra_storyboard_shot','ra_book_visual_style')").use { it.moveToFirst(); it.getInt(0) })
            for (table in listOf("ra_card", "ra_card_version")) {
                sql.query("select count(*) from $table").use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
            }
            assertEquals(57, sql.query("select count(*) from sqlite_master where type='table' and name not like 'android_%' and name not like 'room_%' and name not like 'sqlite_%'")
                .use { it.moveToFirst(); it.getInt(0) })
        } finally { db.close(); copy.delete() }
    }

    @Test fun V41_complete113MigratesThroughBoth114And115Validators() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val copy = File(app.cacheDir, "v12-migration-${System.nanoTime()}.db")
        File("src/test/resources/fourstage-v12/full-room113.db").copyTo(copy)
        val db = Room.databaseBuilder(app, AppDatabase::class.java, copy.absolutePath)
            .addMigrations(DatabaseMigrations.migration_113_114, DatabaseMigrations.migration_114_115, DatabaseMigrations.migration_115_116, DatabaseMigrations.migration_116_117).allowMainThreadQueries().build()
        try {
            val sql = db.openHelper.writableDatabase
            assertEquals(117, sql.version)
            assertEquals(3, sql.query("SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('ra_visual_asset','ra_storyboard_shot','ra_book_visual_style')").use { it.moveToFirst(); it.getInt(0) })
            for (table in listOf("ra_card", "ra_card_version")) {
                sql.query("select count(*) from $table").use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
            }
            assertEquals(57, sql.query("select count(*) from sqlite_master where type='table' and name not like 'android_%' and name not like 'room_%' and name not like 'sqlite_%'")
                .use { it.moveToFirst(); it.getInt(0) })
        } finally { db.close(); copy.delete() }
    }
}
