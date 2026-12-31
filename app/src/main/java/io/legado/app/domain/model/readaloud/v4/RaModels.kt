package io.legado.app.domain.model.readaloud.v4

import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import java.security.SecureRandom

/** 书籍、构建、最终段和人物卡的轻量展示投影。身份由固定人物卡编号决定。 */

object RaIds {

    private val random = SecureRandom()
    private const val BASE32 = "abcdefghijklmnopqrstuvwxyz234567"

    private fun randomBase32(length: Int): String = buildString(length) {
        repeat(length) { append(BASE32[random.nextInt(BASE32.length)]) }
    }

    fun book(): String = "bk_" + randomBase32(12)
}

enum class RaChapterState(val storageValue: String) {
    NO_CONTENT("NO_CONTENT"),
    CACHED("CACHED"),
    CARDS_BUILDING("CARDS_BUILDING"),
    CARDS_READY("CARDS_READY"),
    SCRIPT_BUILDING("SCRIPT_BUILDING"),
    SCRIPT_READY("SCRIPT_READY"),
    FAILED("FAILED"),
    STALE("STALE");

    companion object {
        fun fromStorage(value: String): RaChapterState =
            entries.firstOrNull { it.storageValue == value } ?: NO_CONTENT
    }
}

enum class RaCharacterStatus(val storageValue: String) {
    ACTIVE("ACTIVE"),
    MERGED("MERGED");

    companion object {
        fun fromStorage(value: String): RaCharacterStatus =
            entries.firstOrNull { it.storageValue == value } ?: ACTIVE
    }
}

@androidx.compose.runtime.Stable
data class RaBookSummary(
    val bookKey: String,
    val bookUrl: String,
    val sourceKey: String,
    val name: String,
    val author: String = "",
    val chapterCount: Int = 0,
    val selectionLabel: String = name,
    val onShelf: Boolean = false,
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
    val publicationId: String = "",
    val cardBuildId: String = "",
    val reviewReasons: String = "[]",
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
    val characterId: String? = null,
    val surfaceName: String = "",
    val source: SpeechResolutionSource = SpeechResolutionSource.Rule,
    val voiceEffect: String = "",
    val sliceNoStart: Int = 0,
    val sliceNoEnd: Int = 0,
    val sliceNosJson: String = "[]",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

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
    val portraitPath: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

data class RaCharacterAlias(
    val bookKey: String,
    val normalized: String,
    val characterId: String,
    val surface: String,
    val source: String = "ai",
    val firstChapter: Int = 0,
    val status: String = "已合并",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

data class RaVoiceProfile(
    val id: String,
    val bookKey: String,
    val characterId: String,
    val voiceTag: String = "",
    val voiceEntryId: String = "",
    val locked: Boolean = false,
    val source: String = "auto",
    val voiceRevision: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val voiceMode: String = "pool",
    val localRefPath: String = "",
    val cloudVoiceId: String = "",
    val designModelId: String = "",
    val refTranscript: String = "",
    val designProviderId: String = "",
    val voiceFromCardId: String? = null,
    val designPromptSnapshot: String = "",
)

data class RaCharacterView(
    val id: String,
    val name: String,
    val aliases: String = "",
    val roletype: String = "核心",
    val gender: String = "男",
    val age: String = "青年",
    val voice: String = "",
    val lastAppearanceChapter: Int = -1,
    val appearanceCount: Int = 0,
    val appearanceChapters: List<Int> = emptyList(),
    val status: String = RaCharacterStatus.ACTIVE.storageValue,
    val voiceMode: String = "pool",
)

data class RaScriptLineRow(
    val segmentId: String,
    val absIndex: Int,
    val paragraphIndex: Int = 0,
    val speaker: String,
    val characterId: String? = null,
    val text: String,
    val emotion: String = "",
    val audio: String = "",
    val shotBadge: String = "",
    val overrideKey: String = "",
)

data class RaSegmentOverride(
    val bookKey: String,
    val chapterIndex: Int,
    val paragraphIndex: Int,
    val textHash: String,
    val characterId: String? = null,
    val narrator: Boolean = false,
)

data class RaStageCheckpoint(
    val stage: String,
    val payloadJson: String,
    val modelId: String = "",
    val inputFingerprint: String = "",
    val parentDigest: String = "",
    val generation: Long = 0L,
    val createdAt: Long = 0L,
)
