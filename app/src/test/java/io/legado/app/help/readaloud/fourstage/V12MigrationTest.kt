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
            .addMigrations(DatabaseMigrations.migration_114_115, DatabaseMigrations.migration_115_116, DatabaseMigrations.migration_116_117, DatabaseMigrations.MIGRATION_117_118, DatabaseMigrations.MIGRATION_118_119).allowMainThreadQueries().build()
        try {
            val sql = db.openHelper.writableDatabase
            assertEquals(119, sql.version)
            assertEquals(3, sql.query("SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('ra_visual_asset','ra_storyboard_shot','ra_book_visual_style')").use { it.moveToFirst(); it.getInt(0) })
            for (table in listOf("ra_card", "ra_card_version")) {
                sql.query("select count(*) from $table").use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
            }
            assertEquals(55, sql.query("select count(*) from sqlite_master where type='table' and name not like 'android_%' and name not like 'room_%' and name not like 'sqlite_%'")
                .use { it.moveToFirst(); it.getInt(0) })
        } finally { db.close(); copy.delete() }
    }

    @Test fun V41_complete113MigratesThroughBoth114And115Validators() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val copy = File(app.cacheDir, "v12-migration-${System.nanoTime()}.db")
        File("src/test/resources/fourstage-v12/full-room113.db").copyTo(copy)
        val db = Room.databaseBuilder(app, AppDatabase::class.java, copy.absolutePath)
            .addMigrations(DatabaseMigrations.migration_113_114, DatabaseMigrations.migration_114_115, DatabaseMigrations.migration_115_116, DatabaseMigrations.migration_116_117, DatabaseMigrations.MIGRATION_117_118, DatabaseMigrations.MIGRATION_118_119).allowMainThreadQueries().build()
        try {
            val sql = db.openHelper.writableDatabase
            assertEquals(119, sql.version)
            assertEquals(3, sql.query("SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('ra_visual_asset','ra_storyboard_shot','ra_book_visual_style')").use { it.moveToFirst(); it.getInt(0) })
            for (table in listOf("ra_card", "ra_card_version")) {
                sql.query("select count(*) from $table").use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
            }
            assertEquals(55, sql.query("select count(*) from sqlite_master where type='table' and name not like 'android_%' and name not like 'room_%' and name not like 'sqlite_%'")
                .use { it.moveToFirst(); it.getInt(0) })
        } finally { db.close(); copy.delete() }
    }

    @Test fun complete117MigratesTo118PreservingStyleRowsAndIndexes() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val file = File(app.cacheDir, "room117-${System.nanoTime()}.db")
        val schema = org.json.JSONObject(File("schemas/io.legado.app.data.AppDatabase/117.json").readText())
            .getJSONObject("database")
        val expected = listOf("id", "bookKey", "effectiveChapter", "styleCardId", "eraNote", "dialogSkinOverride",
            "aspectMode", "source", "locked", "reason", "createdAt", "updatedAt")
        val values = listOf("test", "book", "3", "ink", "北宋", "skin", "16:9", "ai", "1", "原因", "100", "200")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { v117 ->
            val tables = schema.getJSONArray("entities")
            for (i in 0 until tables.length()) {
                val table = tables.getJSONObject(i)
                fun create(obj: org.json.JSONObject) = v117.execSQL(obj.getString("createSql")
                    .replace("\${TABLE_NAME}", table.getString("tableName")))
                create(table)
                table.optJSONArray("indices")?.let { indices ->
                    for (j in 0 until indices.length()) create(indices.getJSONObject(j))
                }
            }
            val views = schema.getJSONArray("views")
            for (i in 0 until views.length()) {
                val view = views.getJSONObject(i)
                v117.execSQL(view.getString("createSql").replace("\${VIEW_NAME}", view.getString("viewName")))
            }
            v117.execSQL("INSERT INTO ra_book_visual_style (${expected.joinToString()},customArtSuffix) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", (values + "废字段").toTypedArray())
            v117.rawQuery("select name from sqlite_master where type='table' and name in ('ra_scene','ra_direction_scene')", null)
                .use { assertEquals(2, it.count) }
            v117.version = 117
        }
        val db = Room.databaseBuilder(app, AppDatabase::class.java, file.absolutePath)
            .addMigrations(*DatabaseMigrations.migrations).allowMainThreadQueries().build()
        try {
            val sql = db.openHelper.writableDatabase
            assertEquals(119, sql.version)
            sql.query("select name from sqlite_master where name in ('ra_scene','ra_direction_scene')").use { assertEquals(0, it.count) }
            sql.query("select * from ra_book_visual_style").use { cursor ->
                assertEquals(expected, cursor.columnNames.toList())
                assertEquals(-1, cursor.getColumnIndex("customArtSuffix"))
                assertEquals(1, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals(values, expected.indices.map { cursor.getString(it) })
            }
            val indices = mutableMapOf<String, Int>()
            sql.query("pragma index_list('ra_book_visual_style')").use { cursor ->
                while (cursor.moveToNext()) if (cursor.getString(1).startsWith("index_")) {
                    indices[cursor.getString(1)] = cursor.getInt(2)
                }
            }
            assertEquals(mapOf("index_ra_book_visual_style_bookKey_source_effectiveChapter" to 1,
                "index_ra_book_visual_style_bookKey_effectiveChapter" to 0), indices)
            for (name in indices.keys) sql.query("pragma index_info('$name')").use { cursor ->
                val columns = mutableListOf<String>()
                while (cursor.moveToNext()) columns += cursor.getString(2)
                assertEquals(name.removePrefix("index_ra_book_visual_style_").split('_'), columns)
            }
        } finally { db.close(); file.delete() }
    }

    @Test fun room118VoiceMigrationPreservesRowAndSchemaHistory() {
        val dir = File("schemas/io.legado.app.data.AppDatabase")
        mapOf(
            116 to "7afadf5e8f1dab0e59fdeb9afb830904636fda7fa8db3e09155601b4fdf6cddb",
            117 to "da2c1d7f84ba86f8063b233ceacc18422c24ad9a9306a19c0ad3c417cf8d2741",
            118 to "c86a48dad972616853d7857a5ddc6ae61e2313f904681b8afbb2ec9c419161ba",
        ).forEach { (v, hash) ->
            assertEquals(hash, java.security.MessageDigest.getInstance("SHA-256")
                .digest(File(dir, "$v.json").readBytes()).joinToString("") { "%02x".format(it) })
        }
        assertTrue(File(dir, "119.json").isFile)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val sql = db.openHelper.writableDatabase
            val tables = org.json.JSONObject(File(dir, "118.json").readText()).getJSONObject("database").getJSONArray("entities")
            val table = (0 until tables.length()).map { tables.getJSONObject(it) }.single { it.getString("tableName") == "ra_card_voice" }
            sql.execSQL("DROP TABLE ra_card_voice")
            sql.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", "ra_card_voice"))
            sql.execSQL("INSERT INTO ra_card_voice (internalCardId,bookKey,voiceTag,createdAt,updatedAt) VALUES ('c','b','tag',1,2)")
            DatabaseMigrations.MIGRATION_118_119.migrate(sql)
            sql.query("SELECT * FROM ra_card_voice").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                fun get(name: String) = c.getString(c.getColumnIndexOrThrow(name))
                assertEquals("tag", get("voiceTag"))
                assertEquals("pool", get("voiceMode"))
                listOf("localRefPath", "refTranscript", "cloudVoiceId", "designProviderId", "designModelId", "designPromptSnapshot")
                    .forEach { assertEquals(it, "", get(it)) }
            }
        } finally { db.close() }
    }
}
