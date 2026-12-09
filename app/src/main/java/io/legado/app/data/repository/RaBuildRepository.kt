package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.readaloud.RaBuildDao
import io.legado.app.data.dao.readaloud.RaCharacterDao
import io.legado.app.data.dao.readaloud.RaDirectionDao
import io.legado.app.data.entities.readaloud.RaBookIdentityEntity
import io.legado.app.data.entities.readaloud.RaChapterAnalysisEntity
import io.legado.app.data.entities.readaloud.RaChapterSliceEntity
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaEvidenceEntity
import io.legado.app.data.entities.readaloud.RaDirectionLineEntity
import io.legado.app.data.entities.readaloud.RaDirectionPlanEntity
import io.legado.app.data.entities.readaloud.RaIdentityDecisionEntity
import io.legado.app.data.entities.readaloud.RaLocalMentionEntity
import io.legado.app.data.entities.readaloud.RaLocalSpeakerEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.entities.readaloud.RaSegmentOverrideEntity
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaBuildInput
import io.legado.app.domain.gateway.RaBuildPublication
import io.legado.app.domain.gateway.RaIdentityCommit
import io.legado.app.domain.gateway.RaSliceRow
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.spanOverrideKey
import io.legado.app.domain.model.readaloud.v4.overrideKey
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.BATCH_BINDING_CONFIRMATION
import io.legado.app.domain.model.readaloud.v4.BATCH_BINDING_REVISION
import io.legado.app.domain.model.readaloud.v4.RaAnalysis
import io.legado.app.domain.model.readaloud.v4.RaAnalysisOrigin
import io.legado.app.domain.model.readaloud.v4.RaAnalysisStatus
import io.legado.app.domain.model.readaloud.v4.RaAttributeObservation
import io.legado.app.domain.model.readaloud.v4.RaChapterBuild
import io.legado.app.domain.model.readaloud.v4.RaChapterState
import io.legado.app.domain.model.readaloud.v4.RaCharacterAlias
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.domain.model.readaloud.v4.RaLocalMention
import io.legado.app.domain.model.readaloud.v4.RaLocalSpeaker
import io.legado.app.domain.model.readaloud.v4.RaNameUtils
import io.legado.app.domain.model.readaloud.v4.RaRelationObservation
import io.legado.app.domain.model.readaloud.v4.RaResolution
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.domain.model.readaloud.v4.RaSegmentOverride
import io.legado.app.domain.model.readaloud.v4.RaTextAliasEdge
import io.legado.app.domain.model.readaloud.v4.quotedSubjects
import io.legado.app.domain.model.readaloud.v4.reachableTextAliases
import io.legado.app.domain.model.readaloud.v4.supportsTextAlias
import io.legado.app.domain.model.readaloud.v4.TEXT_ALIAS_PROOF
import io.legado.app.help.book.BookHelp
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.utils.MD5Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

class RaBuildRepository(
    private val database: AppDatabase,
    private val dao: RaBuildDao,
    private val characterDao: RaCharacterDao,
    private val directionDao: RaDirectionDao,
) : RaBuildGateway {

    // 只需要拦住同进程内尚未提交的任务。代次不落库，也不留在导出数据中。
    private class Deletions {
        var wholeBook = 0L
        val chapters = HashMap<Int, Long>()
        val rollbackFloors = java.util.TreeMap<Int, Long>()
    }

    private val deletionLock = Any()
    private val deletions = HashMap<String, Deletions>()
    private val deletedUrls = HashMap<String, Long>()
    private var generation = 0L

    override fun generation(): Long = synchronized(deletionLock) { generation }

    override fun canUseGeneration(bookKey: String, chapterIndex: Int, generation: Long): Boolean = synchronized(deletionLock) {
        val since = deletions[bookKey] ?: return@synchronized true
        generation >= maxOf(since.wholeBook, since.chapters[chapterIndex] ?: 0L,
            since.rollbackFloors.floorEntry(chapterIndex)?.value ?: 0L)
    }

    override fun publishIfGeneration(bookKey: String, chapterIndex: Int, generation: Long, publish: () -> Boolean): Boolean =
        synchronized(deletionLock) {
            canUseGeneration(bookKey, chapterIndex, generation) && publish()
        }

    override fun canResolveBookUrl(bookUrl: String, generation: Long): Boolean = synchronized(deletionLock) {
        generation >= (deletedUrls[bookUrl] ?: 0L)
    }

    private fun recordDeletion(
        bookKey: String,
        chapters: List<Int>? = null,
        rollbackFrom: Int? = null,
        bookUrls: Set<String> = emptySet(),
    ) {
        synchronized(deletionLock) {
            val revision = ++generation
            val since = deletions.getOrPut(bookKey) { Deletions() }
            if (chapters == null) {
                since.wholeBook = revision
                bookUrls.forEach { deletedUrls[it] = revision }
                since.chapters.clear()
                since.rollbackFloors.clear()
            } else if (rollbackFrom != null) {
                since.chapters.keys.removeAll { it >= rollbackFrom }
                since.rollbackFloors.tailMap(rollbackFrom, true).clear()
                since.rollbackFloors[rollbackFrom] = revision
            } else {
                chapters.forEach { since.chapters[it] = revision }
            }
        }
    }

    private fun matchesInput(build: RaChapterBuild, input: RaBuildInput?): Boolean = input == null ||
        (canUseGeneration(build.bookKey, build.chapterIndex, input.generation) && input.matchesContent())

    override suspend fun getBuild(bookKey: String, sourceKey: String, chapterIndex: Int): RaChapterBuild? =
        withContext(Dispatchers.IO) {
            dao.getBuild(bookKey, sourceKey, chapterIndex)?.toDomain()
        }

    override suspend fun builds(bookKey: String, sourceKey: String): List<RaChapterBuild> =
        withContext(Dispatchers.IO) {
            dao.builds(bookKey, sourceKey).map(RaChapterBuildEntity::toDomain)
        }

    override suspend fun transitionBuild(expected: RaChapterBuild?, next: RaChapterBuild, input: RaBuildInput?): Boolean =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val current = dao.getBuild(next.bookKey, next.sourceKey, next.chapterIndex)
                if (current != expected?.toEntity() || (current != null && next.updatedAt < current.updatedAt) ||
                    !matchesInput(next, input)
                ) {
                    return@withTransaction false
                }
                dao.upsertBuild(next.toEntity())
                true
            }
        }

    override suspend fun currentBatchAnalyses(
        bookKey: String,
        sourceKey: String,
        batchIds: Set<String>,
        excludedChapters: Set<Int>,
        generation: Long,
    ): List<RaAnalysis> = withContext(Dispatchers.IO) {
        if (batchIds.isEmpty()) return@withContext emptyList()
        val current = dao.currentBatchAnalyses(bookKey, sourceKey, batchIds).filter {
            it.chapterIndex !in excludedChapters && canUseGeneration(bookKey, it.chapterIndex, generation)
        }
        matchingBatchBodies(sourceKey, current).map(RaChapterAnalysisEntity::toDomain)
    }

    private suspend fun matchingBatchBodies(
        sourceKey: String,
        current: List<RaChapterAnalysisEntity>,
    ): List<RaChapterAnalysisEntity> {
        val snapshots = current.associateWith { analysis ->
            runCatching { JSONObject(analysis.observationJson) }.getOrNull()
        }
        val byUrl = current.groupBy { snapshots[it]?.optString("bodyUrl").orEmpty() }
        val urls = byUrl.keys.filter { it.isNotBlank() }.toSet()
        val books = if (urls.isEmpty()) emptyMap() else database.bookDao.getBooksByUrls(urls).associateBy { it.bookUrl }
        return byUrl.flatMap { (url, chapters) ->
            if (url.isEmpty()) return@flatMap chapters // Programmatic inputs without a reader cache.
            val book = books[url]?.takeIf { sourceKeyOf(it) == sourceKey } ?: return@flatMap emptyList()
            val metadata = database.bookChapterDao.getChaptersByIndexes(url, chapters.map { it.chapterIndex })
                .associateBy { it.index }
            chapters.filter { analysis ->
                val chapter = metadata[analysis.chapterIndex] ?: return@filter false
                val hash = snapshots[analysis]?.optString("bodyHash") ?: return@filter false
                try {
                    BookHelp.getContent(book, chapter, cacheEpub = false)?.let(SpeechIdentity::cachedBodyHash) == hash
                } catch (_: IOException) {
                    false
                }
            }
        }
    }

    override suspend fun getAnalysis(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        resolverVersion: String,
    ): RaAnalysis? = withContext(Dispatchers.IO) {
        database.withTransaction {
            val build = dao.getBuild(bookKey, sourceKey, chapterIndex)
                ?: return@withTransaction null
            if (build.contentHash != contentHash || build.state !in publishedStates) return@withTransaction null
            build.analysisId?.let { dao.getAnalysisById(it) }?.takeIf {
                it.contentHash == contentHash && it.resolverVersion == resolverVersion &&
                    (build.state != RaChapterState.FAILED.storageValue || it.status == RaAnalysisStatus.FAILED.storageValue) &&
                    hasCurrentOrigin(it)
            }?.toDomain()
        }
    }

    override suspend fun analysisById(id: String): RaAnalysis? = withContext(Dispatchers.IO) {
        dao.getAnalysisById(id)?.toDomain()
    }

    override suspend fun reuseAnalysis(
        build: RaChapterBuild,
        resolverVersion: String,
        input: RaBuildInput,
        allowCrossSource: Boolean,
    ): String? = withContext(Dispatchers.IO) {
        database.withTransaction {
            val (bookKey, sourceKey, chapter, hash) = build
            val current = dao.getBuild(bookKey, sourceKey, chapter)
            val correction = dao.latestUserReanalysis(bookKey, sourceKey, chapter, hash, resolverVersion)
            if (correction != null) {
                // An explicit correction belongs to this source and exact body. If it cannot
                // be restored safely, the caller must analyze here instead of copying a donor.
                if ((current?.analysisId == correction.id && current.state == RaChapterState.IDENTITY_READY.storageValue) ||
                    !canPublish(RaIdentityCommit(correction.toDomain(), build), current) || !matchesInput(build, input)
                ) return@withTransaction null
                val own = reuseDonor(correction, historical = true) ?: return@withTransaction null
                val overrides = dao.overrides(bookKey, chapter).associateBy { it.paragraphIndex to it.textHash }
                val revised = own.segments.mapNotNull { row ->
                    val override = (overrides[row.paragraphIndex to row.spanOverrideKey()] ?: overrides[row.paragraphIndex to MD5Utils.md5Encode16(row.text)])
                        ?: return@mapNotNull null
                    row.toDomain().applyOverride(override).toEntity()
                }
                if (revised.isNotEmpty()) dao.upsertSegments(revised)
                dao.upsertBuild(build.copy(analysisId = correction.id).toEntity())
                return@withTransaction sourceKey
            }
            if (!allowCrossSource) return@withTransaction null
            val hasStage1Checkpoint = listOf("SCRIPT_OK", "SEL_OK").any { stage ->
                database.raPlanADao.checkpoint(bookKey, sourceKey, chapter, hash, stage, input.generation)
                    ?.semanticVersion == resolverVersion
            }
            if (hasStage1Checkpoint) return@withTransaction null
            // A local observation may have been committed after the coordinator's lookup.
            if (current?.state == RaChapterState.EXTRACTED.storageValue && current.contentHash == hash) {
                val local = current.analysisId?.let { dao.getAnalysisById(it) }
                if (local?.status == RaAnalysisStatus.EXTRACTED.storageValue && local.contentHash == hash &&
                    local.resolverVersion == resolverVersion && local.observationJson.isNotBlank()
                ) return@withTransaction null
            }
            val candidates = dao.currentAnalysesByContentHash(bookKey, chapter, hash, resolverVersion)
            if (candidates.any { it.sourceKey == sourceKey && hasCurrentOrigin(it) }) return@withTransaction null
            val donor = candidates.firstNotNullOfOrNull {
                if (it.sourceKey == sourceKey) null else reuseDonor(it, historical = false)
            }
                ?: dao.historicalAnalysesByContentHash(bookKey, sourceKey, chapter, hash, resolverVersion)
                    .firstNotNullOfOrNull { reuseDonor(it, historical = true) }
                ?: return@withTransaction null
            val (old, oldSegments, speakers) = donor
            if (!canPublish(RaIdentityCommit(old.toDomain(), build), current)) {
                return@withTransaction null
            }
            // A new publication must not pick up a READY plan from a previous copy of this text.
            val id = SpeechIdentity.analysisId(bookKey, sourceKey, chapter, hash, resolverVersion) + ":reuse_${UUID.randomUUID()}"
            val observation = observationOf(old).apply {
                // Copies refer to the exact original analysis version, even through multiple source switches.
                if (!has("reusedFromAnalysisId")) {
                    put("reusedFromAnalysisId", old.id)
                    put("reusedFromCreatedAt", old.createdAt)
                }
                remove("bodyUrl")
                remove("bodyHash")
            }
            val now = System.currentTimeMillis()
            val mentions = dao.localMentions(old.id)
            val localIds = speakers.associate { it.id to "$id#${it.localKey}" } +
                mentions.associate { it.id to "$id#${it.localKey}" }
            val publication = saveAnalysisBundle(
                analysis = old.toDomain().copy(id = id, sourceKey = sourceKey, origin = RaAnalysisOrigin.CROSS_SOURCE_REUSE,
                    batchId = null, observationJson = observation.toString(), createdAt = now, updatedAt = now),
                segments = oldSegments.map { segment ->
                    segment.toDomain().copy(id = SpeechIdentity.segmentId(id, segment.paragraphIndex, segment.start, segment.end),
                        analysisId = id, localSpeakerId = segment.localSpeakerId?.let(localIds::get), createdAt = now, updatedAt = now)
                },
                localSpeakers = speakers.map { it.toDomain().copy(id = localIds.getValue(it.id), analysisId = id) },
                localMentions = mentions.map { it.toDomain().copy(id = localIds.getValue(it.id), analysisId = id) },
                evidence = dao.evidence(old.id).map { proof ->
                    val subject = localIds[proof.subjectLocalId] ?: proof.subjectLocalId
                    proof.toDomain().copy(id = SpeechIdentity.evidenceId(id, proof.sourceChapter, proof.paragraphIndex,
                        proof.start, proof.type, subject, proof.objectText, proof.excerpt, proof.assertion,
                        localIds[proof.objectLocalId].orEmpty(), proof.end, proof.anchorsJson),
                        analysisId = id, subjectLocalId = subject, objectLocalId = localIds[proof.objectLocalId].orEmpty(), createdAt = now, updatedAt = now)
                },
                build = build.copy(analysisId = id),
                input = input,
            )
            // 换源复用必须连同逐句演绎一起复制：否则复用章播放时情绪/导演词全丢。
            if (publication == RaBuildPublication.PUBLISHED) {
                // 不可变切片也必须随复用复制；否则新 analysis 的切片表为空，证据坐标全部悬空。
                val oldSlices = database.raArchiveDao.slicesOfAnalysis(old.id)
                if (oldSlices.isNotEmpty()) {
                    database.raArchiveDao.upsertSlices(
                        oldSlices.map { row ->
                            row.copy(analysisId = id, bookKey = bookKey)
                        },
                    )
                }
                val oldPlan = directionDao.plan(old.id, "LINE_PERFORMANCE")
                if (oldPlan != null) {
                    val oldLines = directionDao.lines(oldPlan.id)
                    val donorSegments = oldSegments.associateBy { it.id }
                    val newPlanId = "dp_${id}_LINE_PERFORMANCE"
                    directionDao.savePlan(
                        plan = RaDirectionPlanEntity(
                            id = newPlanId,
                            analysisId = id,
                            bookKey = bookKey,
                            chapterIndex = chapter,
                            module = "LINE_PERFORMANCE",
                            status = "READY",
                            directorRevision = 1L,
                            identityRevisionSnapshot = 0,
                            origin = RaAnalysisOrigin.CROSS_SOURCE_REUSE.storageValue,
                            createdAt = now,
                            updatedAt = now,
                        ),
                        lines = oldLines.mapNotNull { line ->
                            val segment = donorSegments[line.segmentId]
                                ?: return@mapNotNull null
                            RaDirectionLineEntity(
                                planId = newPlanId,
                                segmentId = SpeechIdentity.segmentId(id, segment.paragraphIndex, segment.start, segment.end),
                                emotionTag = line.emotionTag,
                                instruction = line.instruction,
                                createdAt = now,
                                updatedAt = now,
                            )
                        },
                        audio = emptyList(),
                        scenes = emptyList(),
                    )
                }
            }
            old.sourceKey.takeIf { publication == RaBuildPublication.PUBLISHED }
        }
    }

    private data class ReuseDonor(
        val analysis: RaChapterAnalysisEntity,
        val segments: List<RaSegmentEntity>,
        val speakers: List<RaLocalSpeakerEntity>,
    )

    private suspend fun hasCurrentOrigin(analysis: RaChapterAnalysisEntity): Boolean {
        if (analysis.origin != RaAnalysisOrigin.CROSS_SOURCE_REUSE.storageValue) return true
        if (dao.latestUserReanalysis(analysis.bookKey, analysis.sourceKey, analysis.chapterIndex,
                analysis.contentHash, analysis.resolverVersion) != null
        ) return false
        val lineage = observationOf(analysis)
        val original = dao.getAnalysisById(lineage.optString("reusedFromAnalysisId")) ?: return false
        return original.createdAt == lineage.optLong("reusedFromCreatedAt") &&
            dao.latestOriginalAnalysis(analysis.bookKey, original.sourceKey, analysis.chapterIndex,
                analysis.contentHash, analysis.resolverVersion)?.id == original.id
    }

    private suspend fun reuseDonor(analysis: RaChapterAnalysisEntity, historical: Boolean): ReuseDonor? {
        if (!hasCurrentOrigin(analysis)) return null
        val segments = dao.segments(analysis.id)
        if (segments.isEmpty()) return null
        val speakers = dao.localSpeakers(analysis.id)
        if (historical) {
            // Historical versions did not receive later corrections or user overrides. Only republish
            // independently resolved speakers whose primary name still identifies them unambiguously.
            val speakersById = speakers.associateBy { it.id }
            if (segments.any { segment ->
                    segment.source == SpeechResolutionSource.User.storageValue ||
                        (segment.roleType != SpeechRoleType.Narrator.storageValue &&
                            (segment.seq <= 0 || segment.characterId == null ||
                                speakersById[segment.localSpeakerId]?.characterId != segment.characterId))
                }
            ) return null
            for (speaker in speakers) {
                val character = speaker.characterId?.let { characterDao.character(it) } ?: return null
                if (speaker.resolution != RaResolution.RESOLVED.storageValue || character.bookKey != analysis.bookKey ||
                    character.status != "ACTIVE"
                ) return null
                val matches = characterDao.aliasesByNormalized(analysis.bookKey, listOf(RaNameUtils.normalize(speaker.primaryName)))
                    .filterNot { it.isGeneric || it.source == RaCharacterAlias.BATCH_LINK_SOURCE }
                    .filter { candidate ->
                        characterDao.character(candidate.characterId)?.status == "ACTIVE"
                    }
                if (matches.map { it.characterId }.distinct().singleOrNull() != character.id ||
                    matches.none { it.source != RaCharacterAlias.BATCH_PROOF_SOURCE }
                ) return null
            }
        }
        return ReuseDonor(analysis, segments, speakers)
    }

    override suspend fun latestAnalysisForSource(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
    ): RaAnalysis? = withContext(Dispatchers.IO) {
        dao.latestAnalysisForSource(bookKey, sourceKey, chapterIndex)?.toDomain()
    }

    override suspend fun <T> commitIdentity(
        targets: List<RaIdentityCommit>,
        write: suspend (List<RaIdentityCommit>) -> T,
    ): T = withContext(Dispatchers.IO) {
        database.withTransaction {
            val currentTargets = targets.filter { target ->
                val build = target.build
                val current = dao.getBuild(build.bookKey, build.sourceKey, build.chapterIndex)
                canPublish(target, current) && matchesInput(build, target.input)
            }
            write(currentTargets)
        }
    }

    override suspend fun commitDirection(
        analysis: RaAnalysis,
        input: RaBuildInput,
        write: suspend () -> Unit,
    ): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        database.withTransaction {
            val current = dao.getBuild(analysis.bookKey, analysis.sourceKey, analysis.chapterIndex)
                ?: return@withTransaction false
            val state = when (analysis.status) {
                RaAnalysisStatus.RESOLVED -> RaChapterState.IDENTITY_READY
                RaAnalysisStatus.FAILED -> RaChapterState.FAILED
                RaAnalysisStatus.EXTRACTED -> return@withTransaction false
            }
            val saved = dao.getAnalysisById(analysis.id) ?: return@withTransaction false
            if (current.analysisId != analysis.id || current.contentHash != analysis.contentHash ||
                current.state != state.storageValue || saved != analysis.toEntity() ||
                !matchesInput(current.toDomain(), input) || !hasCurrentOrigin(saved)
            ) return@withTransaction false
            write()
            true
        }
    }

    override suspend fun saveAnalysisBundle(
        analysis: RaAnalysis,
        segments: List<RaSegment>,
        localSpeakers: List<RaLocalSpeaker>,
        localMentions: List<RaLocalMention>,
        evidence: List<RaEvidence>,
        build: RaChapterBuild,
        attributes: List<RaAttributeObservation>,
        relations: List<RaRelationObservation>,
        expectedExtraction: RaChapterBuild?,
        input: RaBuildInput?,
        slices: List<RaSliceRow>,
        sliceSplitterVersion: String,
        sliceContentHash: String,
        checkpoint: io.legado.app.domain.gateway.RaCheckpointWrite?,
    ): RaBuildPublication = withContext(Dispatchers.IO) {
        database.withTransaction {
            // 删除或换正文已撤销任务资格，连历史观察也不能由这些任务写回。
            if (!matchesInput(build, input)) return@withTransaction RaBuildPublication.IGNORED
            val current = dao.getBuild(build.bookKey, build.sourceKey, build.chapterIndex)
            val publish = canPublish(RaIdentityCommit(analysis, build, expectedExtraction, input), current)
            // 确定性 ID 可能复用。晚到结果只在历史 ID 尚不存在时入库，保护同 ID 的新段及人物外键。
            if (!publish && dao.getAnalysisById(analysis.id) != null) return@withTransaction RaBuildPublication.IGNORED
            val publishedSegments = if (publish && analysis.status != RaAnalysisStatus.EXTRACTED) {
                val overrides = dao.overrides(analysis.bookKey, analysis.chapterIndex)
                    .associateBy { it.paragraphIndex to it.textHash }
                if (overrides.isEmpty()) segments else segments.map { segment ->
                    (overrides[segment.paragraphIndex to segment.spanOverrideKey()] ?: overrides[segment.paragraphIndex to MD5Utils.md5Encode16(segment.text)])
                        ?.let { segment.applyOverride(it) } ?: segment
                }
            } else segments
            dao.saveAnalysisBundle(
                analysis = analysis.toEntity(),
                segments = publishedSegments.map(RaSegment::toEntity),
                localSpeakers = localSpeakers.map(RaLocalSpeaker::toEntity),
                localMentions = localMentions.map(RaLocalMention::toEntity),
                evidence = evidence.map(RaEvidence::toEntity),
            )
            if (!publish) return@withTransaction RaBuildPublication.HISTORY_ONLY
            dao.upsertBuild(build.toEntity())
            writeObservations(analysis.bookKey, attributes, relations)
            writeExtractionSidecars(analysis, build, slices, sliceSplitterVersion, sliceContentHash, checkpoint, input)
            RaBuildPublication.PUBLISHED
        }
    }

    /**
     * 03 §3：切片引用与 EXTRACTED 断点必须与发布指针同事务，避免 READY 却缺坐标。
     * 只有当前指针真正发布时才写；历史-only 结果不得留下悬空切片。
     */
    private suspend fun writeExtractionSidecars(
        analysis: RaAnalysis,
        build: RaChapterBuild,
        slices: List<RaSliceRow>,
        sliceSplitterVersion: String,
        sliceContentHash: String,
        checkpoint: io.legado.app.domain.gateway.RaCheckpointWrite?,
        input: RaBuildInput?,
    ) {
        if (slices.isNotEmpty() || sliceSplitterVersion.isNotBlank()) {
            database.raArchiveDao.deleteSlicesOfAnalysis(analysis.id)
            if (slices.isNotEmpty()) {
                val now = System.currentTimeMillis()
                database.raArchiveDao.upsertSlices(slices.map { row ->
                    RaChapterSliceEntity(
                        analysisId = analysis.id,
                        bookKey = build.bookKey,
                        chapterIndex = build.chapterIndex,
                        sliceNo = row.sliceNo,
                        paragraphIndex = row.paragraphIndex,
                        fragIndex = row.fragIndex,
                        start = row.start,
                        end = row.end,
                        text = row.text,
                        splitterVersion = sliceSplitterVersion,
                        contentHash = sliceContentHash,
                        s1Speaker = row.speaker,
                        s1Emotion = row.emotion,
                        s1Instruction = row.instruction,
                        s1SoftFixed = row.softFixed,
                        createdAt = now,
                    )
                })
            }
        }
        if (checkpoint == null) return
        val now = System.currentTimeMillis()
        val generation = input?.generation ?: 0L
        val key = listOf(build.bookKey, build.sourceKey, build.chapterIndex, build.contentHash, checkpoint.stage, generation)
            .joinToString("|")
        database.raPlanADao.upsertCheckpoint(
            io.legado.app.data.entities.readaloud.RaStageCheckpointEntity(
                id = "cp_" + RaPlanARepository.digest(key).take(32),
                bookKey = build.bookKey,
                sourceKey = build.sourceKey,
                chapterIndex = build.chapterIndex,
                contentHash = build.contentHash,
                stage = checkpoint.stage,
                generation = generation,
                semanticVersion = checkpoint.semanticVersion,
                inputFingerprint = checkpoint.inputFingerprint,
                parentDigest = checkpoint.parentDigest,
                payloadJson = checkpoint.payloadJson,
                modelId = checkpoint.modelId,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    private suspend fun writeObservations(book: String, attributes: List<RaAttributeObservation>, relations: List<RaRelationObservation>) {
        if (attributes.isEmpty() && relations.isEmpty()) return
        val overrides = database.raPlanADao.overridesOfBook(book)
        val suppressed = overrides.filter { it.deleted }
            .mapTo(HashSet()) { it.subjectKey to it.fieldKey }
        val locked = overrides.filter { it.locked }
            .mapTo(HashSet()) { it.subjectKey to it.fieldKey }
        val now = System.currentTimeMillis()
        attributes.filterNot { it.characterId to it.overrideKey() in suppressed }.forEach {
            characterDao.insertAttribute(it.toEntity())
        }
        // 明示性别/年龄：后章确证必须升级档案字段与 state/grade；用户锁定字段优先，绝不覆盖。
        attributes.filter { it.source == "explicit" && it.key in setOf("gender", "ageBand") }.forEach { attr ->
            val fieldLocked = (attr.characterId to attr.key) in locked ||
                (attr.characterId to attr.overrideKey()) in locked
            if (fieldLocked) return@forEach
            val character = characterDao.character(attr.characterId) ?: return@forEach
            if (character.bookKey != book) return@forEach
            val state = attr.state.ifBlank { if (attr.grade == "A") "已确认" else "推定" }
            val grade = attr.grade
            fun rank(value: String) = when (value) { "A" -> 4; "B" -> 3; "C" -> 2; "D" -> 1; else -> 0 }
            if (grade !in setOf("A", "B") || state in setOf("冲突", "存疑")) return@forEach
            val oldValue = if (attr.key == "gender") character.gender else character.ageBand
            val oldGrade = if (attr.key == "gender") character.genderGrade else character.ageGrade
            if (oldValue != "未知" && rank(grade) < rank(oldGrade)) return@forEach
            if (attr.key == "gender" && attr.value in setOf("男", "女")) {
                characterDao.updateGenderFacts(attr.characterId, attr.value, state, grade, now)
            } else if (attr.key == "ageBand" && attr.value in setOf("幼年", "少年", "青年", "中年", "老年")
            ) {
                characterDao.updateAgeFacts(attr.characterId, attr.value, state, grade, now)
            }
        }
        relations.filterNot { it.characterId to it.overrideKey() in suppressed }.forEach {
            characterDao.insertRelation(it.toEntity())
        }
    }

    override suspend fun saveLinePerformance(
        analysis: RaAnalysis,
        planId: String,
        lines: List<io.legado.app.domain.gateway.RaDirectionLine>,
    ): Boolean {
        val now = System.currentTimeMillis()
        val prior = directionDao.plan(analysis.id, "LINE_PERFORMANCE")?.directorRevision ?: 0L
        directionDao.savePlan(
            plan = RaDirectionPlanEntity(
                id = planId,
                analysisId = analysis.id,
                bookKey = analysis.bookKey,
                chapterIndex = analysis.chapterIndex,
                module = "LINE_PERFORMANCE",
                status = "READY",
                directorRevision = prior + 1,
                identityRevisionSnapshot = 0,
                origin = analysis.origin.storageValue,
                createdAt = now,
                updatedAt = now,
            ),
            lines = lines.map { line ->
                RaDirectionLineEntity(
                    planId = planId,
                    segmentId = line.segmentId,
                    emotionTag = line.emotionTag,
                    instruction = line.instruction,
                    createdAt = now,
                    updatedAt = now,
                )
            },
            audio = emptyList(),
            scenes = emptyList(),
        )
        return true
    }

    override suspend fun reviseBatchIdentity(
        analysis: RaAnalysis,
        generation: Long,
        speakers: List<RaLocalSpeaker>,
        attributes: List<RaAttributeObservation>,
        relations: List<RaRelationObservation>,
    ) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val current = dao.getBuild(analysis.bookKey, analysis.sourceKey, analysis.chapterIndex)
            val saved = analysis.toEntity()
            check(analysis.batchId != null && analysis.status == RaAnalysisStatus.RESOLVED &&
                current?.analysisId == analysis.id && current.contentHash == analysis.contentHash &&
                current.state == RaChapterState.IDENTITY_READY.storageValue && dao.getAnalysisById(analysis.id) == saved &&
                canUseGeneration(analysis.bookKey, analysis.chapterIndex, generation) &&
                matchingBatchBodies(analysis.sourceKey, listOf(saved)).isNotEmpty())

            val stored = dao.localSpeakers(analysis.id).associateBy { it.id }
            val revised = speakers.associateBy { it.id }
            val previous = speakers.map { replacement ->
                val old = stored.getValue(replacement.id)
                check(old.resolution == RaResolution.BATCH_LINKED.storageValue && old.characterId != null &&
                    replacement.analysisId == analysis.id && replacement.characterId != null &&
                    (old.characterId != replacement.characterId || old.resolution != replacement.resolution.storageValue))
                old
            }
            val changes = previous.associate { old -> old.localKey to (old to revised.getValue(old.id).toEntity()) }
            reviseAutomaticBindings(saved, changes)
            for (copy in reuseCopies(saved)) reviseAutomaticBindings(copy, changes)
            writeObservations(analysis.bookKey, attributes, relations)

            val movedByCharacter = previous.filter { revised.getValue(it.id).characterId != it.characterId }
                .groupBy { requireNotNull(it.characterId) }
            for ((characterId, moved) in movedByCharacter) {
                val oldNames = RaNameUtils.normalizeAll(moved.flatMap { jsonArrayToList(it.surfaceNames) + it.primaryName })
                val liveNames = RaNameUtils.normalizeAll(dao.currentSpeakersOfCharacter(characterId).flatMap {
                    jsonArrayToList(it.surfaceNames) + it.primaryName
                })
                characterDao.aliasesOf(characterId).filter {
                    it.source == RaCharacterAlias.BATCH_LINK_SOURCE && it.normalized in oldNames && it.normalized !in liveNames
                }.forEach { characterDao.deleteAlias(characterId, it.normalized) }
            }
        }
    }

    private fun observationOf(analysis: RaChapterAnalysisEntity): JSONObject =
        runCatching { JSONObject(analysis.observationJson) }.getOrElse { JSONObject() }

    private suspend fun reuseCopies(origin: RaChapterAnalysisEntity) =
        dao.currentAnalysesByContentHash(origin.bookKey, origin.chapterIndex, origin.contentHash, origin.resolverVersion)
            .filter {
                val observation = observationOf(it)
                observation.optString("reusedFromAnalysisId") == origin.id &&
                    observation.optLong("reusedFromCreatedAt", -1) == origin.createdAt
            }

    private suspend fun reviseAutomaticBindings(
        analysis: RaChapterAnalysisEntity,
        changes: Map<String, Pair<RaLocalSpeakerEntity, RaLocalSpeakerEntity>>,
    ) {
        val now = System.currentTimeMillis()
        val updates = dao.localSpeakers(analysis.id).mapNotNull { speaker ->
            val (old, next) = changes[speaker.localKey] ?: return@mapNotNull null
            if (speaker.characterId != old.characterId || speaker.resolution != old.resolution) return@mapNotNull null
            speaker to speaker.copy(characterId = next.characterId, resolution = next.resolution, updatedAt = now)
        }
        if (updates.isEmpty()) return
        dao.upsertLocalSpeakers(updates.map { it.second })
        val moved = updates.filter { (old, next) -> old.characterId != next.characterId }.associateBy { it.first.id }
        if (moved.isEmpty()) return
        val segments = dao.segments(analysis.id).mapNotNull { segment ->
            val (old, next) = moved[segment.localSpeakerId] ?: return@mapNotNull null
            if (segment.source == SpeechResolutionSource.User.storageValue || segment.characterId != old.characterId) return@mapNotNull null
            segment.copy(characterId = next.characterId, updatedAt = now)
        }
        if (segments.isNotEmpty()) dao.upsertSegments(segments)
    }

    private suspend fun canPublish(target: RaIdentityCommit, current: RaChapterBuildEntity?): Boolean {
        val (analysis, build, expected) = target
        target.input?.reanalysisBase?.let { base ->
            // Keep the old playable pointer while a forced draft (new id) is built and arbitrated.
            return analysis.origin == RaAnalysisOrigin.USER_REANALYZE && analysis.status == RaAnalysisStatus.RESOLVED &&
                current == base.toEntity() && expected?.analysisId == analysis.id &&
                dao.getAnalysisById(analysis.id)?.let {
                    it.status == RaAnalysisStatus.EXTRACTED.storageValue && it.contentHash == analysis.contentHash &&
                        it.resolverVersion == analysis.resolverVersion
                } == true
        }
        if (expected != null) {
            if (current != expected.toEntity() || current.state != RaChapterState.EXTRACTED.storageValue ||
                current.analysisId != analysis.id || current.contentHash != analysis.contentHash
            ) return false
            val extracted = dao.getAnalysisById(analysis.id) ?: return false
            return extracted.status == RaAnalysisStatus.EXTRACTED.storageValue &&
                extracted.resolverVersion == analysis.resolverVersion && extracted.contentHash == analysis.contentHash
        }
        val newer = current == null || build.updatedAt > current.updatedAt ||
            (build.updatedAt == current.updatedAt && current.state !in publishedStates)
        val wouldReplaceReady = current?.state == RaChapterState.IDENTITY_READY.storageValue &&
            current.contentHash == build.contentHash && build.state != RaChapterState.IDENTITY_READY &&
            current.analysisId?.let { dao.getAnalysisById(it) }?.resolverVersion == analysis.resolverVersion
        return newer && !wouldReplaceReady
    }

    private val publishedStates = setOf(RaChapterState.EXTRACTED, RaChapterState.IDENTITY_READY, RaChapterState.FAILED)
        .mapTo(HashSet()) { it.storageValue }

    private fun RaSegment.applyOverride(override: RaSegmentOverrideEntity): RaSegment = when {
        override.narrator -> copy(
            roleType = SpeechRoleType.Narrator,
            characterId = null,
            localSpeakerId = null,
            surfaceName = "",
            seq = 0,
            voiceProfileId = null,
            source = SpeechResolutionSource.User,
        )
        override.characterId != null -> copy(
            roleType = if (roleType == SpeechRoleType.Narrator) SpeechRoleType.Character else roleType,
            characterId = override.characterId,
            voiceProfileId = override.voiceProfileId,
            source = SpeechResolutionSource.User,
        )
        override.voiceProfileId != null && roleType != SpeechRoleType.Narrator -> copy(
            voiceProfileId = override.voiceProfileId,
            source = SpeechResolutionSource.User,
        )
        else -> this
    }

    override suspend fun segments(analysisId: String): List<RaSegment> = withContext(Dispatchers.IO) {
        dao.segments(analysisId).map(RaSegmentEntity::toDomain)
    }

    override suspend fun saveChapterSlices(
        analysisId: String,
        bookKey: String,
        chapterIndex: Int,
        contentHash: String,
        splitterVersion: String,
        rows: List<RaSliceRow>,
    ) = withContext(Dispatchers.IO) {
        database.raArchiveDao.deleteSlicesOfAnalysis(analysisId)
        if (rows.isNotEmpty()) {
            val now = System.currentTimeMillis()
            database.raArchiveDao.upsertSlices(rows.map { row ->
                RaChapterSliceEntity(
                    analysisId = analysisId,
                    bookKey = bookKey,
                    chapterIndex = chapterIndex,
                    sliceNo = row.sliceNo,
                    paragraphIndex = row.paragraphIndex,
                    fragIndex = row.fragIndex,
                    start = row.start,
                    end = row.end,
                    text = row.text,
                    splitterVersion = splitterVersion,
                    contentHash = contentHash,
                    s1Speaker = row.speaker,
                    s1Emotion = row.emotion,
                    s1Instruction = row.instruction,
                    s1SoftFixed = row.softFixed,
                    createdAt = now,
                )
            })
        }
    }

    override suspend fun publishedSliceTexts(bookKey: String): List<String> = withContext(Dispatchers.IO) {
        val activeIds = dao.allBuildsOf(bookKey)
            .filter { it.state == "IDENTITY_READY" && !it.analysisId.isNullOrBlank() }
            .mapNotNullTo(HashSet()) { it.analysisId }
        if (activeIds.isEmpty()) return@withContext emptyList()
        database.raArchiveDao.slicesOfBook(bookKey)
            .filter { it.analysisId in activeIds }
            .map { it.text }
    }

    override suspend fun segmentsOfChapter(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
    ): List<RaSegment> = withContext(Dispatchers.IO) {
        val rows = dao.segmentsOfChapter(bookKey, sourceKey, chapterIndex)
        if (rows.isNotEmpty()) {
            rows.map(RaSegmentEntity::toDomain)
        } else {
            // 兼容旧数据/刚迁移：没有 build 指针时退回当前 sourceKey 的最新分析
            dao.latestAnalysisForSource(bookKey, sourceKey, chapterIndex)
                ?.let { dao.segments(it.id).map(RaSegmentEntity::toDomain) }
                .orEmpty()
        }
    }

    override suspend fun lineCounts(bookKey: String, sourceKey: String): Map<Int, Int> =
        withContext(Dispatchers.IO) {
            dao.lineCounts(bookKey, sourceKey).associate { it.chapterIndex to it.lineCount }
        }

    override suspend fun localSpeakers(analysisId: String): List<RaLocalSpeaker> =
        withContext(Dispatchers.IO) {
            dao.localSpeakers(analysisId).map(RaLocalSpeakerEntity::toDomain)
        }

    override suspend fun localMentions(analysisId: String): List<RaLocalMention> =
        withContext(Dispatchers.IO) {
            dao.localMentions(analysisId).map(RaLocalMentionEntity::toDomain)
        }

    override suspend fun evidence(analysisId: String): List<RaEvidence> = withContext(Dispatchers.IO) {
        dao.evidence(analysisId).map(RaEvidenceEntity::toDomain)
    }

    override suspend fun evidenceOfCharacter(
        bookKey: String,
        characterId: String,
        limit: Int,
    ): List<RaEvidence> = withContext(Dispatchers.IO) {
        dao.evidenceOfCharacter(bookKey, characterId, limit).map(RaEvidenceEntity::toDomain)
    }

    override suspend fun overrides(bookKey: String, chapterIndex: Int): List<RaSegmentOverride> =
        withContext(Dispatchers.IO) {
            dao.overrides(bookKey, chapterIndex).map { entity ->
                RaSegmentOverride(
                    bookKey = entity.bookKey,
                    chapterIndex = entity.chapterIndex,
                    paragraphIndex = entity.paragraphIndex,
                    textHash = entity.textHash,
                    characterId = entity.characterId,
                    narrator = entity.narrator,
                    voiceProfileId = entity.voiceProfileId,
                )
            }
        }

    override suspend fun updateLocalSpeakerResolution(
        localSpeakerId: String,
        characterId: String?,
        resolution: String,
    ) = withContext(Dispatchers.IO) {
        dao.updateLocalSpeaker(localSpeakerId, characterId, resolution, System.currentTimeMillis())
    }

    override suspend fun saveOverride(
        bookKey: String,
        chapterIndex: Int,
        paragraphIndex: Int,
        textHash: String,
        characterId: String?,
        narrator: Boolean,
        voiceProfileId: String?,
    ) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val override = RaSegmentOverrideEntity(
                bookKey = bookKey,
                chapterIndex = chapterIndex,
                paragraphIndex = paragraphIndex,
                textHash = textHash,
                characterId = characterId,
                narrator = narrator,
                voiceProfileId = if (narrator) null else voiceProfileId,
                updatedAt = System.currentTimeMillis(),
            )
            dao.upsertOverride(override)
            val matches = dao.currentSegmentsForOverride(bookKey, chapterIndex, paragraphIndex)
                .filter { it.spanOverrideKey() == textHash || MD5Utils.md5Encode16(it.text) == textHash }
                .map { it.toDomain().applyOverride(override).copy(updatedAt = override.updatedAt).toEntity() }
            if (matches.isNotEmpty()) dao.upsertSegments(matches)
            if (narrator) matches.forEach { directionDao.deleteLinePerformanceForSegment(it.id) }
        }
    }

    override suspend fun deleteChapters(
        bookKey: String,
        sourceKey: String,
        chapterIndexes: List<Int>,
        rollbackFrom: Int?,
        bookName: String,
    ) = withContext(Dispatchers.IO) {
        if (chapterIndexes.isEmpty() && rollbackFrom == null) return@withContext
        database.withTransaction {
            val targets = if (rollbackFrom == null) chapterIndexes else {
                (chapterIndexes + dao.allBuildsOf(bookKey).map { it.chapterIndex } +
                    dao.allAnalysesOf(bookKey).map { it.chapterIndex } + dao.overridesOfBook(bookKey).map { it.chapterIndex })
                    .filter { it >= rollbackFrom }.distinct()
            }
            recordDeletion(bookKey, targets, rollbackFrom)
            if (targets.isEmpty()) return@withTransaction
            val analysisIds = dao.analysesForChapters(bookKey, targets).map { it.id }
            val urls = dao.identitiesOf(bookKey).map { it.bookUrl }.toSet()
            if (bookName.isNotBlank()) AudioPlanStore.delete(bookKey, urls, targets.toSet(), rollbackFrom)
            val localSpeakerIds = if (analysisIds.isEmpty()) emptySet() else dao.localSpeakerIdsOf(analysisIds).toSet()
            val deletedEvidenceIds = if (analysisIds.isEmpty()) emptySet() else dao.evidenceByAnalysisIds(analysisIds)
                .mapTo(HashSet()) { it.id }
            // Read names while the owners and proof excerpts still exist, even when both will be deleted.
            val lostProofs = if (analysisIds.isEmpty()) emptyList()
                else pruneDecisionEvidence(bookKey, localSpeakerIds, deletedEvidenceIds)
            val links = characterDao.linksOfBook(bookKey)
            directionDao.plansOfChapters(bookKey, targets).forEach { directionDao.deletePlanCompletely(it.id) }
            if (analysisIds.isNotEmpty()) {
                dao.deleteSegmentsByAnalysisIds(analysisIds)
                dao.deleteLocalSpeakersByAnalysisIds(analysisIds)
                dao.deleteLocalMentionsByAnalysisIds(analysisIds)
                dao.deleteEvidenceByAnalysisIds(analysisIds)
                dao.deleteAnalysesByIds(analysisIds)
            }
            dao.deleteBuildsAllSources(bookKey, targets)
            dao.deleteOverridesOfChapters(bookKey, targets)
            targets.forEach { database.raPlanADao.deleteChapterCheckpoints(bookKey, it) }
            // 回滚/删章：清理这些章节贡献的观察与 AI 约束（用户手动编辑保留）
            characterDao.deleteAttributesFromChapters(bookKey, targets)
            characterDao.deleteRelationsFromChapters(bookKey, targets)
            // 别名按“是否仍有保留章节支持”删除；firstChapter 只是首次出现，不代表唯一贡献
            val survivingSpeakers = dao.localSpeakersOutsideChapters(bookKey, targets)
            characterDao.aliasesOfBook(bookKey)
                .filter {
                    it.source in ordinaryAutomaticAliases && it.firstChapter in targets
                }
                .forEach { alias ->
                    val supported = survivingSpeakers.any { speaker ->
                        speaker.characterId == alias.characterId &&
                            (speaker.primaryName == alias.surface ||
                                jsonArrayToList(speaker.surfaceNames).contains(alias.surface))
                    }
                    if (!supported) {
                        characterDao.deleteAlias(alias.characterId, alias.normalized)
                    }
                }
            links.filter { link ->
                val ids = jsonArrayToList(link.evidenceIds)
                link.source == "ai" &&
                    ids.isNotEmpty() &&
                    ids.all { it in deletedEvidenceIds }
            }.forEach { link ->
                characterDao.deleteLink(link.id)
                if (link.kind == "SAME") {
                    val redirect = characterDao.redirect(link.aCharacterId) ?: characterDao.redirect(link.bCharacterId)
                    if (redirect?.reason?.startsWith("ai_merge|") == true) {
                        revertCharacterMerge(database, redirect.fromCharacterId, confirmDifferent = false, eventId = "", user = false)
                    }
                }
            }
            revokeUnsupportedProofs(bookKey, lostProofs)
        }
    }

    private val ordinaryAutomaticAliases = setOf("ai", RaCharacterAlias.BATCH_LINK_SOURCE)

    private data class PublishedProof(
        val decision: RaIdentityDecisionEntity,
        val ownerId: String,
        val aliasNames: Set<String>,
        val evidenceIds: List<String>,
        val edge: RaTextAliasEdge? = null,
        val legacyChapter: Int? = null,
    ) {
        val characterId: String get() = requireNotNull(decision.chosenCharacterId)
        val binding: Boolean get() = decision.isBindingProof()
    }

    private suspend fun readProof(
        decision: RaIdentityDecisionEntity,
        evidence: Map<String, RaEvidenceEntity>,
    ): PublishedProof? {
        if (!decision.isProof()) return null
        val actor = decision.chosenCharacterId ?: return null
        val ownerId = decision.localSpeakerId
        val speaker = dao.localSpeaker(ownerId)
        val owner = speaker?.characterId ?: dao.localMention(ownerId)?.characterId
        if (owner != actor) return null
        val ids = jsonArrayToList(decision.evidenceIds)
        if (ids.isEmpty()) return null
        val edge = RaTextAliasEdge.fromReason(decision.reason)
        if (edge != null) {
            val excerpt = ids.singleOrNull()?.let(evidence::get)?.toDomain() ?: return null
            if (!excerpt.supportsTextAlias(edge, ownerId)) return null
            return PublishedProof(decision, ownerId, setOf(edge.subject, edge.other), ids, edge)
        }
        if (speaker == null) return null
        val ownNames = jsonArrayToList(speaker.surfaceNames) + speaker.primaryName
        if (decision.isBindingProof()) {
            return PublishedProof(decision, ownerId, RaNameUtils.normalizeAll(ownNames).toSet(), ids)
        }
        val legacy = ids.mapNotNull(evidence::get).map { it.toDomain() }.filter { it.isVerifiedEqualityFor(speaker) }
        if (decision.reason == LEGACY_ALIAS_LINK) {
            // 旧版从客体快链时，把新主体写成普通 ai 别名。只有证据所在章新增的称呼受影响。
            val introduced = legacy.flatMap { it.quotedSubjects(ownNames) }.toSet()
            val chapter = legacy.firstOrNull()?.sourceChapter?.minus(1) ?: return null
            val excerpt = legacy.singleOrNull()
            val subject = introduced.singleOrNull()
            val edge = if (subject != null && excerpt != null && ids.size == 1) {
                RaTextAliasEdge(subject, RaNameUtils.normalize(excerpt.objectText))
            } else null
            return PublishedProof(decision, ownerId, introduced, ids, edge, legacyChapter = chapter)
        }
        val excerpt = legacy.singleOrNull() ?: return null
        val subject = excerpt.quotedSubjects(listOf(speaker.primaryName)).singleOrNull() ?: return null
        val other = RaNameUtils.normalize(excerpt.objectText)
        return PublishedProof(decision, ownerId, setOf(subject, other), ids, RaTextAliasEdge(subject, other))
    }

    private fun RaEvidence.isVerifiedEqualityFor(speaker: RaLocalSpeakerEntity) =
        verified && scope == RaEvidenceScope.MAIN_TEXT && type == RaEvidenceType.ALIAS_EQUAL && subjectLocalId == speaker.id

    private suspend fun pruneDecisionEvidence(
        bookKey: String,
        deletedSpeakers: Set<String>,
        deletedEvidence: Set<String>,
    ): List<PublishedProof> {
        val lost = ArrayList<PublishedProof>()
        for (decision in characterDao.decisionsOfBook(bookKey)) {
            val ids = jsonArrayToList(decision.evidenceIds)
            val retained = ids.filterNot { it in deletedEvidence }
            val removeOwner = decision.localSpeakerId in deletedSpeakers
            if (!removeOwner && retained.size == ids.size) continue
            if (decision.isProof()) {
                val excerpts = if (decision.isBindingProof()) emptyMap() else dao.evidenceByIds(ids).associateBy { it.id }
                readProof(decision, excerpts)?.let(lost::add)
            }
            // Never shorten a proof path. A separate complete path is a separate decision.
            if (removeOwner || retained.isEmpty() || decision.isProof()) {
                characterDao.deleteDecision(decision.id)
            } else {
                characterDao.updateDecisionEvidenceIds(decision.id, listToJsonArray(retained))
            }
        }
        return lost
    }

    private suspend fun revokeUnsupportedProofs(bookKey: String, lost: List<PublishedProof>) {
        if (lost.isEmpty()) return
        val lostByActor = lost.groupBy { it.characterId }
        val paths = characterDao.decisionsOfBook(bookKey)
            .filter { it.chosenCharacterId in lostByActor && it.isProof() }
            .associateWith { jsonArrayToList(it.evidenceIds) }
        val evidence = paths.values.flatten().distinct().chunked(500)
            .flatMap { dao.evidenceByIds(it) }.associateBy { it.id }
        val remaining = paths.mapNotNull { (decision, ids) ->
            if (ids.any { it !in evidence }) null else readProof(decision, evidence)
        }.groupBy { it.characterId }
        val now = System.currentTimeMillis()
        for ((actor, lostPaths) in lostByActor) {
            val aliases = characterDao.aliasesOf(actor)
            val candidates = remaining[actor].orEmpty()
            val legacyNames = (lostPaths + candidates).filter { it.legacyChapter != null }
                .flatMapTo(HashSet()) { proof -> proof.aliasNames.map { it to proof.legacyChapter } }
            val roots = aliases.filterNot { alias ->
                alias.isGeneric || alias.source in dependentAliases ||
                    (alias.source == "ai" && (alias.normalized to alias.firstChapter) in legacyNames)
            }.mapTo(HashSet()) { it.normalized }
            val reachable = reachableTextAliases(roots, candidates.mapNotNull { proof ->
                proof.edge?.let { it to proof.evidenceIds.single() }
            })
            val complete = candidates.filter { proof -> proof.binding || proof.edge?.subject in reachable }
            val liveNames = complete.flatMapTo(HashSet()) { it.aliasNames }
            val liveBindings = complete.filter { it.binding }.mapTo(HashSet()) { it.ownerId }
            for (path in lostPaths.filter { it.binding }.distinctBy { it.ownerId }) {
                val speaker = dao.localSpeaker(path.ownerId) ?: continue
                if (speaker.characterId != actor || speaker.id in liveBindings ||
                    speaker.resolution != RaResolution.RESOLVED.storageValue
                ) continue
                val primary = RaNameUtils.normalize(speaker.primaryName)
                if (primary in reachable) {
                    val chain = generateSequence(reachable[primary]) { reachable[it.first] }.map { it.second }.toList()
                    if (chain.isNotEmpty()) characterDao.insertDecision(path.decision.copy(
                        evidenceIds = listToJsonArray(chain.asReversed()), createdAt = now,
                    ))
                    continue
                }
                val analysis = dao.getAnalysisById(speaker.analysisId) ?: continue
                val weak = speaker.copy(resolution = RaResolution.BATCH_LINKED.storageValue)
                dao.updateLocalSpeaker(speaker.id, actor, weak.resolution, now)
                for (copy in reuseCopies(analysis)) reviseAutomaticBindings(copy, mapOf(speaker.localKey to (speaker to weak)))
            }
            val affectedNames = (lostPaths + candidates.filter { it.edge != null }).flatMapTo(HashSet()) { it.aliasNames }
            val downgraded = aliases.filter { alias ->
                val dependent = alias.source == RaCharacterAlias.BATCH_PROOF_SOURCE ||
                    (alias.source == "ai" && (alias.normalized to alias.firstChapter) in legacyNames)
                dependent && alias.normalized in affectedNames && alias.normalized !in liveNames && alias.normalized !in reachable
            }.map { it.copy(source = RaCharacterAlias.BATCH_LINK_SOURCE, updatedAt = now) }
            if (downgraded.isNotEmpty()) characterDao.upsertAliases(downgraded)
        }
    }

    override suspend fun deleteBook(bookKey: String, bookName: String) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val identities = dao.identitiesOf(bookKey)
            val urls = identities.map { it.bookUrl }.toSet()
            recordDeletion(bookKey, bookUrls = urls)
            if (bookName.isNotBlank()) AudioPlanStore.delete(bookKey, urls)
            directionDao.deleteLinesOfBook(bookKey)
            directionDao.deleteAudioOfBook(bookKey)
            directionDao.deleteScenesOfBook(bookKey)
            directionDao.deletePlansOfBook(bookKey)
            directionDao.deleteScenesOfBookEntities(bookKey)
            characterDao.deleteVoiceProfilesOfBook(bookKey)
            characterDao.deleteAliasesOfBook(bookKey)
            val characters = characterDao.allCharacters(bookKey)
            characters.forEach { character ->
                characterDao.deleteAttributes(character.id)
                characterDao.deleteRelations(character.id)
            }
            characterDao.deleteLinksOfBook(bookKey)
            characterDao.deleteRedirectsOfBook(bookKey)
            characterDao.deleteDecisionsOfBook(bookKey)
            dao.deleteLocalMentionsOfBook(bookKey)
            dao.deleteLocalSpeakersOfBook(bookKey)
            dao.deleteEvidenceOfBook(bookKey)
            dao.deleteSegmentsOfBook(bookKey)
            dao.deleteAnalysesOfBook(bookKey)
            dao.deleteOverridesOfBook(bookKey)
            database.raPlanADao.deleteBookCheckpoints(bookKey)
            database.raPlanADao.deleteOverridesOfBook(bookKey)
            database.raPlanADao.deleteEventsOfBook(bookKey)
            database.raArchiveDao.deleteSlicesOfBook(bookKey)
            database.raArchiveDao.deleteEntriesOfBook(bookKey)
            database.raArchiveDao.deleteTasksOfBook(bookKey)
            database.raArchiveDao.deleteCorrectionTasksOfBook(bookKey)
            database.raArchiveDao.deleteProposalsOfBook(bookKey)
            database.raArchiveDao.deleteRisksOfBook(bookKey)
            characters.forEach { characterDao.deleteCharacter(it.id) }
            dao.allBuildsOf(bookKey).forEach {
                dao.deleteBuilds(bookKey, it.sourceKey, listOf(it.chapterIndex))
            }
            identities.forEach { dao.deleteIdentity(it.bookUrl) }
        }
    }
}

internal fun RaChapterBuildEntity.toDomain() = RaChapterBuild(
    bookKey = bookKey,
    sourceKey = sourceKey,
    chapterIndex = chapterIndex,
    contentHash = contentHash,
    state = RaChapterState.fromStorage(state),
    analysisId = analysisId,
    failReason = failReason,
    attempts = attempts,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaChapterBuild.toEntity() = RaChapterBuildEntity(
    bookKey = bookKey,
    sourceKey = sourceKey,
    chapterIndex = chapterIndex,
    contentHash = contentHash,
    state = state.storageValue,
    analysisId = analysisId,
    failReason = failReason,
    attempts = attempts,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaChapterAnalysisEntity.toDomain() = RaAnalysis(
    id = id,
    bookKey = bookKey,
    sourceKey = sourceKey,
    chapterIndex = chapterIndex,
    contentHash = contentHash,
    resolverVersion = resolverVersion,
    status = RaAnalysisStatus.fromStorage(status),
    origin = RaAnalysisOrigin.fromStorage(origin),
    batchId = batchId,
    modelId = modelId,
    observationJson = observationJson,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaAnalysis.toEntity() = RaChapterAnalysisEntity(
    id = id,
    bookKey = bookKey,
    sourceKey = sourceKey,
    chapterIndex = chapterIndex,
    contentHash = contentHash,
    resolverVersion = resolverVersion,
    status = status.storageValue,
    origin = origin.storageValue,
    batchId = batchId,
    modelId = modelId,
    observationJson = observationJson,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaSegmentEntity.toDomain() = RaSegment(
    id = id,
    analysisId = analysisId,
    bookKey = bookKey,
    chapterIndex = chapterIndex,
    paragraphIndex = paragraphIndex,
    start = start,
    end = end,
    chapterPosition = chapterPosition,
    text = text,
    roleType = SpeechRoleType.fromStorage(roleType),
    seq = seq,
    localSpeakerId = localSpeakerId,
    characterId = characterId,
    surfaceName = surfaceName,
    confidence = confidence,
    source = SpeechResolutionSource.fromStorage(source),
    voiceEffect = voiceEffect,
    sliceNoStart = sliceNoStart,
    sliceNoEnd = sliceNoEnd,
    sliceNosJson = sliceNosJson,
    voiceProfileId = voiceProfileId,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaSegment.toEntity() = RaSegmentEntity(
    id = id,
    analysisId = analysisId,
    bookKey = bookKey,
    chapterIndex = chapterIndex,
    paragraphIndex = paragraphIndex,
    start = start,
    end = end,
    chapterPosition = chapterPosition,
    text = text,
    roleType = roleType.storageValue,
    seq = seq,
    localSpeakerId = localSpeakerId,
    characterId = characterId,
    surfaceName = surfaceName,
    confidence = confidence,
    source = source.storageValue,
    voiceEffect = voiceEffect,
    sliceNoStart = sliceNoStart,
    sliceNoEnd = sliceNoEnd,
    sliceNosJson = sliceNosJson,
    voiceProfileId = voiceProfileId,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaLocalSpeakerEntity.toDomain() = RaLocalSpeaker(
    id = id,
    analysisId = analysisId,
    localKey = localKey,
    surfaceNames = jsonArrayToList(surfaceNames),
    primaryName = primaryName,
    roleType = roleType,
    gender = gender,
    ageBand = ageBand,
    batchEntityId = batchEntityId,
    characterId = characterId,
    resolution = RaResolution.fromStorage(resolution),
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaLocalSpeaker.toEntity() = RaLocalSpeakerEntity(
    id = id,
    analysisId = analysisId,
    localKey = localKey,
    surfaceNames = listToJsonArray(surfaceNames),
    primaryName = primaryName,
    roleType = roleType,
    gender = gender,
    ageBand = ageBand,
    batchEntityId = batchEntityId,
    characterId = characterId,
    resolution = resolution.storageValue,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaLocalMentionEntity.toDomain() = RaLocalMention(
    id = id,
    analysisId = analysisId,
    localKey = localKey,
    surfaceNames = jsonArrayToList(surfaceNames),
    primaryName = primaryName,
    roleType = roleType,
    gender = gender,
    ageBand = ageBand,
    batchEntityId = batchEntityId,
    characterId = characterId,
    resolution = RaResolution.fromStorage(resolution),
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaLocalMention.toEntity() = RaLocalMentionEntity(
    id = id,
    analysisId = analysisId,
    localKey = localKey,
    surfaceNames = listToJsonArray(surfaceNames),
    primaryName = primaryName,
    roleType = roleType,
    gender = gender,
    ageBand = ageBand,
    batchEntityId = batchEntityId,
    characterId = characterId,
    resolution = resolution.storageValue,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaEvidenceEntity.toDomain() = RaEvidence(
    id = id,
    bookKey = bookKey,
    analysisId = analysisId,
    sourceChapter = sourceChapter,
    paragraphIndex = paragraphIndex,
    start = start,
    end = end,
    excerpt = excerpt,
    type = RaEvidenceType.fromStorage(type),
    subjectLocalId = subjectLocalId,
    objectText = objectText,
    scope = RaEvidenceScope.fromStorage(scope),
    verified = verified,
    objectLocalId = objectLocalId,
    locator = locator,
    assertion = assertion,
    support = support,
    anchorsJson = anchorsJson,
    groupKey = groupKey,
    subKind = subKind,
    grade = grade,
    state = state,
    mode = mode,
    polarity = polarity,
    storyScope = storyScope,
    refsJson = refsJson,
    semanticKey = semanticKey,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaEvidence.toEntity() = RaEvidenceEntity(
    id = id,
    bookKey = bookKey,
    analysisId = analysisId,
    sourceChapter = sourceChapter,
    paragraphIndex = paragraphIndex,
    start = start,
    end = end,
    excerpt = excerpt,
    type = type.storageValue,
    subjectLocalId = subjectLocalId,
    objectText = objectText,
    scope = scope.storageValue,
    verified = verified,
    objectLocalId = objectLocalId,
    locator = locator,
    assertion = assertion,
    support = support,
    anchorsJson = anchorsJson,
    groupKey = groupKey,
    subKind = subKind,
    grade = grade,
    state = state,
    mode = mode,
    polarity = polarity,
    storyScope = storyScope,
    refsJson = refsJson,
    semanticKey = semanticKey,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun jsonArrayToList(raw: String): List<String> = runCatching {
    val arr = JSONArray(raw)
    buildList { for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(::add) }
}.getOrDefault(emptyList())

internal fun listToJsonArray(values: Collection<String>): String = runCatching {
    JSONArray().apply { values.forEach { put(it) } }.toString()
}.getOrDefault("[]")

private const val LEGACY_ALIAS_LINK = "ALIAS_EQUAL 确定性链接"

private val dependentAliases = setOf(RaCharacterAlias.BATCH_LINK_SOURCE, RaCharacterAlias.BATCH_PROOF_SOURCE)

private fun RaIdentityDecisionEntity.isBindingProof() =
    reason == BATCH_BINDING_CONFIRMATION || reason == BATCH_BINDING_REVISION

private fun RaIdentityDecisionEntity.isProof() = isBindingProof() || reason == TEXT_ALIAS_PROOF ||
    reason == LEGACY_ALIAS_LINK || RaTextAliasEdge.fromReason(reason) != null
