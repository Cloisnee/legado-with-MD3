package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.repository.*
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.support.CardFirstIntegrationFixture
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class NumberedPresenceRoomTest {
    private val front = AiPriority.P0_CURRENT
    private val labels = listOf("顾客A","顾客B")
    private val stamped = listOf("顾客A【第5章】","顾客B【第7章】")
    private suspend fun CardFirstIntegrationFixture.checkPeople(names: List<String>): List<String> {
        val rows = room.cards.cards(bookKey)
        assertEquals(names,rows.map { it.displayName })
        assertEquals(listOf("路人","路人"),rows.map { it.roleType })
        assertEquals(listOf("正式编号_1","正式编号_2"),rows.map { it.cardId })
        return rows.map { it.internalId }
    }
    private fun CardFirstIntegrationFixture.revise(first: Boolean=false) {
        val changes = JSONArray(labels.mapIndexed { index,name ->
            val kind = if (index == 0 && first) "出场" else "提及"
            JSONObject().put("id","正式编号_${index+1}").put("appearanceEv",JSONArray().put(JSONObject()
                .put("slices",JSONArray().put(1)).put("kind",kind).put("reason",if (kind=="出场") "$name 亲自走入店铺" else "店员提到$name")))
        })
        response = { r -> when (r.getString("model")) {
            "stage1" -> JSONObject().put("revisions",changes).put("newCards",JSONArray()).toString()
            "stage3" -> """{"lines":{"1":["正式编号_2","平静","轻声说"]}}"""
            else -> error("修订不应调用比对")
        } }
    }
    @Test fun twoNumbersKeepIndependentFirstWitnessesThroughReopenPromotionAndImport() = runBlocking {
        val db = "number-${UUID.randomUUID()}.db"
        val app = ApplicationProvider.getApplicationContext<Application>()
        lateinit var ids: List<String>
        try {
            CardFirstIntegrationFixture(fileName=db).use { f ->
                f.config.save(f.config.load().copy(passerbyHistoryChapters=20))
                val new = JSONArray(labels.mapIndexed { i,name ->
                    JSONObject(f.newCardResponse(name)).getJSONArray("newCards").getJSONObject(0).apply {
                        put("tempId","临时编号_${i+1}")
                        getJSONArray("appearanceEv").getJSONObject(0).put("kind","提及").put("reason","店员曾经提到$name")
                    }
                })
                f.response = { JSONObject().put("newCards",new).toString() }
                assertTrue(f.pipeline.ensureCards(f.input(3,"店员提到顾客A和顾客B。"),front) is CardsOutcome.Ready)
                ids = f.checkPeople(labels)
                f.revise(true)
                assertTrue(f.pipeline.ensureCards(f.input(4,"顾客A亲自到店，店员提到顾客B。"),front) is CardsOutcome.Ready)
                val first = listOf(stamped.first(),labels.last())
                assertEquals(ids,f.checkPeople(first))
                assertTrue(f.room.cards.voicesOfBook(f.bookKey).isEmpty())
                f.revise()
                val seven = f.input(6,"顾客B说起顾客A的往事。")
                f.status = { if (it.getString("model")=="stage3") 401 else 200 }
                assertTrue(f.pipeline.ensureScript(seven,front) is ScriptOutcome.WaitingForModel)
                assertEquals(ids,f.checkPeople(first))
                f.status = { 200 }
                assertTrue(f.pipeline.ensureScript(seven,front) is ScriptOutcome.Ready)
                assertEquals(ids,f.checkPeople(stamped))
                assertEquals(ids.last(),f.room.cards.voicesOfBook(f.bookKey).single().internalCardId)
                for (n in 8..9) {
                    val result = f.pipeline.ensureCards(f.input(n,"店员提到顾客A和顾客B。"),front)
                    assertTrue(result.toString(),result is CardsOutcome.Ready)
                    assertEquals(ids,f.checkPeople(stamped))
                }
            }
            CardFirstIntegrationFixture(fileName=db).use { f ->
                assertEquals(ids,f.checkPeople(stamped))
                val edits = RoleEdits(f.room.cards,f.planA,f.wordLibrary,ReadAloudVoicePoolRepository(app),f.room.gate)
                for (kind in listOf("核心","路人")) {
                    val plan = edits.preview(f.bookKey,ids.first(),kind,false)
                    edits.apply(plan,setOf(ids.first()),emptySet())
                    assertEquals(if (kind=="核心") labels.first() else stamped.first(),f.room.cards.card(ids.first())?.displayName)
                }
                val out = ByteArrayOutputStream()
                f.maintenance.exportBooksZip(listOf(f.bookKey),out)
                val preview = f.maintenance.previewBooksZip(out.toByteArray().inputStream())
                val result = f.maintenance.confirmImportBooksZip(preview.token)
                assertTrue(result.second,result.first)
                assertEquals(ids,f.checkPeople(stamped))
                assertTrue(f.requests.isEmpty())
            }
        } finally { app.deleteDatabase(db) }
    }
}
