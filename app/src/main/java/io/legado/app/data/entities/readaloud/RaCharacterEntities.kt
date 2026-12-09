package io.legado.app.data.entities.readaloud

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Entity(
    tableName = "ra_character",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey", "status"]),
        Index(value = ["bookKey", "displayName"]),
    ],
)
@Serializable
data class RaCharacterEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("displayName") val displayName: String,
    @ColumnInfo(defaultValue = "核心")
    @SerialName("roleType") val roleType: String = "核心",
    @ColumnInfo(defaultValue = "男")
    @SerialName("gender") val gender: String = "男",
    @ColumnInfo(defaultValue = "男青年")
    @SerialName("ageBand") val ageBand: String = "青年",
    @SerialName("status") val status: String,
    @ColumnInfo(defaultValue = "0")
    @SerialName("firstChapter") val firstChapter: Int = 0,
    @ColumnInfo(defaultValue = "0")
    @SerialName("lastChapter") val lastChapter: Int = 0,
    @ColumnInfo(defaultValue = "0")
    @SerialName("appearanceCount") val appearanceCount: Int = 0,
    @ColumnInfo(defaultValue = "0")
    @SerialName("userEdited") val userEdited: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    @SerialName("identityRevision") val identityRevision: Long = 0L,
    /** ROOM114：故事内状态（存续/已终结/身份反转/待确认），与库状态 ACTIVE/MERGED 分列。 */
    @ColumnInfo(defaultValue = "存续")
    @SerialName("storyStatus") val storyStatus: String = "存续",
    @ColumnInfo(defaultValue = "")
    @SerialName("pinyin") val pinyin: String = "",
    /** 受管寸照路径 `<baseDir>/data/portraits/<bookKey>/<characterId>.webp`。 */
    @ColumnInfo(defaultValue = "")
    @SerialName("portraitPath") val portraitPath: String = "",
    @ColumnInfo(defaultValue = "存疑")
    @SerialName("genderState") val genderState: String = "存疑",
    @ColumnInfo(defaultValue = "")
    @SerialName("genderGrade") val genderGrade: String = "",
    @ColumnInfo(defaultValue = "存疑")
    @SerialName("ageState") val ageState: String = "存疑",
    @ColumnInfo(defaultValue = "")
    @SerialName("ageGrade") val ageGrade: String = "",
    @ColumnInfo(defaultValue = "0")
    @SerialName("entityConfidence") val entityConfidence: Float = 0f,
    @ColumnInfo(defaultValue = "-1")
    @SerialName("archiveWatermarkChapter") val archiveWatermarkChapter: Int = -1,
    @ColumnInfo(defaultValue = "0")
    @SerialName("archiveUpdatedAt") val archiveUpdatedAt: Long = 0L,
    @ColumnInfo(defaultValue = "")
    @SerialName("archiveUpdatedBy") val archiveUpdatedBy: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_character_alias",
    primaryKeys = ["bookKey", "normalized", "characterId"],
    indices = [
        Index(value = ["characterId"]),
        Index(value = ["bookKey", "normalized"]),
    ],
)
@Serializable
data class RaCharacterAliasEntity(
    @SerialName("bookKey") val bookKey: String,
    @SerialName("normalized") val normalized: String,
    @SerialName("characterId") val characterId: String,
    @SerialName("surface") val surface: String,
    @ColumnInfo(defaultValue = "ai")
    @SerialName("source") val source: String = "ai",
    @ColumnInfo(defaultValue = "0")
    @SerialName("isGeneric") val isGeneric: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    @SerialName("firstChapter") val firstChapter: Int = 0,
    /** ROOM114：昵称/排行称谓/头衔/绰号/化名/剧情身份/自称/其他。 */
    @ColumnInfo(defaultValue = "其他")
    @SerialName("aliasType") val aliasType: String = "其他",
    /** 已合并 / 存疑待裁 / 已拒绝 */
    @ColumnInfo(defaultValue = "已合并")
    @SerialName("status") val status: String = "已合并",
    @ColumnInfo(defaultValue = "B")
    @SerialName("grade") val grade: String = "B",
    @ColumnInfo(defaultValue = "[]")
    @SerialName("evidenceIdsJson") val evidenceIdsJson: String = "[]",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_attribute_obs",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["characterId"]),
        Index(value = ["bookKey", "key"]),
    ],
)
@Serializable
data class RaAttributeObsEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("characterId") val characterId: String,
    @SerialName("key") val key: String,
    @SerialName("value") val value: String,
    @ColumnInfo(defaultValue = "0")
    @SerialName("fromChapter") val fromChapter: Int = 0,
    @ColumnInfo(defaultValue = "")
    @SerialName("evidenceId") val evidenceId: String = "",
    /** explicit / inferred / user / default */
    @SerialName("source") val source: String,
    @ColumnInfo(defaultValue = "1")
    @SerialName("confidence") val confidence: Float = 1f,
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_relation_obs",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["characterId"]),
        Index(value = ["targetCharacterId"]),
        Index(value = ["bookKey"]),
    ],
)
@Serializable
data class RaRelationObsEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("characterId") val characterId: String,
    @SerialName("relation") val relation: String,
    @SerialName("targetCharacterId") val targetCharacterId: String? = null,
    @ColumnInfo(defaultValue = "")
    @SerialName("targetText") val targetText: String = "",
    @ColumnInfo(defaultValue = "0")
    @SerialName("fromChapter") val fromChapter: Int = 0,
    @ColumnInfo(defaultValue = "")
    @SerialName("evidenceId") val evidenceId: String = "",
    /** ROOM114：单向/双向。 */
    @ColumnInfo(defaultValue = "单向")
    @SerialName("direction") val direction: String = "单向",
    @ColumnInfo(defaultValue = "")
    @SerialName("strength") val strength: String = "",
    @ColumnInfo(defaultValue = "-1")
    @SerialName("toChapter") val toChapter: Int = -1,
    @ColumnInfo(defaultValue = "B")
    @SerialName("grade") val grade: String = "B",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_identity_link",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey", "aCharacterId"]),
        Index(value = ["bookKey", "bCharacterId"]),
    ],
)
@Serializable
data class RaIdentityLinkEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    /** 规范化为 aCharacterId < bCharacterId */
    @SerialName("aCharacterId") val aCharacterId: String,
    @SerialName("bCharacterId") val bCharacterId: String,
    @SerialName("kind") val kind: String,
    @SerialName("source") val source: String,
    @ColumnInfo(defaultValue = "[]")
    @SerialName("evidenceIds") val evidenceIds: String = "[]",
    @ColumnInfo(defaultValue = "")
    @SerialName("decisionId") val decisionId: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_identity_decision",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey", "createdAt"]),
        Index(value = ["localSpeakerId"]),
    ],
)
@Serializable
data class RaIdentityDecisionEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("localSpeakerId") val localSpeakerId: String,
    @ColumnInfo(defaultValue = "[]")
    @SerialName("candidateIds") val candidateIds: String = "[]",
    @SerialName("verdict") val verdict: String,
    @SerialName("chosenCharacterId") val chosenCharacterId: String? = null,
    @ColumnInfo(defaultValue = "0")
    @SerialName("confidence") val confidence: Float = 0f,
    @ColumnInfo(defaultValue = "")
    @SerialName("reason") val reason: String = "",
    @ColumnInfo(defaultValue = "[]")
    @SerialName("evidenceIds") val evidenceIds: String = "[]",
    @ColumnInfo(defaultValue = "")
    @SerialName("modelId") val modelId: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_character_redirect",
    primaryKeys = ["fromCharacterId"],
    indices = [Index(value = ["toCharacterId"])],
)
@Serializable
data class RaCharacterRedirectEntity(
    @SerialName("fromCharacterId") val fromCharacterId: String,
    @SerialName("toCharacterId") val toCharacterId: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("reason") val reason: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_voice_profile",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey", "characterId"]),
        Index(value = ["bookKey", "voiceTag"]),
        Index(value = ["bookKey", "characterId", "kind", "stateKey"]),
    ],
)
@Serializable
data class RaVoiceProfileEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("characterId") val characterId: String,
    @SerialName("kind") val kind: String,
    @SerialName("label") val label: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("castingKey") val castingKey: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("voiceTag") val voiceTag: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("voiceEntryId") val voiceEntryId: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("rangeJson") val rangeJson: String = "",
    @ColumnInfo(defaultValue = "0")
    @SerialName("locked") val locked: Boolean = false,
    @ColumnInfo(defaultValue = "auto")
    @SerialName("source") val source: String = "auto",
    @ColumnInfo(defaultValue = "0")
    @SerialName("voiceRevision") val voiceRevision: Long = 0L,
    /** ROOM114：`<kind>|<targetGender>|<targetAgeBand>|<normLabel>`，同人物同声态去重复用。 */
    @ColumnInfo(defaultValue = "")
    @SerialName("stateKey") val stateKey: String = "",
    @ColumnInfo(defaultValue = "[]")
    @SerialName("evidenceIdsJson") val evidenceIdsJson: String = "[]",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)
