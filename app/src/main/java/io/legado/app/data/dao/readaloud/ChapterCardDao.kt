package io.legado.app.data.dao.readaloud

import androidx.room.Dao
import androidx.room.Transaction
import io.legado.app.data.entities.readaloud.RaCardPublicationEntity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.legado.app.data.entities.readaloud.RaChapterCardsEntity
import io.legado.app.data.entities.readaloud.RaChapterSliceEntity

/** Room116 · 每章建卡发布行（CARDS_READY 凭据）与永久切片。 */
@Dao
interface ChapterCardDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: RaChapterCardsEntity)

    @Query(
        "select * from ra_chapter_cards where bookKey = :bookKey and sourceKey = :sourceKey " +
            "and chapterIndex = :chapterIndex and contentHash = :contentHash limit 1",
    )
    suspend fun get(bookKey: String, sourceKey: String, chapterIndex: Int, contentHash: String): RaChapterCardsEntity?

    @Query("select * from ra_chapter_cards where bookKey = :bookKey and chapterIndex = :chapterIndex order by updatedAt desc")
    suspend fun atChapter(bookKey: String, chapterIndex: Int): List<RaChapterCardsEntity>

    @Query("select * from ra_chapter_cards where bookKey = :bookKey order by chapterIndex")
    suspend fun ofBook(bookKey: String): List<RaChapterCardsEntity>

    @Query("select * from ra_chapter_cards where bookKey = :bookKey and sourceKey = :sourceKey order by chapterIndex")
    suspend fun ofSource(bookKey: String, sourceKey: String): List<RaChapterCardsEntity>

    @Query("select * from ra_chapter_cards where bookKey = :bookKey and chapterIndex >= :fromChapter")
    suspend fun fromChapter(bookKey: String, fromChapter: Int): List<RaChapterCardsEntity>

    @Query("delete from ra_chapter_cards where bookKey = :bookKey and chapterIndex >= :fromChapter")
    suspend fun deleteFrom(bookKey: String, fromChapter: Int)

    @Query("delete from ra_chapter_cards where bookKey = :bookKey")
    suspend fun deleteOfBook(bookKey: String)

    @Query("delete from ra_chapter_cards where bookKey = :bookKey and sourceKey = :sourceKey and chapterIndex = :chapterIndex")
    suspend fun deleteChapter(bookKey: String, sourceKey: String, chapterIndex: Int)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertOriginal(value: RaCardPublicationEntity)

    @androidx.room.Update(onConflict = OnConflictStrategy.ABORT)
    suspend fun redactOriginal(value: RaCardPublicationEntity): Int

    @Query("select * from ra_card_publication where bookKey=:book order by cardBuildId")
    suspend fun originals(book: String): List<RaCardPublicationEntity>

    @Query("select * from ra_card_publication where bookKey=:book and cardBuildId=:batch")
    suspend fun original(book: String, batch: String): RaCardPublicationEntity?

    @Query("delete from ra_card_publication where bookKey=:book and chapterIndex>=:fromChapter")
    suspend fun deleteOriginals(book: String, fromChapter: Int = 0)

    @Query("select c.* from ra_chapter_cards c join ra_chapter_build b on b.bookKey=c.bookKey and b.sourceKey=c.sourceKey and b.chapterIndex=c.chapterIndex and b.contentHash=c.contentHash and b.cardBuildId=c.cardBuildId where c.bookKey=:book and c.sourceKey=:source and c.status='CARDS_READY' and b.state in ('CARDS_READY','SCRIPT_READY') order by c.chapterIndex")
    suspend fun active(book: String, source: String): List<RaChapterCardsEntity>

    // ---------------- 永久切片 ----------------

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSlices(entities: List<RaChapterSliceEntity>)

    @Transaction
    suspend fun upsertSlices(entities: List<RaChapterSliceEntity>) {
        for ((key, rows) in entities.groupBy { it.bookKey to it.analysisId }) {
            val existing = slices(key.first, key.second)
            if (existing.isEmpty()) insertSlices(rows)
            else require(existing == rows.sortedBy { it.sliceNo }) { "切片重放与原件不符" }
        }
    }

    @Query("select * from ra_chapter_slice where bookKey = :bookKey and analysisId = :analysisId order by sliceNo")
    suspend fun slices(bookKey: String, analysisId: String): List<RaChapterSliceEntity>

    @Query("select * from ra_chapter_slice where bookKey = :bookKey and analysisId = :analysisId and sliceNo = :sliceNo limit 1")
    suspend fun slice(bookKey: String, analysisId: String, sliceNo: Int): RaChapterSliceEntity?

    @Query("delete from ra_chapter_slice where bookKey = :bookKey and analysisId = :analysisId")
    suspend fun deleteSlicesOfAnalysis(bookKey: String, analysisId: String)

    @Query("delete from ra_chapter_slice where bookKey = :bookKey and chapterIndex in (:chapters)")
    suspend fun deleteSlicesOfChapters(bookKey: String, chapters: List<Int>)

    @Query("delete from ra_chapter_slice where bookKey = :bookKey")
    suspend fun deleteSlicesOfBook(bookKey: String)

    @Query("select text from ra_chapter_slice where bookKey = :bookKey order by chapterIndex, sliceNo")
    suspend fun sliceTextsOfBook(bookKey: String): List<String>

    @Query("select * from ra_chapter_slice where bookKey = :bookKey order by chapterIndex, sliceNo")
    suspend fun slicesOfBook(bookKey: String): List<RaChapterSliceEntity>
}
