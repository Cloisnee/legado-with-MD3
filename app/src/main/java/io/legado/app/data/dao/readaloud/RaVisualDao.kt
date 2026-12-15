package io.legado.app.data.dao.readaloud

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.legado.app.data.entities.readaloud.RaBookVisualStyleEntity
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity

@Dao
interface RaVisualDao {
    @Query("SELECT * FROM ra_book_visual_style WHERE bookKey=:book AND source='user' AND effectiveChapter=-1")
    suspend fun userLockedStyle(book: String): RaBookVisualStyleEntity?

    @Query("SELECT * FROM ra_book_visual_style WHERE bookKey=:book AND source='ai' AND effectiveChapter<=:chapter ORDER BY effectiveChapter DESC LIMIT 1")
    suspend fun latestAiStyleAtOrBefore(book: String, chapter: Int): RaBookVisualStyleEntity?

    @Query("SELECT * FROM ra_book_visual_style WHERE bookKey=:book ORDER BY effectiveChapter")
    suspend fun stylesOfBook(book: String): List<RaBookVisualStyleEntity>

    @Query("SELECT * FROM ra_storyboard_shot WHERE bookKey=:book ORDER BY chapterIndex, shotNo")
    suspend fun shotsOfBook(book: String): List<RaStoryboardShotEntity>

    @Query("SELECT * FROM ra_storyboard_shot WHERE planId=:plan ORDER BY shotNo")
    suspend fun shots(plan: String): List<RaStoryboardShotEntity>

    @Query("SELECT * FROM ra_visual_asset WHERE bookKey=:book ORDER BY effectiveChapter, appearanceVersion")
    suspend fun assetsOfBook(book: String): List<RaVisualAssetEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveStyle(row: RaBookVisualStyleEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveShots(rows: List<RaStoryboardShotEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveAssets(rows: List<RaVisualAssetEntity>)

    @Query("DELETE FROM ra_storyboard_shot WHERE planId=:plan")
    suspend fun deleteShots(plan: String)

    @Query("DELETE FROM ra_visual_asset WHERE bookKey=:book AND effectiveChapter=:chapter AND kind='portrait_appearance' AND status='PENDING' AND source='ai'")
    suspend fun clearPending(book: String, chapter: Int)

    @Query("DELETE FROM ra_book_visual_style WHERE bookKey=:book AND (effectiveChapter IN (:chapters) OR effectiveChapter>=:start)")
    suspend fun deleteStyles(book: String, chapters: List<Int>, start: Int?)

    @Query("DELETE FROM ra_storyboard_shot WHERE bookKey=:book AND (chapterIndex IN (:chapters) OR chapterIndex>=:start)")
    suspend fun deleteShots(book: String, chapters: List<Int>, start: Int?)

    @Query("DELETE FROM ra_visual_asset WHERE bookKey=:book AND (effectiveChapter IN (:chapters) OR effectiveChapter>=:start)")
    suspend fun deleteAssets(book: String, chapters: List<Int>, start: Int?)
}
