package io.legado.app.support

import android.app.Application
import androidx.room.migration.Migration
import androidx.room.util.TableInfo
import androidx.room.util.ViewInfo
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.json.JSONObject
import org.junit.Assert.assertEquals
import java.io.File

/** The shipped migration ladder ends at 119. Never use the live @Database as this test's endpoint. */
class Historical119(private val app: Application, file: File, private vararg val steps: Migration) : AutoCloseable {
    private val schema = JSONObject(File("schemas/io.legado.app.data.AppDatabase/119.json").readText())
        .getJSONObject("database")
    private val identity = "7e9c19139dd199527b7922afe66ab38e"
    private fun SupportSQLiteDatabase.installIdentity() {
        val queries = schema.getJSONArray("setupQueries")
        repeat(queries.length()) { execSQL(queries.getString(it)) }
    }
    private fun SupportSQLiteDatabase.names(type: String) = query(
        "SELECT name FROM sqlite_master WHERE type='$type' AND name NOT LIKE 'android_%' " +
            "AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'room_%'",
    ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

    private fun helper(name: String?, reference: Boolean): SupportSQLiteOpenHelper {
        val callback = object : SupportSQLiteOpenHelper.Callback(119) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                check(reference) { "Missing historical database" }
                val tables = schema.getJSONArray("entities")
                repeat(tables.length()) { i ->
                    val table = tables.getJSONObject(i)
                    fun create(o: JSONObject) = db.execSQL(o.getString("createSql")
                        .replace("\${TABLE_NAME}", table.getString("tableName")))
                    create(table)
                    val indexes = table.optJSONArray("indices") ?: org.json.JSONArray()
                    repeat(indexes.length()) { create(indexes.getJSONObject(it)) }
                }
                val views = schema.getJSONArray("views")
                repeat(views.length()) {
                    val v = views.getJSONObject(it)
                    db.execSQL(v.getString("createSql").replace("\${VIEW_NAME}", v.getString("viewName")))
                }
                db.installIdentity()
            }
            @Suppress("DEPRECATION")
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                check(!reference && oldVersion in setOf(113, 114, 117) && newVersion == 119)
                for (n in oldVersion until 119) {
                    steps.single { it.startVersion == n && it.endVersion == n + 1 }.migrate(db)
                }
                helper(null, true).use { expected ->
                    val truth = expected.writableDatabase
                    for (kind in listOf("table", "view", "index")) assertEquals(kind, truth.names(kind), db.names(kind))
                    assertEquals(55, truth.names("table").size)
                    for (name in truth.names("table")) {
                        val table = TableInfo.read(truth, name)
                        val actual = TableInfo.read(db, name)
                        check(table.indices != null && actual.indices != null)
                        assertEquals(name, table, actual)
                    }
                    for (name in truth.names("view")) assertEquals(name, ViewInfo.read(truth, name), ViewInfo.read(db, name))
                }
                db.installIdentity()
            }
            override fun onOpen(db: SupportSQLiteDatabase) {
                assertEquals(119, db.version)
                assertEquals(119, schema.getInt("version"))
                assertEquals(identity, schema.getString("identityHash"))
                db.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use {
                    check(it.moveToFirst()); assertEquals(identity, it.getString(0))
                }
                db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
            }
        }
        return FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(app)
            .name(name).callback(callback).build())
    }
    val openHelper = helper(file.absolutePath, false)
    override fun close() = openHelper.close()
}
