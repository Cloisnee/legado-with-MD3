package io.legado.app.data.entities.readaloud

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Room116 · 先人后话人物卡核心表。
 *
 * 严格一卡一身份主语：内部 UUID 是数据库与外键唯一键，`cardId`（正式编号_n）只做本书业务编号。
 * 名字永远不是唯一键；关联边独立成表，不复制一整族档案。
 */

/** 当前有效卡（head）。剧情版本推进只由本章 version 的事务更新，避免未来章倒灌。 */
@Entity(
    tableName = "ra_card",
    primaryKeys = ["internalId"],
    indices = [
        Index(value = ["bookKey", "cardId"], unique = true),
        Index(value = ["bookKey", "status"]),
        Index(value = ["bookKey", "displayName"]),
    ],
)
@Serializable
data class RaCardEntity(
    @SerialName("internalId") val internalId: String,
    @SerialName("bookKey") val bookKey: String,
    /** 正式编号_n；永不复用。 */
    @SerialName("cardId") val cardId: String,
    @SerialName("cardNumber") val cardNumber: Int,
    @SerialName("displayName") val displayName: String,
    @ColumnInfo(defaultValue = "核心")
    @SerialName("roleType") val roleType: String = "核心",
    @ColumnInfo(defaultValue = "男")
    @SerialName("gender") val gender: String = "男",
    @ColumnInfo(defaultValue = "青年")
    @SerialName("ageBand") val ageBand: String = "青年",
    @ColumnInfo(defaultValue = "[]")
    @SerialName("aliasesJson") val aliasesJson: String = "[]",
    @ColumnInfo(defaultValue = "0")
    @SerialName("hasOpenDoubts") val hasOpenDoubts: Boolean = false,
    @SerialName("cardDocumentJson") val cardDocumentJson: String,
    @ColumnInfo(defaultValue = "0")
    @SerialName("firstChapter") val firstChapter: Int = 0,
    @ColumnInfo(defaultValue = "0")
    @SerialName("lastChapter") val lastChapter: Int = 0,
    @ColumnInfo(defaultValue = "0")
    @SerialName("currentChapter") val currentChapter: Int = 0,
    @ColumnInfo(defaultValue = "1")
    @SerialName("appearanceCount") val appearanceCount: Int = 1,
    @ColumnInfo(defaultValue = "1")
    @SerialName("cardRevision") val cardRevision: Long = 1L,
    @ColumnInfo(defaultValue = "")
    @SerialName("portraitPath") val portraitPath: String = "",
    @ColumnInfo(defaultValue = "0")
    @SerialName("userEdited") val userEdited: Boolean = false,
    @ColumnInfo(defaultValue = "ACTIVE")
    @SerialName("status") val status: String = "ACTIVE",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
    @SerialName("summaryText") val summaryText: String = "",
    @SerialName("firstAppearanceIndex") val firstAppearanceIndex: Int? = null,
    @SerialName("firstAppearanceLabel") val firstAppearanceLabel: String = "",
    @SerialName("typeOrigin") val typeOrigin: String = "",
)

/** 当章完整卡快照：AI 提示词与 asOf 读取只认这里，不回读未来 head。 */
@Entity(
    tableName = "ra_card_version",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey", "internalCardId", "chapterIndex", "cardBuildId"], unique = true),
        Index(value = ["bookKey", "chapterIndex", "isCurrent"]),
    ],
)
@Serializable
data class RaCardVersionEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("internalCardId") val internalCardId: String,
    @SerialName("cardId") val cardId: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("cardBuildId") val cardBuildId: String,
    @SerialName("displayName") val displayName: String,
    @SerialName("roleType") val roleType: String,
    @SerialName("gender") val gender: String,
    @SerialName("ageBand") val ageBand: String,
    @ColumnInfo(defaultValue = "[]")
    @SerialName("aliasesJson") val aliasesJson: String = "[]",
    @ColumnInfo(defaultValue = "0")
    @SerialName("hasOpenDoubts") val hasOpenDoubts: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    @SerialName("detailCount") val detailCount: Int = 0,
    @SerialName("cardDocumentJson") val cardDocumentJson: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("inputRevisionHash") val inputRevisionHash: String = "",
    @ColumnInfo(defaultValue = "1")
    @SerialName("isCurrent") val isCurrent: Boolean = true,
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("priorDocumentJson") val priorDocumentJson: String = "",
)

/** 每章建卡发布行：CARDS_READY 的唯一凭据。cardIds 只含本章出场/被提及。 */
@Entity(
    tableName = "ra_chapter_cards",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey", "sourceKey", "chapterIndex", "contentHash"], unique = true),
        Index(value = ["bookKey", "chapterIndex"]),
    ],
)
@Serializable
data class RaChapterCardsEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("sourceKey") val sourceKey: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("contentHash") val contentHash: String,
    @SerialName("cardBuildId") val cardBuildId: String,
    @ColumnInfo(defaultValue = "[]")
    @SerialName("cardIdsJson") val cardIdsJson: String = "[]",
    @ColumnInfo(defaultValue = "{}")
    @SerialName("tempMapJson") val tempMapJson: String = "{}",
    @ColumnInfo(defaultValue = "")
    @SerialName("s1Fingerprint") val s1Fingerprint: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("s2Fingerprint") val s2Fingerprint: String = "",
    @SerialName("status") val status: String,
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

/** 双向关联边：低/高内部ID排序后唯一一行，两端均可读。 */
@Entity(
    tableName = "ra_card_link",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey", "lowCardId", "highCardId"], unique = true),
        Index(value = ["bookKey", "lowCardId"]),
        Index(value = ["bookKey", "highCardId"]),
    ],
)
@Serializable
data class RaCardLinkEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("lowCardId") val lowCardId: String,
    @SerialName("highCardId") val highCardId: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("reason") val reason: String = "",
    @ColumnInfo(defaultValue = "[]")
    @SerialName("refsJson") val refsJson: String = "[]",
    @ColumnInfo(defaultValue = "0")
    @SerialName("sourceChapter") val sourceChapter: Int = 0,
    @ColumnInfo(defaultValue = "ai")
    @SerialName("source") val source: String = "ai",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

/** 合并重定向：旧ID永不复用，解析沿链走到存活卡；无环。 */
@Entity(
    tableName = "ra_card_redirect",
    primaryKeys = ["fromCardId"],
    indices = [Index(value = ["bookKey", "toCardId"])],
)
@Serializable
data class RaCardRedirectEntity(
    @SerialName("fromCardId") val fromCardId: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("toCardId") val toCardId: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("reason") val reason: String = "",
    @ColumnInfo(defaultValue = "ai")
    @SerialName("source") val source: String = "ai",
    @ColumnInfo(defaultValue = "0")
    @SerialName("createdChapter") val createdChapter: Int = 0,
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
)

/** 严格一卡一行声线绑定（PK = internalCardId）。 */
@Entity(
    tableName = "ra_card_voice",
    primaryKeys = ["internalCardId"],
    indices = [Index(value = ["bookKey", "voiceTag"])],
)
@Serializable
data class RaCardVoiceEntity(
    @SerialName("internalCardId") val internalCardId: String,
    @SerialName("bookKey") val bookKey: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("voiceTag") val voiceTag: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("voiceEntryId") val voiceEntryId: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("castingGender") val castingGender: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("castingAge") val castingAge: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("castingRoleType") val castingRoleType: String = "",
    @SerialName("voiceFromCardId") val voiceFromCardId: String? = null,
    @ColumnInfo(defaultValue = "1")
    @SerialName("voiceRevision") val voiceRevision: Long = 1L,
    @ColumnInfo(defaultValue = "0")
    @SerialName("locked") val locked: Boolean = false,
    @ColumnInfo(defaultValue = "auto")
    @SerialName("source") val source: String = "auto",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "pool")
    @SerialName("voiceMode") val voiceMode: String = "pool",
    @ColumnInfo(defaultValue = "")
    @SerialName("localRefPath") val localRefPath: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("refTranscript") val refTranscript: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("cloudVoiceId") val cloudVoiceId: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("designProviderId") val designProviderId: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("designModelId") val designModelId: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("designPromptSnapshot") val designPromptSnapshot: String = "",
)

/** 真实改卡/合并/拆分的最小差异审计；查询不写大快照。 */
@Entity(
    tableName = "ra_card_change",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey", "internalCardId", "chapterIndex"]),
        Index(value = ["bookKey", "requestKey"]),
    ],
)
@Serializable
data class RaCardChangeEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("internalCardId") val internalCardId: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("op") val op: String,
    @ColumnInfo(defaultValue = "{}")
    @SerialName("beforeJson") val beforeJson: String = "{}",
    @ColumnInfo(defaultValue = "{}")
    @SerialName("afterJson") val afterJson: String = "{}",
    @ColumnInfo(defaultValue = "")
    @SerialName("reason") val reason: String = "",
    @ColumnInfo(defaultValue = "[]")
    @SerialName("refsJson") val refsJson: String = "[]",
    @ColumnInfo(defaultValue = "ai")
    @SerialName("source") val source: String = "ai",
    @ColumnInfo(defaultValue = "")
    @SerialName("modelId") val modelId: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("requestKey") val requestKey: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("revertedBy") val revertedBy: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
)
