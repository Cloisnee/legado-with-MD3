package io.legado.app.data.entities.readaloud

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 人物卡阶段断点：CARDS_DRAFT / CARDS_MATCHED / SCRIPT_DRAFT 独立持久化。
 * 一个正文版本、一个代次、一个阶段至多一条有效快照；父摘要串起失效范围。
 */
@Entity(
    tableName = "ra_stage_checkpoint",
    primaryKeys = ["id"],
    indices = [
        Index(
            value = ["bookKey", "sourceKey", "chapterIndex", "contentHash", "stage", "generation"],
            unique = true,
        ),
        Index(value = ["bookKey", "chapterIndex"]),
    ],
)
@Serializable
data class RaStageCheckpointEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("sourceKey") val sourceKey: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("contentHash") val contentHash: String,
    /** CARDS_DRAFT / CARDS_MATCHED / SCRIPT_DRAFT */
    @SerialName("stage") val stage: String,
    @ColumnInfo(defaultValue = "0")
    @SerialName("generation") val generation: Long = 0L,
    @SerialName("semanticVersion") val semanticVersion: String,
    @SerialName("inputFingerprint") val inputFingerprint: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("parentDigest") val parentDigest: String = "",
    @SerialName("payloadJson") val payloadJson: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("modelId") val modelId: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * 用户权威覆盖：字段/事实/别名/关系的锁定、删除抑制与手改值。
 * `subjectKey` 是 characterId；`fieldKey` 是稳定语义键（name/gender/alias:<字>/fact:<evidenceId>/relation:<id>）。
 */
@Entity(
    tableName = "ra_user_override",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey", "subjectKey", "fieldKey"], unique = true),
        Index(value = ["bookKey", "subjectKey"]),
    ],
)
@Serializable
data class RaUserOverrideEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("subjectKey") val subjectKey: String,
    @SerialName("fieldKey") val fieldKey: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("value") val value: String = "",
    @ColumnInfo(defaultValue = "0")
    @SerialName("deleted") val deleted: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    @SerialName("locked") val locked: Boolean = false,
    @ColumnInfo(defaultValue = "user")
    @SerialName("source") val source: String = "user",
    @ColumnInfo(defaultValue = "1")
    @SerialName("revision") val revision: Long = 1L,
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * 可逆身份事件：合并、挂接、拆开、字段修订。撤销是一次追加补偿事件，不做全库回档。
 */
@Entity(
    tableName = "ra_identity_event",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey", "createdAt"]),
        Index(value = ["bookKey", "sourceId"]),
        Index(value = ["bookKey", "targetId"]),
    ],
)
@Serializable
data class RaIdentityEventEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    /** MERGE / SPLIT / ATTACH / FIELD / REVERT / CARD_NUMBER */
    @SerialName("op") val op: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("localId") val localId: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("sourceId") val sourceId: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("targetId") val targetId: String = "",
    @ColumnInfo(defaultValue = "[]")
    @SerialName("evidenceIds") val evidenceIds: String = "[]",
    @ColumnInfo(defaultValue = "[]")
    @SerialName("dependencyIds") val dependencyIds: String = "[]",
    @ColumnInfo(defaultValue = "{}")
    @SerialName("beforeJson") val beforeJson: String = "{}",
    @ColumnInfo(defaultValue = "{}")
    @SerialName("afterJson") val afterJson: String = "{}",
    /** AUTO / USER / IMPORT */
    @ColumnInfo(defaultValue = "AUTO")
    @SerialName("source") val source: String = "AUTO",
    @ColumnInfo(defaultValue = "1")
    @SerialName("revision") val revision: Long = 1L,
    @ColumnInfo(defaultValue = "")
    @SerialName("revertedBy") val revertedBy: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("reason") val reason: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
)
