package io.legado.app.data.repository

import io.legado.app.help.readaloud.fourstage.isOwnedByBook

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.readaloud.RaBuildDao
import io.legado.app.data.dao.readaloud.RaCharacterDao
import io.legado.app.data.entities.readaloud.RaAttributeObsEntity
import io.legado.app.data.entities.readaloud.RaBookIdentityEntity
import io.legado.app.data.entities.readaloud.RaChapterAnalysisEntity
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaCharacterAliasEntity
import io.legado.app.data.entities.readaloud.RaCharacterEntity
import io.legado.app.data.entities.readaloud.RaCharacterRedirectEntity
import io.legado.app.data.entities.readaloud.RaEvidenceEntity
import io.legado.app.data.entities.readaloud.RaIdentityDecisionEntity
import io.legado.app.data.entities.readaloud.RaIdentityLinkEntity
import io.legado.app.data.entities.readaloud.RaLocalMentionEntity
import io.legado.app.data.entities.readaloud.RaLocalSpeakerEntity
import io.legado.app.data.entities.readaloud.RaRelationObsEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.entities.readaloud.RaSegmentOverrideEntity
import io.legado.app.data.entities.readaloud.RaVoiceProfileEntity
import io.legado.app.data.entities.readaloud.RaUserOverrideEntity
import io.legado.app.data.entities.readaloud.RaIdentityEventEntity
import io.legado.app.data.entities.readaloud.RaDirectionPlanEntity
import io.legado.app.data.entities.readaloud.RaDirectionLineEntity
import io.legado.app.data.dao.readaloud.RaDirectionDao
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.help.readaloud.playback.ReadAloudAudioStore
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import org.json.JSONObject

/**
 * 书籍级维护：删除章节分析 / 删除整书数据 / 人物出场重算 / 分析数据 JSON 导入导出。
 * 音频缓存与 Room 数据同一集合删除；不触碰书架中的 Book。
 */
class RaBookMaintenanceRepository(
    private val app: android.app.Application,
    private val database: AppDatabase,
    private val buildDao: RaBuildDao,
    private val characterDao: RaCharacterDao,
    private val audioCache: ReadAloudAudioCacheRepository,
    private val catalog: ReadAloudCatalogRepository,
    private val buildGateway: RaBuildGateway,
    private val planA: RaPlanARepository,
    private val directionDao: RaDirectionDao,
) {

    suspend fun deleteChapters(
        bookKey: String,
        sourceKey: String,
        bookName: String,
        chapterIndexes: Collection<Int>,
        rollback: Boolean,
    ) = withContext(Dispatchers.IO) {
        if (chapterIndexes.isEmpty()) return@withContext
        val floor = chapterIndexes.min()
        database.withTransaction {
            chapterIndexes.forEach { chapter -> planA.clearChapterInTransaction(bookKey, chapter) }
            buildGateway.deleteChapters(bookKey, sourceKey, chapterIndexes.toList(),
                rollbackFrom = floor.takeIf { rollback }, bookName = bookName)
            refreshCharacters(bookKey)
        }
        val audioTargets = if (rollback) {
            audioCache.listChapters(bookKey).filter { it >= floor }
        } else {
            chapterIndexes.toList()
        }
        val bookUrls = buildDao.identitiesOf(bookKey).map { it.bookUrl }.toSet()
        audioTargets.forEach { chapter ->
            audioCache.deleteChapter(bookKey, chapter)
            AudioPlanStore.delete(bookKey, bookUrls, setOf(chapter))
            bookUrls.forEach { url ->
                runCatching { ReadAloudAudioStore.deleteChapterMarker(url, chapter) }
            }
        }
    }

    suspend fun deleteBook(bookKey: String, bookName: String): Boolean = withContext(Dispatchers.IO) {
        // 1) 删除前冻结受管资产与全部 URL：identity 删除后仍能按快照完成清理。
        val bookUrls = runCatching { buildDao.identitiesOf(bookKey).map { it.bookUrl }.toSet() }
            .getOrDefault(emptySet())
        // 2) gateway 先递增删除代次并清库；任何文件清理之前，迟到发布资格已经撤销。
        buildGateway.deleteBook(bookKey, bookName)
        // 3) 主动取消全部音频 owner 与 S4（generation 才是最终屏障）。
        runCatching { io.legado.app.help.readaloud.fourstage.RaArchiveService.cancelInFlightGlobal() }
        io.legado.app.help.readaloud.playback.AudioSynthRegistry.cancelBook(bookKey)
        // 4) 文件清理：失败逐项记录，不静默吞；目录不存在视为已清理。
        val errors = ArrayList<String>()
        if (!audioCache.deleteBook(bookKey)) errors.add("音频缓存目录删除失败")
        bookUrls.forEach { url ->
            runCatching { ReadAloudAudioStore.deleteBookMarkers(url) }
                .onFailure { errors.add("听书下载标记删除失败：${it.localizedMessage}") }
        }
        val portraits = File(File(TtsDirProvider.baseDir(app), "data/portraits"), bookKey)
        if (portraits.exists() && !portraits.deleteRecursively()) errors.add("寸照目录删除失败")
        if (errors.isNotEmpty()) {
            io.legado.app.constant.AppLog.putAnalysis("【档案维护】$bookName 删除清理未完成（可重试）：${errors.joinToString("；")}")
        }
        errors.isEmpty()
    }

    suspend fun exportBooksJson(books: List<String>, out: OutputStream): Int = withContext(Dispatchers.IO) {
        val summaries = catalog.booksWithData()
        val selected = books.mapNotNull { name ->
            summaries.firstOrNull { it.name == name || it.bookKey == name }
        }.distinctBy { it.bookKey }
        if (selected.isEmpty()) return@withContext 0
        val packages = database.withTransaction { selected.map { exportBook(it.bookKey) } }
        out.bufferedWriter().use { writer ->
            writer.write(RaJsonCodec.encode(ExportPackageV5(books = packages)))
        }
        packages.size
    }

    suspend fun importBooksJson(input: InputStream): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        runCatching {
            // 先按上限流式读取，避免超大包整段进内存；再校验 JSON 深度/配额。
            val text = String(readLimited(input, MAX_PACKAGE_BYTES), Charsets.UTF_8)
            val trimmed = text.removePrefix("\uFEFF").trim()
            checkJsonDepth(trimmed)
            if (!trimmed.contains("\"format\"") || !trimmed.contains("ra-book-assets")) {
                return@runCatching false to "旧版导出格式不兼容当前版本，请在新版重新导出"
            }
            // schemaVersion 必须显式存在且为 5；不能靠 DTO 默认值把缺版本包当成 v5。
            val head = runCatching { JSONObject(trimmed) }.getOrElse {
                return@runCatching false to "资产包解析失败：不是有效的 schemaVersion=5 资产包"
            }
            if (head.opt("schemaVersion") !is Number || head.optInt("schemaVersion", -1) != 5) {
                return@runCatching false to "资产包缺少 schemaVersion=5，旧版导出格式不兼容当前版本"
            }
            if (head.optString("format") != "ra-book-assets") {
                return@runCatching false to "旧版导出格式不兼容当前版本，请在新版重新导出"
            }
            val packageData = runCatching { RaJsonCodec.decode<ExportPackageV5>(trimmed) }.getOrElse {
                return@runCatching false to "资产包解析失败：不是有效的 schemaVersion=5 资产包"
            }
            if (packageData.format != "ra-book-assets" || packageData.schemaVersion != 5) {
                return@runCatching false to "旧版导出格式不兼容当前版本，请在新版重新导出"
            }
            if (packageData.books.isEmpty()) {
                return@runCatching false to "资产包不含任何书籍数据"
            }
            require(packageData.books.size <= MAX_IMPORT_BOOKS) {
                "资产包书籍数量超限（上限 $MAX_IMPORT_BOOKS 本）"
            }
            require(packageData.books.sumOf { it.portraits.size } <= MAX_IMPORT_PORTRAITS) {
                "资产包寸照数量超限（上限 $MAX_IMPORT_PORTRAITS 张）"
            }
            // 先在临时区完成全部头像解码、魔数/大小/摘要校验；任何错误零落盘零写库。
            val stagedPortraits = LinkedHashMap<String, List<Pair<File, File>>>()
            val tempRoot = File(app.cacheDir, "ra_import_${System.nanoTime()}")
            try {
                for (book in packageData.books) {
                    require(SAFE_SEGMENT.matches(book.bookKey)) { "非法书籍标识：${book.bookKey}" }
                    if (book.portraits.isNotEmpty()) {
                        val bookTemp = File(tempRoot, book.bookKey).apply { mkdirs() }
                        val targetDir = portraitsDir(book.bookKey)
                        val pairs = ArrayList<Pair<File, File>>()
                        for (portrait in book.portraits) {
                            require(SAFE_SEGMENT.matches(portrait.characterId)) {
                                "非法寸照角色 ID：${portrait.characterId}"
                            }
                            require(portrait.base64.length <= MAX_PORTRAIT_B64_CHARS) {
                                "寸照 Base64 超限：${portrait.characterId}"
                            }
                            val bytes = java.util.Base64.getDecoder().decode(portrait.base64)
                            require(bytes.isNotEmpty() && bytes.size <= MAX_PORTRAIT_BYTES) {
                                "寸照体积超限（上限 2 MiB）：${portrait.characterId}"
                            }
                            require(isSupportedImageMagic(bytes)) {
                                "寸照不是有效的 PNG/JPEG/WebP 图片：${portrait.characterId}"
                            }
                            val digest = sha256Hex(bytes)
                            require(portrait.sha256.equals(digest, ignoreCase = true)) {
                                "寸照摘要校验不通过：${portrait.characterId}"
                            }
                            val tmp = File(bookTemp, "${portrait.characterId}.webp")
                            tmp.writeBytes(bytes)
                            pairs.add(tmp to File(targetDir, "${portrait.characterId}.webp"))
                        }
                        stagedPortraits[book.bookKey] = pairs
                    }
                }
                var imported = 0
                database.withTransaction {
                    validatePackage(packageData)
                    packageData.books.forEach { validateBook(it) }
                    packageData.books.forEach { book ->
                        val portraitTargets = stagedPortraits[book.bookKey].orEmpty()
                            .associate { (_, dst) -> dst.nameWithoutExtension to dst.absolutePath }
                        importBook(book, portraitTargets)
                        imported++
                    }
                }
                // Room 事务提交成功后再原子落位头像文件；单张失败不中断其余，明确可重试。
                val portraitFailures = ArrayList<String>()
                stagedPortraits.values.flatten().forEach { (tmp, dst) ->
                    runCatching {
                        dst.parentFile?.mkdirs()
                        val swap = File(dst.parentFile, "${dst.name}.tmp")
                        tmp.copyTo(swap, overwrite = true)
                        if (!swap.renameTo(dst)) swap.copyTo(dst, overwrite = true)
                        swap.delete()
                    }.onFailure { portraitFailures.add("${dst.name}：${it.localizedMessage}") }
                }
                if (portraitFailures.isNotEmpty()) {
                    false to "分析数据已导入，但 ${portraitFailures.size} 张寸照写入失败，可重新导入修复：${
                        portraitFailures.take(3).joinToString("；")
                    }"
                } else true to "已导入 $imported 本书的分析数据"
            } finally {
                runCatching { tempRoot.deleteRecursively() }
            }
        }.getOrElse {
            if (it is CancellationException) throw it
            false to "导入失败：${it.localizedMessage ?: it.javaClass.simpleName}"
        }
    }

    private fun portraitsDir(bookKey: String): File {
        require(SAFE_SEGMENT.matches(bookKey)) { "非法 bookKey：$bookKey" }
        return File(File(TtsDirProvider.baseDir(app), "data/portraits"), bookKey)
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(limit, 64 * 1024))
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= limit) { "资产包超过大小上限（${limit / (1024 * 1024)} MiB）" }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /** 轻量 JSON 结构深度限制：跳过字符串，只统计对象/数组嵌套。 */
    private fun checkJsonDepth(text: String, maxDepth: Int = MAX_JSON_DEPTH) {
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{', '[' -> {
                    depth++
                    require(depth <= maxDepth) { "资产包 JSON 嵌套过深（上限 $maxDepth 层）" }
                }
                '}', ']' -> depth--
            }
        }
    }

    private fun isSupportedImageMagic(row: ByteArray): Boolean {
        if (row.size >= 8 &&
            row[0] == 0x89.toByte() && row[1] == 0x50.toByte() &&
            row[2] == 0x4E.toByte() && row[3] == 0x47.toByte()
        ) {
            // PNG：签名 + IHDR(13) + 宽高非零 + IEND 结构，8 字节伪图不通过。
            if (row.size < 33) return false
            if (row[12] != 'I'.code.toByte() || row[13] != 'H'.code.toByte() ||
                row[14] != 'D'.code.toByte() || row[15] != 'R'.code.toByte()
            ) return false
            val width = readIntBe(row, 16)
            val height = readIntBe(row, 20)
            if (width <= 0 || height <= 0) return false
            if (width.toLong() * height > MAX_PORTRAIT_PIXELS) return false
            return indexOfAscii(row, "IEND") >= 0
        }
        if (row.size >= 4 &&
            row[0] == 0xFF.toByte() && row[1] == 0xD8.toByte() && row[2] == 0xFF.toByte()
        ) {
            // JPEG：必须能解析到 SOF 段并获得有效宽高，且像素不超上限。
            val size = jpegDimensions(row) ?: return false
            return size.first.toLong() * size.second <= MAX_PORTRAIT_PIXELS
        }
        if (row.size >= 12 &&
            row[0] == 'R'.code.toByte() && row[1] == 'I'.code.toByte() &&
            row[2] == 'F'.code.toByte() && row[3] == 'F'.code.toByte() &&
            row[8] == 'W'.code.toByte() && row[9] == 'E'.code.toByte() &&
            row[10] == 'B'.code.toByte() && row[11] == 'P'.code.toByte()
        ) {
            val size = webpDimensions(row) ?: return false
            return size.first > 0 && size.second > 0 && size.first.toLong() * size.second <= MAX_PORTRAIT_PIXELS
        }
        return false
    }

    private fun readIntBe(bytes: ByteArray, offset: Int): Int {
        if (offset + 4 > bytes.size) return -1
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
    }

    private fun readUInt16Be(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 2 > bytes.size) return -1
        return ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
    }

    private fun readIntLe16(bytes: ByteArray, offset: Int): Int {
        if (offset + 2 > bytes.size) return -1
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun indexOfAscii(bytes: ByteArray, text: String): Int {
        val target = text.toByteArray(Charsets.US_ASCII)
        outer@ for (i in 0..bytes.size - target.size) {
            for (j in target.indices) if (bytes[i + j] != target[j]) continue@outer
            return i
        }
        return -1
    }

    /** JPEG SOF0/1/2/3/5/6/7/9/10/11/13/14/15 标记中的真实宽高。 */
    private fun jpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
        var i = 2
        while (i + 9 < bytes.size) {
            if (bytes[i].toInt() and 0xFF != 0xFF) { i++; continue }
            val marker = bytes[i + 1].toInt() and 0xFF
            i += 2
            if (marker == 0xD8 || marker == 0xD9 || marker in 0xD0..0xD7 || marker == 0x01) continue
            if (marker == 0xDA) return null
            if (i + 2 > bytes.size) return null
            val length = readUInt16Be(bytes, i)
            if (length < 2 || i + length > bytes.size) return null
            if (marker in setOf(0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF)) {
                if (length < 7) return null
                val height = readUInt16Be(bytes, i + 3)
                val width = readUInt16Be(bytes, i + 5)
                return if (width > 0 && height > 0) width to height else null
            }
            i += length
        }
        return null
    }

    /** WebP VP8/VP8L/VP8X 头宽高解析。 */
    private fun webpDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 30) return null
        fun le32(offset: Int): Long = (0..3).fold(0L) { n, i -> n or ((bytes[offset + i].toLong() and 255) shl (8 * i)) }
        if (le32(4) + 8 != bytes.size.toLong() || le32(16) < 5 || le32(16) + 20 > bytes.size) return null
        val chunk = String(bytes, 12, 4, Charsets.US_ASCII)
        return when (chunk) {
            "VP8X" -> {
                val width = 1 + (bytes[24].toInt() and 0xFF) +
                    ((bytes[25].toInt() and 0xFF) shl 8) + ((bytes[26].toInt() and 0xFF) shl 16)
                val height = 1 + (bytes[27].toInt() and 0xFF) +
                    ((bytes[28].toInt() and 0xFF) shl 8) + ((bytes[29].toInt() and 0xFF) shl 16)
                if (width > 0 && height > 0) width to height else null
            }
            "VP8 " -> {
                if (bytes.size < 30) return null
                val width = readIntLe16(bytes, 26) and 0x3FFF
                val height = readIntLe16(bytes, 28) and 0x3FFF
                if (width > 0 && height > 0) width to height else null
            }
            "VP8L" -> {
                if (bytes.size < 25) return null
                val bits = (bytes[21].toInt() and 0xFF) or ((bytes[22].toInt() and 0xFF) shl 8) or
                    ((bytes[23].toInt() and 0xFF) shl 16) or ((bytes[24].toInt() and 0xFF) shl 24)
                val width = (bits and 0x3FFF) + 1
                val height = ((bits ushr 14) and 0x3FFF) + 1
                width to height
            }
            else -> null
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private suspend fun exportBook(bookKey: String): ExportBookV5 {
        val characters = characterDao.allCharacters(bookKey)
        val redirects = characterDao.redirectsOfBook(bookKey)
        val plans = directionDao.plansOfBook(bookKey).filter { it.module == "LINE_PERFORMANCE" && it.status == "READY" }
        val planIds = plans.mapTo(HashSet()) { it.id }
        val portraits = characters.mapNotNull { ch ->
            val path = ch.portraitPath.trim()
            if (path.isEmpty()) return@mapNotNull null
            val file = File(path)
            if (!file.isFile || file.length() <= 0L || file.length() > MAX_PORTRAIT_BYTES) return@mapNotNull null
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@mapNotNull null
            if (!isSupportedImageMagic(bytes)) return@mapNotNull null
            ExportPortraitV5(
                characterId = ch.id,
                sha256 = sha256Hex(bytes),
                base64 = java.util.Base64.getEncoder().encodeToString(bytes),
            )
        }
        return ExportBookV5(
            bookKey = bookKey,
            identities = buildDao.identitiesOf(bookKey),
            builds = buildDao.allBuildsOf(bookKey),
            analyses = buildDao.allAnalysesOf(bookKey),
            segments = buildDao.allSegmentsOf(bookKey),
            localSpeakers = buildDao.localSpeakersOfBook(bookKey),
            localMentions = buildDao.localMentionsOfBook(bookKey),
            evidence = buildDao.evidenceOfBook(bookKey),
            characters = characters.map { it.copy(portraitPath = "") },
            aliases = characterDao.aliasesOfBook(bookKey),
            attributes = characterDao.attributesOfBook(bookKey),
            relations = characterDao.relationsOfBook(bookKey),
            links = characterDao.linksOfBook(bookKey),
            decisions = characterDao.decisionsOfBook(bookKey),
            redirects = redirects,
            voiceProfiles = characterDao.voiceProfilesOfBook(bookKey),
            overrides = buildDao.overridesOfBook(bookKey),
            userOverrides = database.raPlanADao.overridesOfBook(bookKey),
            identityEvents = database.raPlanADao.events(bookKey, Int.MAX_VALUE),
            directionPlans = plans,
            directionLines = directionDao.linesOfBook(bookKey).filter { it.planId in planIds },
            slices = database.raArchiveDao.slicesOfBook(bookKey),
            archiveEntries = database.raArchiveDao.entriesOfBook(bookKey),
            archiveTasks = database.raArchiveDao.tasksOfBook(bookKey),
            archiveCorrectionTasks = database.raArchiveDao.correctionTasksOfBook(bookKey),
            archiveProposals = database.raArchiveDao.proposalsOfBook(bookKey),
            splitRisks = database.raArchiveDao.risksOfBook(bookKey),
            portraits = portraits,
        )
    }

    private suspend fun importBook(book: ExportBookV5, portraitPaths: Map<String, String>) {
        book.identities.forEach { buildDao.upsertIdentity(it) }
        book.builds.forEach { buildDao.upsertBuild(it) }
        book.analyses.forEach { buildDao.upsertAnalysis(it) }
        if (book.slices.isNotEmpty()) database.raArchiveDao.upsertSlices(book.slices)
        if (book.segments.isNotEmpty()) buildDao.upsertSegments(book.segments)
        if (book.localSpeakers.isNotEmpty()) buildDao.upsertLocalSpeakers(book.localSpeakers)
        if (book.localMentions.isNotEmpty()) buildDao.upsertLocalMentions(book.localMentions)
        if (book.evidence.isNotEmpty()) buildDao.upsertEvidence(book.evidence)
        book.characters.forEach { ch ->
            val mappedPath = portraitPaths[ch.id] ?: ""
            characterDao.upsertCharacter(ch.copy(portraitPath = mappedPath))
        }
        if (book.aliases.isNotEmpty()) characterDao.upsertAliases(book.aliases)
        book.attributes.forEach { characterDao.insertAttribute(it) }
        book.relations.forEach { characterDao.insertRelation(it) }
        book.links.forEach { characterDao.upsertLink(it) }
        book.decisions.forEach { characterDao.insertDecision(it) }
        book.redirects.forEach { characterDao.upsertRedirect(it) }
        book.voiceProfiles.forEach { characterDao.upsertVoiceProfile(it) }
        book.overrides.forEach { buildDao.upsertOverride(it) }
        book.userOverrides.forEach { database.raPlanADao.upsertOverride(it) }
        book.identityEvents.forEach { database.raPlanADao.upsertEvent(it) }
        book.directionPlans.forEach { plan ->
            val lines = book.directionLines.filter { it.planId == plan.id }
            directionDao.savePlan(plan, lines, emptyList(), emptyList())
        }
        book.archiveEntries.forEach { database.raArchiveDao.upsertEntry(it) }
        book.archiveTasks.forEach { database.raArchiveDao.upsertTask(it) }
        book.archiveCorrectionTasks.forEach { database.raArchiveDao.upsertCorrectionTask(it) }
        book.archiveProposals.forEach { database.raArchiveDao.upsertProposal(it) }
        book.splitRisks.forEach { database.raArchiveDao.upsertRisk(it) }
    }

    /** 同包全局主键先对账；不允许后一本 REPLACE 前一本，任何错误首次写库前拒收。 */
    private fun validatePackage(data: ExportPackageV5) {
        require(data.books.map { it.bookKey }.distinct().size == data.books.size) { "资产包含重复 bookKey" }
        val owners = HashMap<Pair<String, String>, String>()
        fun register(book: String, table: String, keys: List<String>) {
            require(keys.distinct().size == keys.size && keys.none(String::isBlank)) { "$table 存在重复或空主键" }
            keys.forEach { key ->
                val previous = owners.put(table to key, book)
                require(previous == null || previous == book) { "$table 主键跨书冲突：$key" }
            }
        }
        data.books.forEach { b ->
            val book = b.bookKey
            register(book, "identities", b.identities.map { it.bookUrl })
            register(book, "characters", b.characters.map { it.id })
            register(book, "analyses", b.analyses.map { it.id })
            register(book, "segments", b.segments.map { it.id })
            register(book, "localSpeakers", b.localSpeakers.map { it.id })
            register(book, "localMentions", b.localMentions.map { it.id })
            register(book, "evidence", b.evidence.map { it.id })
            register(book, "attributes", b.attributes.map { it.id })
            register(book, "relations", b.relations.map { it.id })
            register(book, "links", b.links.map { it.id })
            register(book, "decisions", b.decisions.map { it.id })
            register(book, "voiceProfiles", b.voiceProfiles.map { it.id })
            register(book, "directionPlans", b.directionPlans.map { it.id })
            register(book, "archiveEntries", b.archiveEntries.map { it.id })
            register(book, "archiveProposals", b.archiveProposals.map { it.id })
            register(book, "archiveCorrectionTasks", b.archiveCorrectionTasks.map { "$book|${it.characterId}" })
            register(book, "userOverrides", b.userOverrides.map { it.id })
            register(book, "identityEvents", b.identityEvents.map { it.id })
            register(book, "splitRisks", b.splitRisks.map { it.id })
            register(book, "redirects", b.redirects.map { it.fromCharacterId })
            register(book, "slices", b.slices.map { "${it.analysisId}|${it.sliceNo}" })
            register(book, "directionLines", b.directionLines.map { "${it.planId}|${it.segmentId}" })
            register(book, "builds", b.builds.map { "$book|${it.sourceKey}|${it.chapterIndex}" })
            register(book, "aliases", b.aliases.map { "$book|${it.characterId}|${it.normalized}" })
            register(book, "overrides", b.overrides.map { "$book|${it.chapterIndex}|${it.paragraphIndex}|${it.textHash}" })
            register(book, "archiveTasks", b.archiveTasks.map { "$book|${it.characterId}" })
        }
    }

    /** Complete validation precedes the first write, on the same Room transaction as the import. */
    private suspend fun validateBook(data: ExportBookV5) {
        val book = data.bookKey
        require(book.isNotBlank()) { "缺书籍标识" }
        fun checkRow(valid: Boolean, table: String) = require(valid) { "书籍 $book：$table 存在跨书、重复或悬垂引用" }
        fun <T> index(rows: List<T>, table: String, key: (T) -> String): Map<String, T> =
            rows.associateBy(key).also { checkRow(it.size == rows.size && "" !in it, table) }
        val analyses = index(data.analyses, "分析", RaChapterAnalysisEntity::id)
        val characters = index(data.characters, "人物", RaCharacterEntity::id)
        val speakers = index(data.localSpeakers, "发话人", RaLocalSpeakerEntity::id)
        val mentions = index(data.localMentions, "仅提及", RaLocalMentionEntity::id)
        val segments = index(data.segments, "台词", RaSegmentEntity::id)
        val evidence = index(data.evidence, "证物", RaEvidenceEntity::id)
        val decisions = index(data.decisions, "裁决", RaIdentityDecisionEntity::id)
        val slices = data.slices.associateBy { it.analysisId to it.sliceNo }
        checkRow(slices.size == data.slices.size && data.slices.all { it.bookKey == book && it.analysisId in analyses }, "切片")
        checkRow(data.archiveEntries.all { it.bookKey == book && it.characterId in characters } &&
            data.archiveTasks.all { it.bookKey == book && it.characterId in characters } &&
            data.splitRisks.all { it.bookKey == book && it.characterId in characters &&
                (it.candidateCharacterId == null || it.candidateCharacterId in characters) }, "档案归档")
        val events = index(data.identityEvents, "档案事件", RaIdentityEventEntity::id)
        val plans = index(data.directionPlans, "演绎计划", RaDirectionPlanEntity::id)
        fun actor(id: String?) = id == null || id in characters
        fun local(id: String, analysis: String? = null): Boolean =
            (speakers[id]?.analysisId ?: mentions[id]?.analysisId)?.let { analysis == null || analysis == it } == true
        fun proofs(ids: String) = jsonArrayToList(ids).all { it in evidence }
        for (row in data.archiveCorrectionTasks) checkRow(row.bookKey == book && row.characterId in characters &&
            jsonArrayToList(row.peerIdsJson).all { it in characters && it != row.characterId }, "跨章订正任务")
        for (row in data.archiveProposals) checkRow(row.bookKey == book && row.characterId in characters &&
            actor(row.peerCharacterId) && row.peerCharacterId != row.characterId && proofs(row.evidenceIdsJson) &&
            database.raArchiveDao.proposal(row.id)?.bookKey?.let { it == book } != false, "跨章订正提案")
        val redirects = index(data.redirects, "重定向", RaCharacterRedirectEntity::fromCharacterId)
        for (row in data.identities) checkRow(row.bookKey == book &&
            buildDao.getIdentity(row.bookUrl)?.bookKey?.let { it == book } != false, "书源")
        for (row in data.builds) checkRow(row.bookKey == book && (row.analysisId == null ||
            analyses[row.analysisId]?.let { it.chapterIndex == row.chapterIndex && it.sourceKey == row.sourceKey } == true), "发布指针")
        for (row in data.analyses) checkRow(row.bookKey == book &&
            buildDao.getAnalysisById(row.id)?.bookKey?.let { it == book } != false, "分析")
        for (row in data.segments) checkRow(buildDao.segment(row.id)?.bookKey?.let { it == book } != false, "台词主键")
        for (row in data.evidence) checkRow(buildDao.evidenceRow(row.id)?.bookKey?.let { it == book } != false, "证物主键")
        for (row in data.localSpeakers) checkRow(buildDao.localSpeaker(row.id)?.analysisId?.let { aid ->
            buildDao.getAnalysisById(aid)?.bookKey == book
        } != false, "发话人主键")
        for (row in data.localMentions) checkRow(buildDao.localMention(row.id)?.analysisId?.let { aid ->
            buildDao.getAnalysisById(aid)?.bookKey == book
        } != false, "仅提及主键")
        for (row in data.attributes) checkRow(characterDao.attribute(row.id)?.bookKey?.let { it == book } != false, "属性主键")
        for (row in data.relations) checkRow(characterDao.relation(row.id)?.bookKey?.let { it == book } != false, "关系主键")
        for (row in data.links) checkRow(characterDao.link(row.id)?.bookKey?.let { it == book } != false, "身份边主键")
        for (row in data.decisions) checkRow(characterDao.decision(row.id)?.bookKey?.let { it == book } != false, "裁决主键")
        for (row in data.voiceProfiles) checkRow(characterDao.voiceProfile(row.id)?.bookKey?.let { it == book } != false, "发声方案主键")
        for (row in data.directionPlans) checkRow(directionDao.planById(row.id)?.bookKey?.let { it == book } != false, "演绎计划主键")
        // 档案条目是全局主键，必须对比现库归属；同 id 的其它书数据整批拒收，绝不 REPLACE 覆盖。
        for (row in data.archiveEntries) checkRow(
            database.raArchiveDao.entry(row.id)?.bookKey?.let { it == book } != false, "档案条目主键",
        )
        for (row in data.userOverrides) checkRow(
            database.raPlanADao.overrideById(row.id)?.bookKey?.let { it == book } != false, "用户覆盖主键")
        for (row in data.identityEvents) checkRow(
            database.raPlanADao.eventById(row.id)?.bookKey?.let { it == book } != false, "档案事件主键")
        for (row in data.splitRisks) checkRow(
            database.raArchiveDao.risk(row.id)?.bookKey?.let { it == book } != false, "分裂风险主键")
        for (row in data.redirects) {
            val live = characterDao.redirect(row.fromCharacterId)
            checkRow(live == null || characterDao.character(live.fromCharacterId)?.bookKey == book, "重定向主键")
        }
        for (row in data.slices) checkRow(database.raArchiveDao.slicesOfAnalysis(row.analysisId)
            .all { it.bookKey == book }, "切片主键")
        for (row in data.characters) checkRow(row.bookKey == book && row.gender in setOf("男", "女") &&
            row.ageBand in setOf("幼年", "少年", "青年", "中年", "老年") &&
            characterDao.character(row.id)?.bookKey?.let { it == book } != false, "人物")
        for (row in data.localSpeakers) checkRow(actor(row.characterId) && row.analysisId in analyses, "发话人")
        for (row in data.localMentions) checkRow(actor(row.characterId) && row.analysisId in analyses, "仅提及")
        for (row in data.segments) checkRow(row.bookKey == book && actor(row.characterId) &&
            analyses[row.analysisId]?.chapterIndex == row.chapterIndex &&
            (row.localSpeakerId == null || speakers[row.localSpeakerId]?.analysisId == row.analysisId), "台词")
        for (row in data.evidence) checkRow(row.bookKey == book && row.analysisId in analyses &&
            (row.subjectLocalId.isEmpty() || local(row.subjectLocalId, row.analysisId)) &&
            (row.objectLocalId.isEmpty() || local(row.objectLocalId, row.analysisId)), "证物")
        for (row in data.aliases) checkRow(row.bookKey == book && row.characterId in characters, "别名")
        for (row in data.attributes) checkRow(row.bookKey == book && row.characterId in characters &&
            (row.evidenceId.isEmpty() || row.evidenceId in evidence), "属性")
        for (row in data.relations) checkRow(row.bookKey == book && row.characterId in characters &&
            actor(row.targetCharacterId) && (row.evidenceId.isEmpty() || row.evidenceId in evidence), "关系")
        for (row in data.links) checkRow(row.bookKey == book && row.aCharacterId in characters &&
            row.bCharacterId in characters && row.aCharacterId != row.bCharacterId && proofs(row.evidenceIds) &&
            (row.decisionId.isEmpty() || row.decisionId in decisions), "身份边")
        for (row in data.decisions) checkRow(row.bookKey == book && local(row.localSpeakerId) && actor(row.chosenCharacterId) &&
            jsonArrayToList(row.candidateIds).all { it in characters } && proofs(row.evidenceIds), "裁决")
        for (row in data.redirects) {
            checkRow(row.fromCharacterId in characters && row.toCharacterId in characters, "重定向")
            val visited = hashSetOf(row.fromCharacterId)
            var next: String? = row.toCharacterId
            while (next != null) {
                checkRow(visited.add(next), "重定向环")
                next = redirects[next]?.toCharacterId
            }
        }
        for (row in data.voiceProfiles) checkRow(row.bookKey == book && row.characterId in characters, "发声方案")
        for (row in data.overrides) checkRow(row.bookKey == book && actor(row.characterId) &&
            (row.voiceProfileId == null || data.voiceProfiles.any {
                it.id == row.voiceProfileId && (row.characterId == null || it.characterId == row.characterId)
            }), "逐句覆盖")
        for (row in data.userOverrides) checkRow(row.bookKey == book && row.subjectKey in characters, "用户覆盖")
        for (row in data.identityEvents) checkRow(row.bookKey == book &&
            (row.sourceId.isBlank() || row.sourceId in characters) &&
            (row.targetId.isBlank() || row.targetId in characters) &&
            (row.revertedBy.isEmpty() || row.revertedBy in events) && jsonArrayToList(row.dependencyIds).all { it in events }, "档案事件")
        for (row in data.directionPlans) checkRow(row.bookKey == book && row.module == "LINE_PERFORMANCE" &&
            analyses[row.analysisId]?.chapterIndex == row.chapterIndex, "演绎计划")
        for (row in data.directionLines) checkRow(plans[row.planId]?.analysisId?.let { it == segments[row.segmentId]?.analysisId } == true,
            "演绎行")
        val incoming = data.userOverrides.associateBy { it.subjectKey to it.fieldKey }
        checkRow(incoming.size == data.userOverrides.size, "用户覆盖")
        for (portrait in data.portraits) {
            checkRow(portrait.characterId in characters, "寸照")
        }
        for (row in data.identityEvents) {
            if (row.op == "MERGE" && row.beforeJson.isNotBlank()) {
                val snapshot = runCatching { RaJsonCodec.decode<MergeSnapshot>(row.beforeJson) }
                    .getOrElse { throw IllegalArgumentException("书籍 $book：合并快照损坏（${row.id}）") }
                checkRow(snapshot.format == "ra-merge-snapshot" && snapshot.version == 1, "合并快照版本")
                suspend fun ownsActor(id: String?) = id == null ||
                    characters[id]?.bookKey == book || characterDao.character(id)?.bookKey == book
                suspend fun ownsAnalysis(id: String) = analyses[id]?.bookKey == book ||
                    buildDao.getAnalysisById(id)?.bookKey == book
                for (v in snapshot.aliases + snapshot.toAliases) checkRow(v.bookKey == book && ownsActor(v.characterId), "快照别名")
                for (v in snapshot.attributes) checkRow(v.bookKey == book && ownsActor(v.characterId) &&
                    (v.evidenceId.isBlank() || evidence[v.evidenceId]?.bookKey == book || buildDao.evidenceRow(v.evidenceId)?.bookKey == book), "快照属性")
                for (v in snapshot.relations) checkRow(v.bookKey == book && ownsActor(v.characterId) && ownsActor(v.targetCharacterId), "快照关系")
                for (v in snapshot.voiceProfiles + snapshot.toVoiceProfiles) checkRow(v.bookKey == book && ownsActor(v.characterId), "快照声线")
                for (v in snapshot.overrides) checkRow(v.bookKey == book && ownsActor(v.characterId) &&
                    (v.voiceProfileId == null || data.voiceProfiles.any { it.id == v.voiceProfileId && (v.characterId == null || it.characterId == v.characterId) } ||
                        characterDao.voiceProfile(v.voiceProfileId)?.let { it.bookKey == book && (v.characterId == null || it.characterId == v.characterId) } == true), "快照逐句覆盖")
                for (v in snapshot.localSpeakers) checkRow(ownsAnalysis(v.analysisId) && ownsActor(v.characterId) &&
                    buildDao.localSpeaker(v.id)?.let { ownsAnalysis(it.analysisId) } != false, "快照发话人")
                for (v in snapshot.localMentions) checkRow(ownsAnalysis(v.analysisId) && ownsActor(v.characterId) &&
                    buildDao.localMention(v.id)?.let { ownsAnalysis(it.analysisId) } != false, "快照仅提及")
                for (v in snapshot.segments) checkRow(segments[v.id]?.bookKey == book || buildDao.segment(v.id)?.bookKey == book, "快照台词")
            }
        }
        for (row in data.identityEvents.filter { it.op == "PROPOSAL_APPLY" }) {
            val snap = runCatching { RaJsonCodec.decode<io.legado.app.help.readaloud.fourstage.ProposalApplySnapshot>(row.beforeJson) }
                .getOrElse { throw IllegalArgumentException("书籍 $book：订正快照损坏") }
            checkRow(snap.isOwnedByBook(database, book, characters.keys, analyses.keys), "订正快照完整归属")
            checkRow(snap.format == "ra-proposal-snapshot" && snap.version == 1 &&
                data.archiveProposals.any { it.id == snap.proposalId && it.characterId in characters } &&
                snap.targetCharacterId in characters && actor(snap.peerCharacterId), "订正快照版本与归属")
            for (v in snap.characters) checkRow(v.bookKey == book && v.id in characters &&
                characterDao.character(v.id)?.bookKey?.let { it == book } != false, "订正快照人物")
            for (v in snap.delegatedAliases) checkRow(v.bookKey == book && v.characterId in characters, "订正拆回别名")
            for (v in snap.delegatedProfiles) checkRow(v.bookKey == book && v.characterId in characters, "订正拆回声线")
            for (v in snap.delegatedLinks) checkRow(v.bookKey == book && v.aCharacterId in characters && v.bCharacterId in characters, "订正拆回身份边")
            for (v in snap.delegatedRedirects) checkRow(v.fromCharacterId in characters && v.toCharacterId in characters, "订正拆回重定向")
            for (v in snap.delegatedEvents) checkRow(v.bookKey == book && (v.sourceId.isBlank() || v.sourceId in characters) &&
                (v.targetId.isBlank() || v.targetId in characters), "订正拆回事件")
            for (v in snap.segments) checkRow(v.bookKey == book && v.analysisId in analyses && actor(v.characterId) &&
                buildDao.segment(v.id)?.bookKey?.let { it == book } != false, "订正快照台词")
            for (v in snap.attributes) checkRow(v.bookKey == book && v.characterId in characters &&
                (v.evidenceId.isBlank() || v.evidenceId in evidence) &&
                characterDao.attribute(v.id)?.bookKey?.let { it == book } != false, "订正快照观察")
            for (v in snap.relations) checkRow(v.bookKey == book && v.characterId in characters && actor(v.targetCharacterId) &&
                characterDao.relation(v.id)?.bookKey?.let { it == book } != false, "订正快照关系")
            for (v in snap.createdVoiceProfiles) checkRow(v.bookKey == book && v.characterId in characters &&
                characterDao.voiceProfile(v.id)?.bookKey?.let { it == book } != false, "订正快照声线")
            for (v in snap.localSpeakers) checkRow(v.analysisId in analyses && actor(v.characterId) &&
                buildDao.localSpeaker(v.id)?.analysisId?.let { it in analyses } != false, "订正快照发话人")
            for (v in snap.localMentions) checkRow(v.analysisId in analyses && actor(v.characterId) &&
                buildDao.localMention(v.id)?.analysisId?.let { it in analyses } != false, "订正快照提及人")
        }
        for (local in database.raPlanADao.overridesOfBook(book).filter { it.locked || it.deleted }) {
            val row = incoming[local.subjectKey to local.fieldKey]
            if (local.subjectKey !in characters && row == null) continue
            require(row != null && row.revision >= local.revision && row.value == local.value &&
                row.locked == local.locked && row.deleted == local.deleted) { "书籍 $book：本地用户锁冲突（${local.fieldKey}）" }
        }
    }

    private companion object {
        val SAFE_SEGMENT = Regex("^[A-Za-z0-9_-]+$")
        const val MAX_PORTRAIT_BYTES = 2 * 1024 * 1024
        /** Base64 字符串上限：2 MiB 原始字节的最坏编码长度 + 余量。 */
        const val MAX_PORTRAIT_B64_CHARS = 3 * 1024 * 1024
        /** 单个资产包上限：64 MiB；流式受限读取，超限直接拒收。 */
        const val MAX_PACKAGE_BYTES = 64 * 1024 * 1024
        const val MAX_IMPORT_BOOKS = 200
        const val MAX_IMPORT_PORTRAITS = 2000
        const val MAX_JSON_DEPTH = 64
        const val MAX_PORTRAIT_PIXELS = 40_000_000L
    }

    private suspend fun refreshCharacters(bookKey: String) {
        characterDao.allCharacters(bookKey).forEach { character ->
            val aggregate = buildDao.appearanceOf(character.id)
            if (aggregate.lineCount <= 0 && character.status != "MERGED" && !character.userEdited &&
                database.raPlanADao.overrides(bookKey, character.id).isEmpty() &&
                buildDao.localMentionsOfBook(bookKey).none { it.characterId == character.id }
            ) {
                characterDao.deleteRedirectsForCharacter(character.id)
                characterDao.deleteLinksForCharacter(bookKey, character.id)
                characterDao.deleteDecisionsByChosenCharacter(character.id)
                characterDao.deleteVoiceProfilesOfCharacter(character.id)
                characterDao.deleteAliasesOfCharacter(character.id)
                characterDao.deleteAttributes(character.id)
                characterDao.deleteRelations(character.id)
                characterDao.deleteCharacter(character.id)
            } else {
                val first = aggregate.firstChapter ?: character.firstChapter
                val last = aggregate.lastChapter ?: character.lastChapter
                characterDao.refreshAppearance(
                    id = character.id,
                    firstChapter = first,
                    lastChapter = last,
                    appearanceCount = aggregate.chapterCount,
                    updatedAt = System.currentTimeMillis(),
                )
            }
        }
    }
}
