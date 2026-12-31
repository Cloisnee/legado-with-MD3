package io.legado.app.data.dao.readaloud

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.legado.app.data.entities.readaloud.RaBookVisualStyleEntity
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity

data class PlannedChapter(val chapterIndex: Int, val analysisId: String, val contentHash: String, val directorRevision: Long)

@Dao
interface RaVisualDao {
    @Query("""SELECT b.chapterIndex, a.id AS analysisId, b.contentHash, p.directorRevision FROM ra_chapter_build b
        JOIN ra_chapter_analysis a ON a.id=b.analysisId AND a.bookKey=b.bookKey AND a.chapterIndex=b.chapterIndex
            AND a.cardBuildId=b.cardBuildId AND a.contentHash=b.contentHash AND a.status='RESOLVED'
        JOIN ra_direction_plan p ON p.analysisId=a.id AND p.bookKey=b.bookKey AND p.chapterIndex=b.chapterIndex
            AND p.module='PLAYBACK_BASE' AND p.status='READY' AND p.directorRevision>0
        WHERE b.bookKey=:book AND b.sourceKey=:source AND b.state='SCRIPT_READY'
          AND EXISTS(SELECT 1 FROM ra_storyboard_shot s WHERE s.planId=p.id AND s.analysisId=a.id
            AND s.bookKey=b.bookKey AND s.chapterIndex=b.chapterIndex) ORDER BY b.chapterIndex""")
    suspend fun plannedChapters(book: String, source: String): List<PlannedChapter>

    @Query("""SELECT DISTINCT l.emotionTag FROM ra_direction_line l
        JOIN ra_direction_plan p ON p.id=l.planId AND p.module='LINE_PERFORMANCE'
        JOIN ra_segment s ON s.id=l.segmentId AND s.analysisId=p.analysisId
        JOIN ra_chapter_build b ON b.analysisId=p.analysisId AND b.state='SCRIPT_READY'
        WHERE b.bookKey=:book AND s.characterId=:card""")
    suspend fun speakingEmotions(book: String, card: String): List<String>

    @Query("SELECT * FROM ra_book_visual_style WHERE bookKey=:book AND source='user' AND effectiveChapter=-1")
    suspend fun userLockedStyle(book: String): RaBookVisualStyleEntity?

    @Query("SELECT * FROM ra_book_visual_style WHERE bookKey=:book AND source='ai' AND effectiveChapter<=:chapter ORDER BY effectiveChapter DESC LIMIT 1")
    suspend fun latestAiStyleAtOrBefore(book: String, chapter: Int): RaBookVisualStyleEntity?

    @Query("SELECT * FROM ra_book_visual_style WHERE bookKey=:book ORDER BY effectiveChapter")
    suspend fun stylesOfBook(book: String): List<RaBookVisualStyleEntity>

    @Query("SELECT * FROM ra_storyboard_shot WHERE bookKey=:book ORDER BY chapterIndex, shotNo")
    suspend fun shotsOfBook(book: String): List<RaStoryboardShotEntity>

    @Query("""
        SELECT s.* FROM ra_storyboard_shot s
        JOIN ra_direction_plan p ON p.id = s.planId
        JOIN ra_chapter_build b ON b.analysisId = p.analysisId
        WHERE b.bookKey = :book AND b.sourceKey = :source AND b.chapterIndex = :chapter
          AND p.module = :module AND p.status = 'READY'
        ORDER BY s.shotNo
    """)
    fun observeShots(book: String, source: String, chapter: Int, module: String):
        kotlinx.coroutines.flow.Flow<List<RaStoryboardShotEntity>>

    @Query("SELECT * FROM ra_storyboard_shot WHERE planId=:plan ORDER BY shotNo")
    suspend fun shots(plan: String): List<RaStoryboardShotEntity>

    @Query("SELECT * FROM ra_visual_asset WHERE bookKey=:book ORDER BY effectiveChapter, appearanceVersion")
    suspend fun assetsOfBook(book: String): List<RaVisualAssetEntity>

    @Query("SELECT * FROM ra_visual_asset WHERE bookKey=:book AND kind='portrait_base' AND status='READY' AND filePath!='' ORDER BY effectiveChapter, appearanceVersion")
    suspend fun covers(book: String): List<RaVisualAssetEntity>

    @Query("SELECT * FROM ra_visual_asset WHERE bookKey=:book AND id IN (:ids)")
    suspend fun changedImages(book: String, ids: List<String>): List<RaVisualAssetEntity>

    @Query("""SELECT DISTINCT b.chapterIndex FROM ra_chapter_build b
        JOIN ra_direction_plan p ON p.analysisId=b.analysisId AND p.module='PLAYBACK_BASE' AND p.status='READY'
        JOIN ra_storyboard_shot s ON s.planId=p.id AND s.analysisId=b.analysisId
        WHERE b.bookKey=:book AND b.sourceKey=:source AND b.state='SCRIPT_READY'
          AND s.bookKey=b.bookKey AND s.chapterIndex=b.chapterIndex ORDER BY b.chapterIndex""")
    suspend fun publishedShots(book: String, source: String): List<Int>

    @Query("""SELECT id,bookKey,kind,internalCardId,appearanceVersion,effectiveChapter,emotionBucket,
        styleCardId,changeSummary,'' AS promptText,referenceAssetId,status,filePath,width,height,modelId,source,
        failReason,createdAt,updatedAt FROM ra_visual_asset WHERE bookKey=:book ORDER BY effectiveChapter, appearanceVersion""")
    suspend fun thumbnails(book: String): List<RaVisualAssetEntity>

    @Query("""SELECT * FROM ra_visual_asset WHERE bookKey=:book AND internalCardId=:id
        ORDER BY appearanceVersion,emotionBucket,id LIMIT 64 OFFSET :offset""")
    suspend fun page(book: String, id: String, offset: Int): List<RaVisualAssetEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveStyle(row: RaBookVisualStyleEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveShots(rows: List<RaStoryboardShotEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveAssets(rows: List<RaVisualAssetEntity>)

    @Query("UPDATE ra_visual_asset SET status=:status,filePath=:path,width=:width,height=:height,modelId=:modelId,failReason=:reason,updatedAt=:updated WHERE id=:id AND source!='user'")
    suspend fun updateGeneratedAsset(id:String,status:String,path:String,width:Int,height:Int,modelId:String,reason:String,updated:Long):Int

    @Query("UPDATE ra_visual_asset SET status='GENERATING',styleCardId=:style,changeSummary=:summary,failReason='',promptText=:prompt,referenceAssetId=:reference,updatedAt=:updated WHERE id=:id AND source!='user' AND status IN ('PENDING','FAILED')")
    suspend fun claimGeneratedAsset(id:String,prompt:String,reference:String?,style:String,summary:String,updated:Long):Int

    @Query("UPDATE ra_visual_asset SET status='FAILED',filePath='',width=0,height=0,modelId='',failReason=:reason,updatedAt=:updated WHERE id=:id AND source!='user' AND status!='READY'")
    suspend fun failGeneratedAsset(id:String,reason:String,updated:Long):Int

    @Query("UPDATE ra_visual_asset SET status=:status,promptText=:prompt,failReason='',updatedAt=:updated WHERE id=:id AND source!='user'")
    suspend fun resetGeneratedAsset(id:String,status:String,prompt:String,updated:Long):Int

    @Query("UPDATE ra_visual_asset SET status='READY',filePath=:path,width=:width,height=:height,modelId='user',source='user',failReason='',updatedAt=:updated WHERE id=:id")
    suspend fun updateUserAsset(id:String,path:String,width:Int,height:Int,updated:Long):Int

    @Query("DELETE FROM ra_visual_asset WHERE id=:id")
    suspend fun deleteAsset(id:String):Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAssetIfMissing(row:RaVisualAssetEntity):Long

    @Query("SELECT * FROM ra_visual_asset WHERE id=:id LIMIT 1")
    suspend fun asset(id:String):RaVisualAssetEntity?

    @Query("UPDATE ra_storyboard_shot SET status=:status,imagePath=:path,modelId=:modelId,failReason=:reason,updatedAt=:updated WHERE id=:id AND modelId!='user'")
    suspend fun updateShotGenerated(id:String,status:String,path:String,modelId:String,reason:String,updated:Long):Int

    @Query("UPDATE ra_storyboard_shot SET status='FAILED',failReason=:reason,updatedAt=:updated WHERE id=:id AND modelId!='user'")
    suspend fun failShotGenerated(id:String,reason:String,updated:Long):Int

    @Query("UPDATE ra_storyboard_shot SET imagePrompt=:prompt,updatedAt=:updated WHERE id=:id AND modelId!='user'")
    suspend fun updateShotPrompt(id:String,prompt:String,updated:Long):Int

    @Query("UPDATE ra_storyboard_shot SET status='READY',imagePath=:path,modelId='user',failReason='',updatedAt=:updated WHERE id=:id")
    suspend fun updateShotUser(id:String,path:String,updated:Long):Int

    @Query("UPDATE ra_storyboard_shot SET status='PLANNED',imagePath='',modelId='',failReason='',updatedAt=:updated WHERE id=:id")
    suspend fun clearShotImage(id:String,updated:Long):Int

    @Query("UPDATE ra_storyboard_shot SET status='GENERATING',styleCardId=:style,failReason='',updatedAt=:updated WHERE id=:id AND modelId!='user' AND status IN ('PLANNED','PENDING','FAILED')")
    suspend fun claimShot(id:String,style:String,updated:Long):Int

    @Query("SELECT * FROM ra_storyboard_shot WHERE id=:id LIMIT 1")
    suspend fun shot(id:String):RaStoryboardShotEntity?

    @Query("DELETE FROM ra_storyboard_shot WHERE planId=:plan")
    suspend fun deleteShots(plan: String)

    @Query("DELETE FROM ra_book_visual_style WHERE bookKey=:book AND (effectiveChapter IN (:chapters) OR effectiveChapter>=:start)")
    suspend fun deleteStyles(book: String, chapters: List<Int>, start: Int?)

    @Query("DELETE FROM ra_storyboard_shot WHERE bookKey=:book AND (chapterIndex IN (:chapters) OR chapterIndex>=:start)")
    suspend fun deleteShots(book: String, chapters: List<Int>, start: Int?)

    @Query("DELETE FROM ra_visual_asset WHERE bookKey=:book AND (effectiveChapter IN (:chapters) OR effectiveChapter>=:start)")
    suspend fun deleteAssets(book: String, chapters: List<Int>, start: Int?)
}
