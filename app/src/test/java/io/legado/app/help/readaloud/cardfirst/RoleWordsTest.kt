package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.gateway.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class RoleWordsTest {
    private fun input(file: String) = requireNotNull(javaClass.getResourceAsStream("/task25/$file")).bufferedReader().use { it.readText() }
    private fun fixture(file: String) = input(file).trimEnd().lines().drop(1).map { it.split('\t') }
    private val rules = testWords

    @Test fun all2473LiteralsAnd143ClassificationCases() {
        val inventory = fixture("来源逐词.tsv")
        assertEquals(2473, inventory.map { it[1] }.distinct().size)
        inventory.forEach { (name,key,kind) ->
            assertEquals(name,key,RoleWords.key(name))
            assertEquals(name,kind,rules.exact(key))
            assertTrue(name,rules.banned(name))
        }
        val tests = fixture("words.tsv")
        assertEquals(143,tests.size)
        for (row in tests) {
            val (name,model,manual,role,kind) = row
            val lookup = rules.decide(name,model)
            assertEquals(name,kind,lookup.kind)
            assertEquals(name,row[5],lookup.hit ?: "-")
            assertEquals(name,role,rules.decide(name,model,manual.takeUnless { it == "-" }).type)
        }
    }

    private fun JsonObject.str(key: String) = get(key)?.jsonPrimitive?.contentOrNull
    private fun JsonObject.list(key: String) = get(key)?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
    private fun JsonObject.anchor(key: String) = get(key)?.takeUnless { it == JsonNull }?.jsonArray?.let {
        AppearanceAnchor(it[0].jsonPrimitive.int, it[1].jsonPrimitive.content)
    }
    @Test fun spellingPriorityAndPublicationOf44Anchors() {
        val cases = Json.parseToJsonElement(input("name_timing.json")).jsonObject.getValue("cases").jsonArray
        assertEquals(44,cases.size)
        for (test in cases.map { it.jsonObject }) {
            val lib = test["library"]?.jsonObject ?: JsonObject(emptyMap())
            val base = if (lib.str("empty")=="true") RoleWords.empty else rules.without(lib.list("omit"))
            val active = base.withUsers(lib.list("bare"),lib.list("special"))
            val expected = test.getValue("expect").jsonObject
            val witness = test.anchor("proof").takeIf { test.str("commit") != "false" && test.str("action") in setOf("s1-appearance","s3-speech","manual-speech") }
            val result = active.decide(test.str("input")!!,test.str("model")!!,test.str("manual"),test.anchor("prior"),witness)
            val id = test.str("id")
            assertEquals(id,expected.str("name"),result.name)
            assertEquals(id,expected.list("keys"),result.keys)
            assertEquals(id,expected.str("hit"),result.hit)
            assertEquals(id,expected.str("type"),result.type)
            assertEquals(id,expected.anchor("anchor"),result.anchor)
            assertEquals(id,expected.str("display"),result.display)
        }
    }
}

internal val testWords by lazy {
    RoleWords.builtin(listOf("src/main/assets", "app/src/main/assets").map {
        File(it, "readaloud/role_words.v1.json")
    }.first(File::isFile).readText())
}
internal fun RoleWords.isBare(value: String) = decide(value, "").kind == "bare"
