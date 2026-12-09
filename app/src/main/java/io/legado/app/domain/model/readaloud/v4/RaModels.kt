package io.legado.app.domain.model.readaloud.v4

import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import java.security.SecureRandom

/**
 * V4 朗读分析：三层标识与领域模型。
 *
 * `localSpeakerId`（章内，重析可变）→ `characterId`（全书稳定）→ `voiceProfileId`（发声方案）→
 * `voiceId`（具体 TTS 条目）。名字只是显示/搜索属性，不承担身份。
 */

object RaIds {

    private val random = SecureRandom()
    private const val BASE32 = "abcdefghijklmnopqrstuvwxyz234567"

    private fun randomBase32(length: Int): String = buildString(length) {
        repeat(length) { append(BASE32[random.nextInt(BASE32.length)]) }
    }

    fun character(): String = "chr_" + randomBase32(12)
    fun voiceProfile(): String = "vp_" + randomBase32(12)
    fun scene(): String = "scn_" + randomBase32(12)
    fun book(): String = "bk_" + randomBase32(12)
    fun decision(): String = "dec_" + randomBase32(12)
}

/** 章节建库状态机（02 §2）。 */
enum class RaChapterState(val storageValue: String) {
    NO_CONTENT("NO_CONTENT"),
    CACHED("CACHED"),
    EXTRACTING("EXTRACTING"),
    EXTRACTED("EXTRACTED"),
    RESOLVING("RESOLVING"),
    IDENTITY_READY("IDENTITY_READY"),
    SKIPPED_EMPTY("SKIPPED_EMPTY"),
    FAILED("FAILED"),
    STALE("STALE");

    companion object {
        fun fromStorage(value: String): RaChapterState =
            entries.firstOrNull { it.storageValue == value } ?: NO_CONTENT
    }
}

enum class RaAnalysisStatus(val storageValue: String) {
    EXTRACTED("EXTRACTED"),
    RESOLVED("RESOLVED"),
    FAILED("FAILED");

    companion object {
        fun fromStorage(value: String): RaAnalysisStatus =
            entries.firstOrNull { it.storageValue == value } ?: FAILED
    }
}

enum class RaAnalysisOrigin(val storageValue: String) {
    FOREGROUND("FOREGROUND"),
    BACKGROUND_BATCH("BACKGROUND_BATCH"),
    CROSS_SOURCE_REUSE("CROSS_SOURCE_REUSE"),
    USER_REANALYZE("USER_REANALYZE");

    companion object {
        fun fromStorage(value: String): RaAnalysisOrigin =
            entries.firstOrNull { it.storageValue == value } ?: FOREGROUND
    }
}

/** localSpeaker 的收敛状态；UNKNOWN 不等于“不同人”。 */
enum class RaResolution(val storageValue: String) {
    PENDING("PENDING"),
    RESOLVED("RESOLVED"),
    /** Playable assignment supported only by the entity key in this batch response. */
    BATCH_LINKED("BATCH_LINKED"),
    PROVISIONAL("PROVISIONAL"),
    UNKNOWN("UNKNOWN");

    companion object {
        fun fromStorage(value: String): RaResolution =
            entries.firstOrNull { it.storageValue == value } ?: PENDING
    }
}

enum class RaCharacterStatus(val storageValue: String) {
    ACTIVE("ACTIVE"),
    PROVISIONAL("PROVISIONAL"),
    MERGED("MERGED");

    companion object {
        fun fromStorage(value: String): RaCharacterStatus =
            entries.firstOrNull { it.storageValue == value } ?: ACTIVE
    }
}

enum class RaVoiceProfileKind(val storageValue: String) {
    DEFAULT("DEFAULT"),
    AGE_PERIOD("AGE_PERIOD"),
    DISGUISE("DISGUISE"),
    BODY("BODY"),
    CUSTOM("CUSTOM");

    companion object {
        fun fromStorage(value: String): RaVoiceProfileKind =
            entries.firstOrNull { it.storageValue == value } ?: DEFAULT

        /** 同范围多方案命中时的优先级（01 §6.2）。 */
        fun priorityOf(kind: RaVoiceProfileKind): Int = when (kind) {
            DISGUISE -> 4
            BODY -> 3
            AGE_PERIOD -> 2
            CUSTOM -> 1
            DEFAULT -> 0
        }
    }
}

enum class RaEvidenceType(val storageValue: String) {
    ALIAS_EQUAL("ALIAS_EQUAL"),
    SPEAKER_ATTRIBUTION("SPEAKER_ATTRIBUTION"),
    RELATION("RELATION"),
    ATTRIBUTE("ATTRIBUTE"),
    CONTRADICTION("CONTRADICTION"),
    VOICE_STATE("VOICE_STATE"),
    APPEARANCE("APPEARANCE");

    companion object {
        fun fromStorage(value: String): RaEvidenceType =
            entries.firstOrNull { it.storageValue == value } ?: ATTRIBUTE
    }
}

enum class RaEvidenceScope(val storageValue: String) {
    MAIN_TEXT("MAIN_TEXT"),
    CONTEXT_CLUE("CONTEXT_CLUE");

    companion object {
        fun fromStorage(value: String): RaEvidenceScope =
            entries.firstOrNull { it.storageValue == value } ?: MAIN_TEXT
    }
}

enum class RaLinkKind(val storageValue: String) {
    SAME("SAME"),
    CANNOT("CANNOT"),
    SHARES_BODY("SHARES_BODY"),
    IMPERSONATES("IMPERSONATES");

    companion object {
        fun fromStorage(value: String): RaLinkKind =
            entries.firstOrNull { it.storageValue == value } ?: CANNOT
    }
}

enum class RaVerdict(val storageValue: String) {
    SAME("SAME"),
    DIFFERENT("DIFFERENT"),
    UNKNOWN("UNKNOWN");

    companion object {
        fun fromStorage(value: String): RaVerdict =
            entries.firstOrNull { it.storageValue == value } ?: UNKNOWN
    }
}

data class RaBookSummary(
    val bookKey: String,
    val bookUrl: String,
    val sourceKey: String,
    val name: String,
    val author: String = "",
    val chapterCount: Int = 0,
)

data class RaChapterBuild(
    val bookKey: String,
    val sourceKey: String,
    val chapterIndex: Int,
    val contentHash: String = "",
    val state: RaChapterState = RaChapterState.NO_CONTENT,
    val analysisId: String? = null,
    val failReason: String = "",
    val attempts: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

/** Persisted chapter attempts, not the per-request card retake count. */
const val RA_CHAPTER_FAILURE_LIMIT = 3
val RaChapterBuild.isTerminalFailure: Boolean
    get() = state == RaChapterState.FAILED && attempts >= RA_CHAPTER_FAILURE_LIMIT

data class RaAnalysis(
    val id: String,
    val bookKey: String,
    val sourceKey: String,
    val chapterIndex: Int,
    val contentHash: String,
    val resolverVersion: String,
    val status: RaAnalysisStatus,
    val origin: RaAnalysisOrigin = RaAnalysisOrigin.FOREGROUND,
    val batchId: String? = null,
    val modelId: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val observationJson: String = "",
)

data class RaSegment(
    val id: String,
    val analysisId: String,
    val bookKey: String,
    val chapterIndex: Int,
    val paragraphIndex: Int,
    val start: Int,
    val end: Int,
    val chapterPosition: Int,
    val text: String,
    val roleType: SpeechRoleType,
    val seq: Int = 0,
    val localSpeakerId: String? = null,
    val characterId: String? = null,
    val surfaceName: String = "",
    val confidence: Float = 0f,
    val source: SpeechResolutionSource = SpeechResolutionSource.Rule,
    val voiceEffect: String = "",
    val sliceNoStart: Int = 0,
    val sliceNoEnd: Int = 0,
    val sliceNosJson: String = "[]",
    val voiceProfileId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

data class RaLocalSpeaker(
    val id: String,
    val analysisId: String,
    val localKey: String,
    val surfaceNames: List<String>,
    val primaryName: String,
    val roleType: String = "",
    val gender: String = "",
    val ageBand: String = "",
    val batchEntityId: String? = null,
    val characterId: String? = null,
    val resolution: RaResolution = RaResolution.PENDING,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

data class RaEvidence(
    val id: String,
    val bookKey: String,
    val analysisId: String,
    val sourceChapter: Int,
    val paragraphIndex: Int,
    val start: Int,
    val end: Int,
    val excerpt: String,
    val type: RaEvidenceType,
    val subjectLocalId: String = "",
    val objectText: String = "",
    val scope: RaEvidenceScope = RaEvidenceScope.MAIN_TEXT,
    val verified: Boolean = true,
    val objectLocalId: String = "",
    val locator: String = "EXACT",
    val assertion: String = "AFFIRM",
    val support: String = "DIRECT",
    val anchorsJson: String = "[]",
    val groupKey: String = "",
    val subKind: String = "",
    val grade: String = "C",
    val state: String = "推定",
    val mode: String = "叙述",
    val polarity: String = "肯定",
    val storyScope: String = "现场",
    val refsJson: String = "[]",
    val semanticKey: String = "",
    /** 关系观察第二轴：value/direction/strength 独立传递，不挤压进 objectText。 */
    val direction: String = "",
    val strength: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

/** Semantic evidence key: stable across a new analysis id of the same original span. */
internal object RaPlanKey {
    fun of(proof: RaEvidence) = io.legado.app.domain.model.readaloud.SpeechIdentity.cachedBodyHash(
        listOf(proof.sourceChapter, proof.paragraphIndex, proof.start, proof.end, proof.type,
            proof.assertion, proof.anchorsMetadata()?.optString("subject").orEmpty(), proof.objectText, proof.excerpt)
            .joinToString("\u0000"),
    )
}

internal fun RaEvidence.anchorsMetadata(): org.json.JSONObject? =
    runCatching { org.json.JSONArray(anchorsJson).optJSONObject(0) }.getOrNull()

internal val RaEvidence.observationKind: String
    get() = anchorsMetadata()?.optString("kind")?.takeIf(String::isNotBlank) ?: type.storageValue

internal fun String.attributeKey(): String = when (this) {
    "GENDER" -> "gender"
    "AGE" -> "ageBand"
    "ATTRIBUTE" -> "identity"
    else -> lowercase(java.util.Locale.ROOT)
}

/** The optional third field is the local target key, not part of the surface or predicate. */
internal fun RaEvidence.relationParts(): Pair<String, String> =
    objectText.split('|', limit = 3).let { it[0] to it.getOrElse(1) { "" } }

internal fun RaAttributeObservation.overrideKey(): String = "fact:$key:${RaNameUtils.normalize(value)}"
internal fun RaRelationObservation.overrideKey(): String =
    "relation:${RaNameUtils.normalize(relation)}:${targetCharacterId ?: RaNameUtils.normalize(targetText)}"

/**
 * 一条原文证据可能对应的全部用户抑制键：合并撤销、属性事实、关系。
 * UI 写 `fact:`/`relation:` 键时，S4 也必须视为“该证据已被撤”，不能只看 `retract:`。
 */
internal fun RaEvidence.semanticOverrideKeys(): List<String> = buildList {
    add("retract:" + RaPlanKey.of(this@semanticOverrideKeys))
    when (type) {
        RaEvidenceType.RELATION -> {
            val (targetText, relation) = relationParts()
            if (relation.isNotBlank()) {
                add("relation:${RaNameUtils.normalize(relation)}:${RaNameUtils.normalize(targetText)}")
                objectLocalId.substringAfterLast('#').takeIf { it.isNotBlank() }?.let { local ->
                    add("relation:${RaNameUtils.normalize(relation)}:$local")
                }
            }
        }
        RaEvidenceType.ATTRIBUTE, RaEvidenceType.APPEARANCE, RaEvidenceType.VOICE_STATE -> {
            val key = observationKind.attributeKey()
            val value = if (type == RaEvidenceType.VOICE_STATE) relationParts().second else objectText
            if (key.isNotBlank() && value.isNotBlank()) {
                add("fact:$key:${RaNameUtils.normalize(value)}")
            }
        }
        else -> Unit
    }
}


data class RaCharacter(
    val id: String,
    val bookKey: String,
    val displayName: String,
    val roleType: String = "核心",
    val gender: String = "男",
    val ageBand: String = "青年",
    val status: RaCharacterStatus = RaCharacterStatus.ACTIVE,
    val firstChapter: Int = 0,
    val lastChapter: Int = 0,
    val appearanceCount: Int = 0,
    val userEdited: Boolean = false,
    val identityRevision: Long = 0L,
    val storyStatus: String = "存续",
    val pinyin: String = "",
    val portraitPath: String = "",
    val genderState: String = "存疑",
    val genderGrade: String = "",
    val ageState: String = "存疑",
    val ageGrade: String = "",
    val entityConfidence: Float = 0f,
    val archiveWatermarkChapter: Int = -1,
    val archiveUpdatedAt: Long = 0L,
    val archiveUpdatedBy: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

data class RaCharacterAlias(
    val bookKey: String,
    val normalized: String,
    val characterId: String,
    val surface: String,
    val source: String = "ai",
    val isGeneric: Boolean = false,
    val firstChapter: Int = 0,
    val aliasType: String = "其他",
    val status: String = "已合并",
    val grade: String = "B",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    companion object {
        const val BATCH_LINK_SOURCE = "batch_link"
        const val BATCH_PROOF_SOURCE = "batch_proof"
    }
}

data class RaVoiceProfile(
    val id: String,
    val bookKey: String,
    val characterId: String,
    val kind: RaVoiceProfileKind = RaVoiceProfileKind.DEFAULT,
    val label: String = "默认",
    val castingKey: String = "",
    val voiceTag: String = "",
    val voiceEntryId: String = "",
    val rangeJson: String = "",
    val locked: Boolean = false,
    val source: String = "auto",
    val voiceRevision: Long = 0L,
    val stateKey: String = "",
    val evidenceIdsJson: String = "[]",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

/** S4 档案分组综述（UI 只读投影）。 */
data class RaArchiveEntry(
    val id: String,
    val groupKey: String,
    val title: String,
    val operation: String,
    val summary: String,
    val sentencesJson: String,
    val periodsJson: String,
    val grade: String,
    val state: String,
    val locked: Boolean,
    val stale: Boolean,
    val watermarkChapter: Int,
    val updatedBy: String,
    val updatedAt: Long,
)

/** UI/播放侧的最终可见人物（Room 投影；不含任何文件真源）。 */
data class RaCharacterView(
    val id: String,
    val name: String,
    val aliases: String = "",
    val roletype: String = "核心",
    val gender: String = "男",
    val age: String = "男青年",
    val voice: String = "",
    val lastAppearanceChapter: Int = -1,
    val appearanceCount: Int = 0,
    val appearanceChapters: List<Int> = emptyList(),
    val status: String = RaCharacterStatus.ACTIVE.storageValue,
) {
    fun aliasList(): List<String> =
        aliases.split('|').map { it.trim() }.filter { it.isNotEmpty() }
}

/** 剧本审查页一行（替代旧 [io.legado.app.data.repository.ScriptLineRow]）。 */
data class RaScriptLineRow(
    val segmentId: String,
    val absIndex: Int,
    val paragraphIndex: Int = 0,
    val speaker: String,
    val characterId: String? = null,
    val text: String,
    val emotion: String = "",
    val audio: String = "",
    val overrideKey: String = "",
)

data class RaSegmentOverride(
    val bookKey: String,
    val chapterIndex: Int,
    val paragraphIndex: Int,
    val textHash: String,
    val characterId: String? = null,
    val narrator: Boolean = false,
    val voiceProfileId: String? = null,
)

/** 1A/1B 的可恢复断点（只服务未完成的同一正文/协议版本）。 */
data class RaStageCheckpoint(
    val stage: String,
    val payloadJson: String,
    val modelId: String = "",
    val inputFingerprint: String = "",
    val parentDigest: String = "",
    val generation: Long = 0L,
    val createdAt: Long = 0L,
)

data class RaPipelineResult(
    val analysis: RaAnalysis,
    val segments: List<RaSegment>,
    val fromCache: Boolean,
)

data class RaAnalysisBundle(
    val analysis: RaAnalysis,
    val segments: List<RaSegment>,
    val localSpeakers: List<RaLocalSpeaker>,
    val evidence: List<RaEvidence>,
)

/** 旁白中提及、但本章没有台词的人物（01 §2）。 */
data class RaLocalMention(
    val id: String,
    val analysisId: String,
    val localKey: String,
    val surfaceNames: List<String>,
    val primaryName: String,
    val roleType: String = "",
    val gender: String = "",
    val ageBand: String = "",
    val batchEntityId: String? = null,
    val characterId: String? = null,
    val resolution: RaResolution = RaResolution.PENDING,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

data class RaAttributeObservation(
    val id: String,
    val bookKey: String,
    val characterId: String,
    val key: String,
    val value: String,
    val fromChapter: Int,
    val evidenceId: String = "",
    val evidenceIdsJson: String = "[]",
    /** explicit / inferred / user / default */
    val source: String,
    val confidence: Float = 1f,
    /** 与证物同源的强度/状态/引用，供 UI 与后续升级使用（不额外改 Room 表）。 */
    val grade: String = "",
    val state: String = "",
    val refsJson: String = "[]",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

data class RaRelationObservation(
    val id: String,
    val bookKey: String,
    val characterId: String,
    val relation: String,
    val targetCharacterId: String? = null,
    val targetText: String = "",
    val fromChapter: Int = 0,
    val evidenceId: String = "",
    val direction: String = "单向",
    val strength: String = "",
    val toChapter: Int = -1,
    val grade: String = "B",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

data class RaIdentityLink(
    val id: String,
    val bookKey: String,
    val aCharacterId: String,
    val bCharacterId: String,
    val kind: RaLinkKind,
    val source: String,
    val evidenceIds: List<String> = emptyList(),
    val decisionId: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

internal const val BATCH_BINDING_REVISION = "同批正文证据修订弱归属"
internal const val BATCH_BINDING_CONFIRMATION = "同批正文证据确认弱归属"
internal const val TEXT_ALIAS_PROOF = "正文证据确认等价别名"

data class RaIdentityDecision(
    val id: String,
    val bookKey: String,
    val localSpeakerId: String,
    val candidateIds: List<String>,
    val verdict: RaVerdict,
    val chosenCharacterId: String? = null,
    val confidence: Float = 0f,
    val reason: String = "",
    val evidenceIds: List<String> = emptyList(),
    val modelId: String = "",
    val createdAt: Long = System.currentTimeMillis(),
)

/** CharacterCardProjector 的输出（01 §7）。 */
data class RaCharacterCard(
    val characterId: String,
    val displayName: String,
    val aliases: List<String>,
    val roleType: String,
    val gender: String,
    val ageBand: String,
    val firstChapter: Int,
    val lastChapter: Int,
    val timeline: List<RaCardTimelineFact>,
    val relations: List<RaCardRelationFact>,
    val voiceProfiles: List<RaCardVoiceProfile>,
    val keyEvidence: List<RaCardEvidenceRef>,
)

data class RaCardTimelineFact(
    val key: String,
    val value: String,
    val fromChapter: Int,
    val source: String,
)

data class RaCardRelationFact(
    val relation: String,
    val targetText: String,
    val fromChapter: Int,
)

data class RaCardVoiceProfile(
    val label: String,
    val voiceTag: String,
    val kind: String,
)

data class RaCardEvidenceRef(
    val type: RaEvidenceType,
    val chapter: Int,
    val excerpt: String,
)

/** A lock is scoped to the stable subject; a tombstone survives new evidence ids. */
data class RaArchiveOverride(val subjectId: String, val key: String, val value: String, val deleted: Boolean, val locked: Boolean)

data class RaCharacterRecall(
    val people: List<RaCharacter>,
    val names: List<RaCharacterAlias>,
    val attributes: List<RaAttributeObservation>,
    val relations: List<RaRelationObservation>,
    val evidence: Map<String, List<RaEvidence>>,
)
