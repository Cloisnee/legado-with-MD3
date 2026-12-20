package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.DatabaseMigrations
import io.legado.app.data.repository.ChapterCardRepository
import io.legado.app.data.repository.CharacterCardRepository
import io.legado.app.data.repository.RaBuildGenerationGate
import io.legado.app.domain.model.readaloud.cards.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class CardPublicationRoomTest {
    private lateinit var db: AppDatabase
    private lateinit var cards: CharacterCardRepository
    private lateinit var chapters: ChapterCardRepository
    private lateinit var gate: RaBuildGenerationGate

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Application>(), AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        gate = RaBuildGenerationGate()
        cards = CharacterCardRepository(db, db.characterCardDao, db.chapterCardDao)
        chapters = ChapterCardRepository(
            db, db.characterCardDao, db.chapterCardDao, db.raBuildDao, db.raDirectionDao,
            db.raPlanADao, cards, gate,
        )
    }

    @After fun tearDown() = db.close()

    private fun newPerson(chapter: Int, name: String = "林砚", event: String = "初次登场") = NewCard(
        tempId = "临时编号_1",
        base = ExtractionBase(
            name = ExtractionFact(name, "本章直接写出姓名", listOf(1)),
            roleType = ExtractionFact("核心", "承担主线行动", listOf(1)),
            gender = ExtractionFact("男", "原文使用男性称呼", listOf(1)),
            age = ExtractionFact("青年", "原文称其青年", listOf(1)),
        ),
        event = ExtractionText(event, listOf(1)),
        summary = ExtractionText("林砚：$event", listOf(1)),
    )

    private fun planNew(chapter: Int, hash: String, name: String = "林砚", event: String = "初次登场") =
        CardPublicationPlanner(BOOK, SOURCE, chapter, hash, "第${chapter + 1}章").plan(
            extraction = CardExtraction(newCards = listOf(newPerson(chapter, name, event))),
            decisions = mapOf("临时编号_1" to MatchDecision("临时编号_1", "A", reason = "首次出现的新人物")),
            historyByOfficial = emptyMap(),
            historyByInternal = emptyMap(),
            nextCardNumber = 1,
            requestKey = "request-$chapter",
        )

    private suspend fun publish(plan: CardPublicationPlan, chapter: Int, hash: String, generation: Long = gate.generation()) =
        chapters.publishCards(
            plan = plan,
            bookKey = BOOK,
            sourceKey = SOURCE,
            chapterIndex = chapter,
            contentHash = hash,
            requestKey = "request-$chapter",
            s1Fingerprint = "s1-$chapter",
            s2Fingerprint = "s2-$chapter",
            checkpoint = null,
            modelId = "s1:test;s2:test",
            generation = generation,
        )

    @Test fun threeConsecutiveChaptersKeepOneOfficialAndInternalIdentity() = runBlocking {
        assertTrue(publish(planNew(0, "hash-0", event = "林砚救下行人"), 0, "hash-0"))
        val first = cards.cards(BOOK).single()
        assertEquals("正式编号_1", first.cardId)
        val firstInternal = first.internalId

        for (chapter in 1..2) {
            val history = cards.historyCorpus(BOOK, chapter).single()
            val revision = CardRevision(
                id = "正式编号_1",
                event = ExtractionText("第${chapter + 1}章林砚继续行动", listOf(1)),
                summary = ExtractionText("林砚跨章保持同一身份", listOf(1)),
            )
            val plan = CardPublicationPlanner(BOOK, SOURCE, chapter, "hash-$chapter", "第${chapter + 1}章")
                .plan(
                    extraction = CardExtraction(revisions = listOf(revision)),
                    decisions = emptyMap(),
                    historyByOfficial = mapOf(history.cardId to history),
                    historyByInternal = mapOf(history.internalId to history),
                    nextCardNumber = 2,
                    requestKey = "request-$chapter",
                )
            assertTrue(publish(plan, chapter, "hash-$chapter"))
            assertEquals(firstInternal, cards.cards(BOOK).single().internalId)
            assertEquals("正式编号_1", cards.cards(BOOK).single().cardId)
        }

        val chaptersPublished = (0..2).mapNotNull { index ->
            chapters.chapterCards(BOOK, SOURCE, index, "hash-$index")
        }
        assertEquals(3, chaptersPublished.size)
        assertEquals(1, cards.cards(BOOK).size)
        assertEquals(listOf(0, 1, 2), db.characterCardDao.versionsOfCard(BOOK, firstInternal).map { it.chapterIndex })
    }

    @Test fun repeatedCardPublicationIsIdempotent() = runBlocking {
        val plan = planNew(0, "hash-0")
        assertTrue(publish(plan, 0, "hash-0"))
        val beforeCards = db.characterCardDao.countCards(BOOK)
        val beforeVersions = db.characterCardDao.versionsOfBook(BOOK).size
        assertTrue(publish(plan, 0, "hash-0"))
        assertEquals(beforeCards, db.characterCardDao.countCards(BOOK))
        assertEquals(beforeVersions, db.characterCardDao.versionsOfBook(BOOK).size)
        assertEquals(1, chapters.chapterCardsOfBook(BOOK).size)
    }

    @Test fun staleGenerationCannotPublishAfterDeletionInvalidatesIt() = runBlocking {
        val staleGeneration = gate.generation()
        val plan = planNew(0, "hash-0")
        gate.withDeletion(BOOK) {
            assertFalse(publish(plan, 0, "hash-0", staleGeneration))
            assertEquals(0, db.characterCardDao.countCards(BOOK))
            assertTrue(chapters.chapterCardsOfBook(BOOK).isEmpty())
        }
        assertTrue(gate.isCurrent(BOOK, gate.generation()))
    }

    @Test fun room115DatabaseMigratesTo116WithNewTablesAndRetiredTablesRemoved() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dbFile = File(app.cacheDir, "card-first-115-116-${System.nanoTime()}.db")
        File("src/test/resources/fourstage-v12/full-room114.db").copyTo(dbFile)
        val migrated = Room.databaseBuilder(app, AppDatabase::class.java, dbFile.absolutePath)
            .addMigrations(DatabaseMigrations.migration_114_115, DatabaseMigrations.migration_115_116, DatabaseMigrations.migration_116_117, DatabaseMigrations.MIGRATION_117_118)
            .allowMainThreadQueries()
            .build()
        try {
            val sql = migrated.openHelper.writableDatabase
            assertEquals(118, sql.version)
            assertEquals(3, sql.query("SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('ra_visual_asset','ra_storyboard_shot','ra_book_visual_style')").use { it.moveToFirst(); it.getInt(0) })
            val tables = buildSet {
                sql.query("select name from sqlite_master where type='table'").use { cursor ->
                    while (cursor.moveToNext()) add(cursor.getString(0))
                }
            }
            listOf("ra_card", "ra_card_version", "ra_chapter_cards", "ra_card_link", "ra_card_redirect", "ra_card_voice", "ra_card_change")
                .forEach { assertTrue("missing table $it", it in tables) }
            listOf("ra_local_speaker", "ra_local_mention", "ra_evidence", "ra_character", "ra_voice_profile", "ra_archive_entry", "ra_archive_proposal")
                .forEach { assertFalse("retired table remains: $it", it in tables) }
            val columns = buildSet {
                sql.query("pragma table_info('ra_segment')").use { cursor ->
                    while (cursor.moveToNext()) add(cursor.getString(1))
                }
            }
            assertTrue("sliceNosJson" in columns)
            assertFalse("voiceProfileId" in columns)
        } finally {
            migrated.close()
            dbFile.delete()
        }
    }

    companion object {
        private const val BOOK = "book-card-first"
        private const val SOURCE = "source-card-first"
    }
}
