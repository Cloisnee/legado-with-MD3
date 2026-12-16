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

    @Query("UPDATE ra_visual_asset SET status=:status,filePath=:path,width=:width,height=:height,modelId=:modelId,failReason=:reason,updatedAt=:updated WHERE id=:id AND source!='user'")
    suspend fun updateGeneratedAsset(id:String,status:String,path:String,width:Int,height:Int,modelId:String,reason:String,updated:Long):Int

    @Query("UPDATE ra_visual_asset SET status='GENERATING',failReason='',updatedAt=:updated WHERE id=:id AND source!='user' AND status IN ('PENDING','FAILED')")
    suspend fun claimGeneratedAsset(id:String,updated:Long):Int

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

    @Query("DELETE FROM ra_storyboard_shot WHERE id=:id")
    suspend fun deleteShot(id:String):Int

    @Query("UPDATE ra_storyboard_shot SET status='GENERATING',failReason='',updatedAt=:updated WHERE id=:id AND modelId!='user' AND status IN ('PLANNED','FAILED')")
    suspend fun claimShot(id:String,updated:Long):Int

    @Query("SELECT * FROM ra_storyboard_shot WHERE id=:id LIMIT 1")
    suspend fun shot(id:String):RaStoryboardShotEntity?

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
