package io.legado.app.data.entities.readaloud

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import kotlinx.serialization.Serializable

/**
 * 方案 A 阶段断点：1A（SEL_OK）与 1B（LINES_OK）各自独立持久化。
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
    val id: String,
    val bookKey: String,
    val sourceKey: String,
    val chapterIndex: Int,
    val contentHash: String,
    /** SEL_OK / LINES_OK */
    val stage: String,
    @ColumnInfo(defaultValue = "0")
    val generation: Long = 0L,
    val semanticVersion: String,
    val inputFingerprint: String,
    @ColumnInfo(defaultValue = "")
    val parentDigest: String = "",
    val payloadJson: String,
    @ColumnInfo(defaultValue = "")
    val modelId: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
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
    val id: String,
    val bookKey: String,
    val subjectKey: String,
    val fieldKey: String,
    @ColumnInfo(defaultValue = "")
    val value: String = "",
    @ColumnInfo(defaultValue = "0")
    val deleted: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    val locked: Boolean = false,
    @ColumnInfo(defaultValue = "user")
    val source: String = "user",
    @ColumnInfo(defaultValue = "1")
    val revision: Long = 1L,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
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
    val id: String,
    val bookKey: String,
    /** MERGE / SPLIT / ATTACH / FIELD / REVERT */
    val op: String,
    @ColumnInfo(defaultValue = "")
    val localId: String = "",
    @ColumnInfo(defaultValue = "")
    val sourceId: String = "",
    @ColumnInfo(defaultValue = "")
    val targetId: String = "",
    @ColumnInfo(defaultValue = "[]")
    val evidenceIds: String = "[]",
    @ColumnInfo(defaultValue = "[]")
    val dependencyIds: String = "[]",
    @ColumnInfo(defaultValue = "{}")
    val beforeJson: String = "{}",
    @ColumnInfo(defaultValue = "{}")
    val afterJson: String = "{}",
    /** AUTO / USER / IMPORT */
    @ColumnInfo(defaultValue = "AUTO")
    val source: String = "AUTO",
    @ColumnInfo(defaultValue = "1")
    val revision: Long = 1L,
    @ColumnInfo(defaultValue = "")
    val revertedBy: String = "",
    @ColumnInfo(defaultValue = "")
    val reason: String = "",
    val createdAt: Long = System.currentTimeMillis(),
)
