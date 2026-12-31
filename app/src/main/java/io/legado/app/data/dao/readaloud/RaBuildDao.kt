package io.legado.app.data.dao.readaloud

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.legado.app.data.entities.readaloud.RaBookIdentityEntity
import io.legado.app.data.entities.readaloud.RaChapterAnalysisEntity
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.entities.readaloud.RaSegmentOverrideEntity

data class RaChapterLineCount(
    val chapterIndex: Int,
    val lineCount: Int,
)

data class RaChapterBuildCount(
    val chapterIndex: Int,
    val state: String,
)

/** Room116 收缩后的构建 DAO：只服务保留的构建/分析/段/手动覆盖表。 */
@Dao
interface RaBuildDao {

    // ---------------- 书籍身份键 ----------------

    @Query("select * from ra_book_identity where bookUrl = :bookUrl limit 1")
    suspend fun getIdentity(bookUrl: String): RaBookIdentityEntity?

    @Query("select * from ra_book_identity where bookKey = :bookKey order by updatedAt desc")
    suspend fun identitiesOf(bookKey: String): List<RaBookIdentityEntity>

    @Query("select * from ra_book_identity order by updatedAt desc")
    suspend fun allIdentities(): List<RaBookIdentityEntity>

    @Query("select distinct bookKey from ra_book_identity")
    suspend fun distinctBookKeys(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertIdentity(entity: RaBookIdentityEntity)

    @Query("delete from ra_book_identity where bookUrl = :bookUrl")
    suspend fun deleteIdentity(bookUrl: String)

    // ---------------- 章节建库状态 ----------------

    @Query(
        "select * from ra_chapter_build where bookKey = :bookKey and sourceKey = :sourceKey " +
            "and chapterIndex = :chapterIndex limit 1",
    )
    suspend fun getBuild(bookKey: String, sourceKey: String, chapterIndex: Int): RaChapterBuildEntity?

    @Query(
        "select * from ra_chapter_build where bookKey = :bookKey and sourceKey = :sourceKey " +
            "order by chapterIndex",
    )
    suspend fun builds(bookKey: String, sourceKey: String): List<RaChapterBuildEntity>

    @Query("select * from ra_chapter_build where bookKey = :bookKey order by chapterIndex")
    suspend fun allBuildsOf(bookKey: String): List<RaChapterBuildEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBuild(entity: RaChapterBuildEntity)

    @Query("delete from ra_chapter_build where bookKey = :bookKey and chapterIndex in (:chapters)")
    suspend fun deleteBuildsAllSources(bookKey: String, chapters: List<Int>)

    @Query("delete from ra_segment_override where bookKey=:book and sourceKey=:source and chapterIndex=:chapter and contentHash=:hash and analysisId=:owner")
    suspend fun deleteScriptEdits(book: String, source: String, chapter: Int, hash: String, owner: String)

    // ---------------- 章节分析 ----------------

    @Query("select * from ra_chapter_analysis where id = :id limit 1")
    suspend fun getAnalysisById(id: String): RaChapterAnalysisEntity?

    @Query(
        "select * from ra_chapter_analysis where bookKey = :bookKey and sourceKey = :sourceKey " +
            "and chapterIndex = :chapterIndex and contentHash = :contentHash " +
            "and resolverVersion = :resolverVersion order by updatedAt desc limit 1",
    )
    suspend fun getAnalysis(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        resolverVersion: String,
    ): RaChapterAnalysisEntity?

    @Query("select * from ra_chapter_analysis where bookKey = :bookKey and sourceKey = :sourceKey order by chapterIndex")
    suspend fun analyses(bookKey: String, sourceKey: String): List<RaChapterAnalysisEntity>

    @Query("select * from ra_chapter_analysis where bookKey = :bookKey order by chapterIndex, updatedAt")
    suspend fun allAnalysesOf(bookKey: String): List<RaChapterAnalysisEntity>

    @Query("select * from ra_chapter_analysis where bookKey = :bookKey and chapterIndex in (:chapters)")
    suspend fun analysesForChapters(bookKey: String, chapters: List<Int>): List<RaChapterAnalysisEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAnalysis(entity: RaChapterAnalysisEntity)

    @Query("delete from ra_chapter_analysis where bookKey = :bookKey")
    suspend fun deleteAnalysesOfBook(bookKey: String)

    @Query("delete from ra_chapter_analysis where id in (:analysisIds)")
    suspend fun deleteAnalysesByIds(analysisIds: List<String>)

    // ---------------- 最终段 ----------------

    @Query("select * from ra_segment where analysisId = :analysisId order by paragraphIndex, start, sliceNoStart")
    suspend fun segments(analysisId: String): List<RaSegmentEntity>

    @Query("select * from ra_segment where id = :id limit 1")
    suspend fun segment(id: String): RaSegmentEntity?

    @Query(
        "select * from ra_segment where bookKey = :bookKey and chapterIndex = :chapterIndex " +
            "and paragraphIndex = :paragraphIndex order by start",
    )
    suspend fun segmentsOfChapter(
        bookKey: String,
        chapterIndex: Int,
        paragraphIndex: Int,
    ): List<RaSegmentEntity>

    @Query("select * from ra_segment where bookKey = :bookKey order by chapterIndex, paragraphIndex, start")
    suspend fun allSegmentsOf(bookKey: String): List<RaSegmentEntity>

    @Query(
        "select b.chapterIndex, count(s.id) as lineCount from ra_chapter_build b left join ra_segment s " +
            "on b.analysisId=s.analysisId and b.bookKey=s.bookKey and s.roleType='character' " +
            "where b.bookKey=:bookKey and b.sourceKey=:sourceKey and b.state='SCRIPT_READY' group by b.chapterIndex",
    )
    suspend fun lineCounts(bookKey: String, sourceKey: String): List<RaChapterLineCount>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSegments(entities: List<RaSegmentEntity>)

    @Query("delete from ra_segment where analysisId = :analysisId")
    suspend fun deleteSegments(analysisId: String)

    @Query("delete from ra_segment where analysisId in (:analysisIds)")
    suspend fun deleteSegmentsByAnalysisIds(analysisIds: List<String>)

    @Query("delete from ra_segment where bookKey = :bookKey")
    suspend fun deleteSegmentsOfBook(bookKey: String)

    @Query("update ra_segment set characterId = :characterId, roleType = :roleType, surfaceName = :surfaceName, source = 'user', updatedAt = :updatedAt where bookKey = :bookKey and chapterIndex = :chapterIndex and id in (:ids)")
    suspend fun assignSegments(bookKey: String, chapterIndex: Int, ids: List<String>, characterId: String?, roleType: String, surfaceName: String, updatedAt: Long)

    // ---------------- 手动逐句覆盖 ----------------

    @Query("select * from ra_segment_override where bookKey = :bookKey and chapterIndex = :chapterIndex")
    suspend fun overrides(bookKey: String, chapterIndex: Int): List<RaSegmentOverrideEntity>

    @Query("select * from ra_segment_override where bookKey = :bookKey")
    suspend fun overridesOfBook(bookKey: String): List<RaSegmentOverrideEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOverride(entity: RaSegmentOverrideEntity)

    @Query("delete from ra_segment_override where bookKey = :bookKey and chapterIndex in (:chapters)")
    suspend fun deleteOverridesOfChapters(bookKey: String, chapters: List<Int>)

    @Query("delete from ra_segment_override where bookKey = :bookKey")
    suspend fun deleteOverridesOfBook(bookKey: String)
}
