package io.legado.app.data.dao.readaloud

import androidx.room.Dao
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

    // ---------------- 永久切片 ----------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSlices(entities: List<RaChapterSliceEntity>)

    @Query("select * from ra_chapter_slice where analysisId = :analysisId order by sliceNo")
    suspend fun slices(analysisId: String): List<RaChapterSliceEntity>

    @Query("select * from ra_chapter_slice where analysisId = :analysisId and sliceNo = :sliceNo limit 1")
    suspend fun slice(analysisId: String, sliceNo: Int): RaChapterSliceEntity?

    @Query(
        "select * from ra_chapter_slice where bookKey = :bookKey and chapterIndex = :chapterIndex " +
            "order by createdAt desc, sliceNo limit 1",
    )
    suspend fun latestSliceAt(bookKey: String, chapterIndex: Int): RaChapterSliceEntity?

    @Query("delete from ra_chapter_slice where analysisId = :analysisId")
    suspend fun deleteSlicesOfAnalysis(analysisId: String)

    @Query("delete from ra_chapter_slice where bookKey = :bookKey and chapterIndex >= :fromChapter")
    suspend fun deleteSlicesFrom(bookKey: String, fromChapter: Int)

    @Query("delete from ra_chapter_slice where bookKey = :bookKey and chapterIndex in (:chapters)")
    suspend fun deleteSlicesOfChapters(bookKey: String, chapters: List<Int>)

    @Query("delete from ra_chapter_slice where bookKey = :bookKey")
    suspend fun deleteSlicesOfBook(bookKey: String)

    @Query("select text from ra_chapter_slice where bookKey = :bookKey order by chapterIndex, sliceNo")
    suspend fun sliceTextsOfBook(bookKey: String): List<String>

    @Query("select * from ra_chapter_slice where bookKey = :bookKey order by chapterIndex, sliceNo")
    suspend fun slicesOfBook(bookKey: String): List<RaChapterSliceEntity>
}
