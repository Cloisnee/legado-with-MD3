package io.legado.app.data.dao.readaloud

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.legado.app.data.entities.readaloud.RaCardChangeEntity
import io.legado.app.data.entities.readaloud.RaCardEntity
import io.legado.app.data.entities.readaloud.RaCardLinkEntity
import io.legado.app.data.entities.readaloud.RaCardRedirectEntity
import io.legado.app.data.entities.readaloud.RaCardVersionEntity
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity

/** No document, design prompt, voice credentials or image history on the list path. */
data class ActorIndexRow(
    val internalId: String, val cardId: String, val displayName: String, val aliasesJson: String,
    val roleType: String, val gender: String, val ageBand: String, val summaryText: String,
    val portraitPath: String, val userEdited: Boolean, val lastChapter: Int, val appearanceCount: Int,
    val status: String, val voiceTag: String?, val voiceMode: String?,
)

/** Room116 · 人物卡与版本/关联/重定向/声线/变更。所有写操作由仓库事务包裹。 */
@Dao
interface CharacterCardDao {

    @Query("""SELECT c.internalId,c.cardId,c.displayName,c.aliasesJson,c.roleType,c.gender,c.ageBand,
        c.summaryText,c.portraitPath,c.userEdited,c.lastChapter,c.appearanceCount,c.status,v.voiceTag,v.voiceMode
        FROM ra_card c LEFT JOIN ra_card_voice v ON v.bookKey=c.bookKey AND v.internalCardId=c.internalId
        WHERE c.bookKey=:book AND c.status='ACTIVE' ORDER BY c.cardNumber""")
    suspend fun actorIndex(book: String): List<ActorIndexRow>

    @Query("""SELECT c.internalId,c.cardId,c.displayName,c.aliasesJson,c.roleType,c.gender,c.ageBand,
        c.summaryText,c.portraitPath,c.userEdited,c.lastChapter,c.appearanceCount,c.status,v.voiceTag,v.voiceMode
        FROM ra_card c LEFT JOIN ra_card_voice v ON v.bookKey=c.bookKey AND v.internalCardId=c.internalId
        WHERE c.bookKey=:book AND c.status='ACTIVE' AND c.internalId IN (:ids) ORDER BY c.cardNumber""")
    suspend fun actorChanges(book: String, ids: List<String>): List<ActorIndexRow>

    // ---------------- 卡（head） ----------------

    @Query("select * from ra_card where internalId = :internalId limit 1")
    suspend fun cardByInternalId(internalId: String): RaCardEntity?

    @Query("select * from ra_card where bookKey = :bookKey and cardId = :cardId limit 1")
    suspend fun cardByOfficialId(bookKey: String, cardId: String): RaCardEntity?

    @Query("select * from ra_card where bookKey = :bookKey and status != 'MERGED' order by cardNumber")
    suspend fun cards(bookKey: String): List<RaCardEntity>

    @Query("select * from ra_card where bookKey = :bookKey order by cardNumber")
    suspend fun allCards(bookKey: String): List<RaCardEntity>

    @Query("select * from ra_card where bookKey = :bookKey and status = 'ACTIVE' order by cardNumber")
    suspend fun activeCards(bookKey: String): List<RaCardEntity>

    @Query("select * from ra_card where bookKey = :bookKey and displayName = :name and status != 'MERGED'")
    suspend fun cardsByName(bookKey: String, name: String): List<RaCardEntity>

    @Query("select max(cardNumber) from ra_card where bookKey = :bookKey")
    suspend fun maxCardNumber(bookKey: String): Int?

    @Query("select distinct bookKey from ra_card")
    suspend fun distinctBookKeys(): List<String>

    @Query("select count(*) from ra_card where bookKey = :bookKey")
    suspend fun countCards(bookKey: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCard(entity: RaCardEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCards(entities: List<RaCardEntity>)

    @androidx.annotation.VisibleForTesting
    @androidx.room.Upsert
    suspend fun upsertCard(entity: RaCardEntity)

    // Production writes must not delete/reinsert a head or resurrect a deleted identity.
    @androidx.room.Update(onConflict = OnConflictStrategy.ABORT)
    suspend fun updateExistingCard(entity: RaCardEntity): Int

    suspend fun saveExistingCard(entity: RaCardEntity) {
        check(updateExistingCard(entity) == 1) { "待更新的人物卡不存在" }
    }

    @Query(
        "update ra_card set displayName = :displayName, roleType = :roleType, gender = :gender, " +
            "ageBand = :ageBand, aliasesJson = :aliasesJson, hasOpenDoubts = :hasOpenDoubts, " +
            "cardDocumentJson = :documentJson, summaryText = :summary, lastChapter = :lastChapter, currentChapter = :currentChapter, " +
            "appearanceCount = :appearanceCount, cardRevision = cardRevision + 1, updatedAt = :updatedAt " +
            "where internalId = :internalId",
    )
    suspend fun updateHead(
        internalId: String,
        displayName: String,
        roleType: String,
        gender: String,
        ageBand: String,
        aliasesJson: String,
        hasOpenDoubts: Boolean,
        documentJson: String,
        lastChapter: Int,
        currentChapter: Int,
        appearanceCount: Int,
        updatedAt: Long,
        summary: String = io.legado.app.data.repository.RaJsonCodec.decode<io.legado.app.domain.model.readaloud.cards.CardDocument>(documentJson).summary.text,
    )

    @Query("update ra_card set status = :status, updatedAt = :updatedAt where internalId = :internalId")
    suspend fun updateStatus(internalId: String, status: String, updatedAt: Long)

    @Query("update ra_card set portraitPath = :path, userEdited = 1, updatedAt = :updatedAt where internalId = :internalId")
    suspend fun updatePortrait(internalId: String, path: String, updatedAt: Long)

    @Query("update ra_card set portraitPath=:newPath,updatedAt=:updatedAt where internalId=:internalId and portraitPath=:oldPath")
    suspend fun replacePortraitIfSame(internalId:String,oldPath:String,newPath:String,updatedAt:Long):Int

    @Query("update ra_card set userEdited = 1, cardRevision = cardRevision + 1, updatedAt = :updatedAt where internalId = :internalId")
    suspend fun markUserEdited(internalId: String, updatedAt: Long)

    @Query("delete from ra_card where internalId = :internalId")
    suspend fun deleteCard(internalId: String)

    @Query("delete from ra_card_version where bookKey=:book and internalCardId=:actor")
    suspend fun deleteActorVersions(book: String, actor: String)

    @Query("delete from ra_card_change where bookKey=:book and id=:change")
    suspend fun deleteChange(book: String, change: String)

    @Query("select count(*) from ra_card_voice where designProviderId=:owner and cloudVoiceId=:slot and bookKey!=:book")
    suspend fun sharedCloudCount(book: String, owner: String, slot: String): Int

    @Query("delete from ra_card where bookKey = :bookKey")
    suspend fun deleteCardsOfBook(bookKey: String)

    // ---------------- 版本快照 ----------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertVersion(entity: RaCardVersionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertVersions(entities: List<RaCardVersionEntity>)

    @Query(
        "select * from ra_card_version where bookKey = :bookKey and internalCardId = :internalCardId " +
            "and chapterIndex = :chapterIndex order by isCurrent desc, createdAt desc limit 1",
    )
    suspend fun versionAt(bookKey: String, internalCardId: String, chapterIndex: Int): RaCardVersionEntity?

    @Query(
        "select * from ra_card_version where bookKey = :bookKey and chapterIndex = :chapterIndex " +
            "and isCurrent = 1",
    )
    suspend fun currentVersionsAt(bookKey: String, chapterIndex: Int): List<RaCardVersionEntity>

    @Query("select * from ra_card_version where bookKey = :bookKey and cardBuildId = :cardBuildId")
    suspend fun versionsForBuild(bookKey: String, cardBuildId: String): List<RaCardVersionEntity>

    @Query("select * from ra_card_version where bookKey = :bookKey and internalCardId = :internalCardId order by chapterIndex")
    suspend fun versionsOfCard(bookKey: String, internalCardId: String): List<RaCardVersionEntity>

    @Query("select * from ra_card_version where bookKey = :bookKey order by internalCardId, chapterIndex")
    suspend fun versionsOfBook(bookKey: String): List<RaCardVersionEntity>

    @Query(
        "select * from ra_card_version where bookKey = :bookKey and internalCardId = :internalCardId " +
            "and chapterIndex < :chapterIndex and isCurrent = 1 order by chapterIndex desc, createdAt desc limit 1",
    )
    suspend fun latestVersionBefore(bookKey: String, internalCardId: String, chapterIndex: Int): RaCardVersionEntity?

    @Query(
        "select * from ra_card_version where bookKey = :bookKey and internalCardId = :internalCardId " +
            "and isCurrent = 1 order by chapterIndex desc, createdAt desc limit 1",
    )
    suspend fun latestVersion(bookKey: String, internalCardId: String): RaCardVersionEntity?

    @Query("update ra_card_version set isCurrent = 0 where bookKey = :bookKey and chapterIndex = :chapterIndex")
    suspend fun retireVersionsAt(bookKey: String, chapterIndex: Int)

    @Query("update ra_card_version set isCurrent = 0 where bookKey = :bookKey and cardBuildId in (:buildIds)")
    suspend fun retireBuildVersions(bookKey: String, buildIds: List<String>)

    @Query("delete from ra_card_version where bookKey = :bookKey and chapterIndex >= :fromChapter")
    suspend fun deleteVersionsFrom(bookKey: String, fromChapter: Int)

    @Query("delete from ra_card_version where bookKey = :bookKey")
    suspend fun deleteVersionsOfBook(bookKey: String)

    // ---------------- 关联边 ----------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLink(entity: RaCardLinkEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLinks(entities: List<RaCardLinkEntity>)

    @Query("select * from ra_card_link where bookKey = :bookKey order by lowCardId, highCardId")
    suspend fun linksOfBook(bookKey: String): List<RaCardLinkEntity>

    @Query(
        "select * from ra_card_link where bookKey = :bookKey and (lowCardId = :cardId or highCardId = :cardId) " +
            "order by lowCardId, highCardId",
    )
    suspend fun linksOfCard(bookKey: String, cardId: String): List<RaCardLinkEntity>

    @Query("delete from ra_card_link where bookKey = :bookKey and (lowCardId = :cardId or highCardId = :cardId)")
    suspend fun deleteLinksOfCard(bookKey: String, cardId: String)

    @Query("delete from ra_card_link where bookKey = :bookKey and lowCardId = :lowCardId and highCardId = :highCardId")
    suspend fun deleteLink(bookKey: String, lowCardId: String, highCardId: String)

    @Query("delete from ra_card_link where bookKey = :bookKey and sourceChapter >= :fromChapter")
    suspend fun deleteLinksFrom(bookKey: String, fromChapter: Int)

    @Query("delete from ra_card_link where bookKey = :bookKey")
    suspend fun deleteLinksOfBook(bookKey: String)

    // ---------------- 重定向 ----------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRedirect(entity: RaCardRedirectEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRedirects(entities: List<RaCardRedirectEntity>)

    @Query("select * from ra_card_redirect where fromCardId = :fromCardId limit 1")
    suspend fun redirect(fromCardId: String): RaCardRedirectEntity?

    @Query("select * from ra_card_redirect where bookKey = :bookKey and toCardId = :id order by createdAt desc, fromCardId")
    suspend fun redirectsTo(bookKey: String, id: String): List<RaCardRedirectEntity>

    @Query("delete from ra_card_redirect where fromCardId = :fromCardId and bookKey = :bookKey")
    suspend fun deleteRedirect(bookKey: String, fromCardId: String)

    @Query("select * from ra_card_redirect where bookKey = :bookKey order by createdAt")
    suspend fun redirectsOfBook(bookKey: String): List<RaCardRedirectEntity>

    @Query("delete from ra_card_redirect where bookKey = :bookKey and createdChapter >= :fromChapter")
    suspend fun deleteRedirectsFrom(bookKey: String, fromChapter: Int)

    @Query("delete from ra_card_redirect where bookKey = :bookKey")
    suspend fun deleteRedirectsOfBook(bookKey: String)

    // ---------------- 声线（严格一卡一行） ----------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertVoice(entity: RaCardVoiceEntity)

    @Query("select * from ra_card_voice where internalCardId = :internalCardId limit 1")
    suspend fun voice(internalCardId: String): RaCardVoiceEntity?

    @Query("select * from ra_card_voice where bookKey = :bookKey order by internalCardId")
    suspend fun voicesOfBook(bookKey: String): List<RaCardVoiceEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM ra_card_voice WHERE designProviderId=:owner AND cloudVoiceId=:slot)")
    suspend fun cloudOccupied(owner: String, slot: String): Boolean

    @Query("select * from ra_card_voice where voiceMode != 'pool' and localRefPath != ''")
    suspend fun boundReferenceAudio(): List<RaCardVoiceEntity>

    @Query("delete from ra_card_voice where internalCardId = :internalCardId")
    suspend fun deleteVoice(internalCardId: String)

    @Query("delete from ra_card_voice where bookKey = :bookKey")
    suspend fun deleteVoicesOfBook(bookKey: String)

    @Query("delete from ra_card_change where bookKey=:book and requestKey=:build and source='ai' and chapterIndex=:chapter")
    suspend fun retireChanges(book: String, build: String, chapter: Int)

    @Query("delete from ra_card_change where bookKey=:book and requestKey=:build and source='ai' and op in ('MENTION','APPEAR')")
    suspend fun clearAppearances(book: String, build: String)

    @Query("update ra_card set appearanceCount=:count, lastChapter=:last where bookKey=:book and internalId=:id")
    suspend fun updatePresence(book: String, id: String, count: Int, last: Int)

    // ---------------- 变更记录 ----------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChange(entity: RaCardChangeEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChanges(entities: List<RaCardChangeEntity>)

    @Query(
        "select * from ra_card_change where bookKey = :bookKey and internalCardId = :internalCardId " +
            "order by chapterIndex desc, createdAt desc",
    )
    suspend fun changesOfCard(bookKey: String, internalCardId: String): List<RaCardChangeEntity>

    @Query("select * from ra_card_change where bookKey = :bookKey order by createdAt")
    suspend fun allChangesOfBook(bookKey: String): List<RaCardChangeEntity>

    @Query("delete from ra_card_change where bookKey = :bookKey and chapterIndex >= :fromChapter")
    suspend fun deleteChangesFrom(bookKey: String, fromChapter: Int)

    @Query("delete from ra_card_change where bookKey = :bookKey")
    suspend fun deleteChangesOfBook(bookKey: String)
}
