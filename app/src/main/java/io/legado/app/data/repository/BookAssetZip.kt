@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package io.legado.app.data.repository

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.File
import io.legado.app.help.readaloud.playback.isUsableCacheFile
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class BookZipExportOptions(
    val includeVoiceRefs: Boolean = true,
    val includePortraits: Boolean = true,
    val includeShots: Boolean = true,
    val includeChapterAudio: Boolean = false,
)

data class ExportSizeBreakdown(
    val core: Long = 0, val voices: Long = 0, val portraits: Long = 0,
    val shots: Long = 0, val chapterAudio: Long = 0,
    val omittedVoices: List<String> = emptyList(),
) {
    val total get() = core + voices + portraits + shots + chapterAudio
}

/** 相对路径只有这五种映射，既不信任压缩包路径，也不把清单里的任意路径交给文件 API。 */
internal object BookMedia {
    private val key = Regex("[A-Za-z0-9_-]{1,160}")
    private val media = Regex("""(voices/[A-Za-z0-9_-]+\.(mp3|wav)|portraits/(legacy|visual)/[A-Za-z0-9_-]+\.(webp|png|jpg|jpeg)|shots/[A-Za-z0-9_-]+\.(webp|png|jpg|jpeg)|audio_cache/[1-9][0-9]*/(?:title|[0-9]+)_[A-Za-z0-9_-]+\.mp3)""")
    fun validBook(book: String) = key.matches(book) && !book.equals("_styles", true)
    fun path(book: String, name: String): String {
        require(validBook(book) && ".." !in name && media.matches(name) && !name.substringAfterLast('/').startsWith("part_") && "audio_lib/" !in name) { "非法媒体路径：$name" }
        return when {
            name.startsWith("voices/") -> "data/audio/$book/$name"
            name.startsWith("portraits/legacy/") -> "data/portraits/$book/${name.substringAfterLast('/')}"
            name.startsWith("portraits/visual/") -> "data/visual/$book/portraits/${name.substringAfterLast('/')}"
            name.startsWith("shots/") -> "data/visual/$book/$name"
            else -> "data/audio/$book/${name.removePrefix("audio_cache/")}"
        }
    }

    fun inspectReference(file: File) {
        require(file.length() in 1L..(64L*1024*1024)) { "参考音为空或过大" }
        val clip = io.legado.app.help.readaloud.voice.VoiceRefAudioProcessor.normalize(file.readBytes())
        require(clip.ext == file.extension) { "参考音格式与扩展名不符" }
    }

    fun collect(root: File, data: ExportBookV8, options: BookZipExportOptions): Map<String, File> = buildMap {
        val book = data.bookKey
        require(validBook(book)) { "书籍标识不合法" }
        val base = root.canonicalFile
        fun include(name: String, origin: String) {
            val relative = path(book,name)
            val file = File(base,relative)
            require(file.canonicalFile == file && (origin == relative || origin == file.path) && file.isFile && file.length()>0) {
                "缺少或无法访问已引用的媒体：$name"
            }
            if (name.startsWith("voices/") && name !in this) inspectReference(file)
            put(name,file)
        }
        if (options.includeVoiceRefs) data.cardVoices.filter { it.voiceMode == "design_local" ||
            it.voiceMode == "design_cloud" && it.localRefPath.isNotBlank() && it.refTranscript.isNotBlank() }.forEach {
            include("voices/${it.localRefPath.substringAfterLast('/')}",it.localRefPath)
        }
        if (options.includePortraits) {
            for (a in data.visualAssets) if (a.status=="READY" || a.status!="GENERATING" && a.filePath.isNotBlank())
                include("portraits/visual/${a.filePath.substringAfterLast('/')}",a.filePath)
            for (c in data.cards) if (c.portraitPath.isNotBlank()) {
                val legacy="data/portraits/$book/${c.internalId}.webp"
                if (c.portraitPath == legacy || c.portraitPath == File(base,legacy).path)
                    include("portraits/legacy/${c.internalId}.webp",c.portraitPath)
                else require(data.visualAssets.any { it.internalCardId==c.internalId && it.filePath.isNotEmpty() &&
                    c.portraitPath in listOf(it.filePath,File(base,it.filePath).path) }) { "人物寸照引用无效：${c.cardId}" }
            }
        }
        if (options.includeShots) for (s in data.storyboardShots) if (s.status=="READY" || s.status!="GENERATING" && s.imagePath.isNotBlank())
            include("shots/${s.imagePath.substringAfterLast('/')}",s.imagePath)
        if (options.includeChapterAudio) File(base,"data/audio/$book").listFiles().orEmpty().forEach { dir ->
            if (dir.isDirectory && dir==dir.canonicalFile && (dir.name.toIntOrNull() ?: 0)>0) {
                for (file in dir.listFiles().orEmpty()) {
                    val name="audio_cache/${dir.name}/${file.name}"
                    if (file.isFile && file.length()>0 && media.matches(name) && "part_" !in file.name &&
                        "audio_lib" !in file.name && file.canonicalFile==file && file.isUsableCacheFile()) include(name,file.path)
                }
            }
        }
    }

    fun portable(book: ExportBookV8, files: Map<String, File>, options: BookZipExportOptions): ExportBookV8 {
        val key = book.bookKey
        val paths = files.keys.mapTo(HashSet()) { path(key, it) }
        return book.copy(
            cards = book.cards.map { card ->
                val legacy = "data/portraits/$key/${card.internalId}.webp"
                val base = book.visualAssets.firstOrNull { it.internalCardId == card.internalId && it.kind == "portrait_base" && it.filePath in paths }
                val portrait = when {
                    legacy in paths && card.portraitPath.endsWith("/${card.internalId}.webp") -> legacy
                    base != null -> base.filePath
                    else -> ""
                }
                card.copy(portraitPath = portrait)
            },
            cardVoices = book.cardVoices.map { v ->
                val ref = v.localRefPath.takeIf { options.includeVoiceRefs && it in paths && v.refTranscript.isNotBlank() && v.voiceMode != "pool" }.orEmpty()
                val reset = v.voiceMode != "pool" && ref.isEmpty()
                v.copy(cloudVoiceId = "", localRefPath = ref, refTranscript = if (ref.isEmpty()) "" else v.refTranscript,
                    voiceEntryId = if (reset) "" else v.voiceEntryId, voiceTag = if (reset) "" else v.voiceTag,
                    designProviderId = if (reset) "" else v.designProviderId, designModelId = if (reset) "" else v.designModelId, voiceMode = if (ref.isNotEmpty()) "design_local" else "pool",
                    locked = v.locked && !reset, source = if (reset) "auto" else v.source)
            },
            visualAssets = book.visualAssets.map { a ->
                if (!options.includePortraits || a.status == "GENERATING" || (a.status == "READY" || a.filePath.isNotEmpty()) && a.filePath !in paths)
                    a.copy(filePath = "", status = "PENDING", width = 0, height = 0, modelId = "", source = "ai", failReason = "") else a
            },
            storyboardShots = book.storyboardShots.map { s ->
                if (!options.includeShots || s.status == "GENERATING" || (s.status == "READY" || s.imagePath.isNotEmpty()) && s.imagePath !in paths)
                    s.copy(imagePath = "", status = "PENDING", modelId = "", failReason = "") else s
            },
        )
    }

    fun validate(book: ExportBookV8) {
        val key = book.bookKey
        val paths = book.mediaSha256.keys.mapTo(HashSet()) { path(key, it) }
        val reachable = (book.cardVoices.map { it.localRefPath } + book.visualAssets.map { it.filePath } +
            book.cards.map { it.portraitPath } + book.storyboardShots.map { it.imagePath }).toSet()
        require(book.mediaSha256.all { (name, hash) -> hash.matches(Regex("[0-9a-f]{64}")) &&
            (name.startsWith("audio_cache/") || path(key,name) in reachable) }) { "媒体摘要错误或文件无引用" }
        fun checkPath(value: String, prefix: String, required: Boolean) {
            require((!required && value.isEmpty()) || (value.startsWith(prefix) && value in paths)) { "媒体缺失或跨书：$value" }
        }
        book.cardVoices.forEach { checkPath(it.localRefPath, "data/audio/$key/voices/", it.voiceMode == "design_local") }
        book.visualAssets.forEach { checkPath(it.filePath, "data/visual/$key/portraits/", it.status == "READY") }
        book.storyboardShots.forEach { checkPath(it.imagePath, "data/visual/$key/shots/", it.status == "READY") }
        book.cards.forEach { card ->
            if (card.portraitPath.isNotEmpty()) require(card.portraitPath in paths &&
                (card.portraitPath == "data/portraits/$key/${card.internalId}.webp" ||
                    book.visualAssets.any { it.internalCardId == card.internalId && it.filePath == card.portraitPath })) { "寸照路径异常" }
        }
    }
}

private const val MANIFEST = "manifest.json"
private const val BUFFER = 64 * 1024
internal suspend fun transferBookBytes(input: InputStream, out: OutputStream, limit:Long=Long.MAX_VALUE): String {
    var bytes=0L
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(BUFFER)
    val context = currentCoroutineContext()
    while (true) {
        context.ensureActive()
        val n = input.read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
        bytes += n
        require(bytes <= limit) { "资产超过允许大小" }
        out.write(buffer, 0, n)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal data class BookZipSnapshot(val book: ExportBookV8, val files: Map<String, File>, val omitted: List<String> = emptyList())

internal fun List<BookZipSnapshot>.estimate(): ExportSizeBreakdown {
    val counter = object : OutputStream() {
        var size = 0L
        override fun write(b: Int) { size++ }
        override fun write(b: ByteArray, off: Int, len: Int) { size += len }
    }
    val books = map { s -> s.book.copy(mediaBytes = s.files.mapValues { it.value.length() }, mediaSha256 = s.files.mapValues { "0".repeat(64) }) }
    RaJsonCodec.json.encodeToStream(ExportPackageV8(books = books), counter)
    fun bytes(prefix: String) = sumOf { it.files.entries.sumOf { (path, f) -> if (path.startsWith(prefix)) f.length() else 0L } }
    return ExportSizeBreakdown(counter.size, bytes("voices/"), bytes("portraits/"), bytes("shots/"), bytes("audio_cache/"), flatMap { it.omitted })
}

internal suspend fun List<BookZipSnapshot>.writeZip(out: OutputStream) {
    ZipOutputStream(out.buffered(BUFFER)).use { zip ->
        val books = map { snapshot ->
            val sizes = snapshot.files.mapValues { it.value.length() }
            val hashes = snapshot.files.mapValues { (path, file) ->
                zip.putNextEntry(ZipEntry("books/${snapshot.book.bookKey}/$path"))
                val hash = file.inputStream().use { transferBookBytes(it, zip) }
                zip.closeEntry()
                hash
            }
            if (snapshot.book.mediaSha256.isNotEmpty()) check(snapshot.book.mediaSha256 == hashes && snapshot.book.mediaBytes == sizes) { "打包时媒体内容变化" }
            snapshot.book.copy(mediaBytes = sizes, mediaSha256 = hashes).also(BookMedia::validate)
        }
        zip.putNextEntry(ZipEntry(MANIFEST))
        RaJsonCodec.json.encodeToStream(ExportPackageV8(books = books), zip)
        zip.closeEntry()
    }
}

/** 校验中央目录 + 逐项 CRC + 清单摘要；临时文件与目标目录可能不在同一文件系统。 */
internal class BookZipImport(private val root: File, cache: File) : AutoCloseable {
    private val id = UUID.randomUUID().toString()
    private val stage = File(cache, "ra_import_staging_$id")
    private val prepared = File(root, "data/.ra_import_$id")
    private val changes = mutableListOf<Pair<File, File?>>()
    private var keepBackup = false

    suspend fun prepare(archive: File): List<ExportBookV8> {
        check(stage.mkdirs()) { "无法创建临时目录" }
        require(archive.inputStream().use { it.read() == 80 && it.read() == 75 }) { "不支持此资产版本，未导入" }
        val index = ZipFile(archive).use { zip ->
            require(zip.size() in 1..250000) { "资产条目数量异常" }
            val entries = zip.entries().asSequence().associate { it.name to it.crc }
            require(entries.size == zip.size() && MANIFEST in entries) { "清单缺失或压缩包条目重复" }
            entries
        }
        val hashes = mutableMapOf<String, String>()
        var budget=32L shl 30
        val seen = mutableSetOf<String>()
        ZipInputStream(archive.inputStream().buffered(BUFFER)).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                val name = e.name
                require(!name.startsWith('/') && ".." !in name && '\\' !in name && name in index && seen.add(name.lowercase())) {
                    "路径非法或重复：$name"
                }
                val file = if (name == MANIFEST) File(stage, name) else {
                    val parts = name.split('/', limit = 3)
                    require(parts.size == 3 && parts[0] == "books") { "不支持的条目：$name" }
                    BookMedia.path(parts[1], parts[2])
                    File(stage, name)
                }
                file.parentFile?.mkdirs()
                val limit = if (name == MANIFEST) 256L shl 20 else 512L shl 20
                val hash = file.outputStream().buffered(BUFFER).use { transferBookBytes(zip, it, minOf(limit,budget)) }
                budget -= file.length()
                zip.closeEntry()
                require(e.crc == index[name] && file.length() > 0) { "条目损坏或为空：$name" }
                if (name != MANIFEST) hashes[name] = hash
            }
        }
        check(seen.size == index.size) { "压缩包不完整" }
        val manifest = File(stage, MANIFEST)
        checkManifest(manifest)
        val pkg = manifest.inputStream().use { RaJsonCodec.json.decodeFromStream<ExportPackageV8>(it) }
        require(pkg.schemaVersion == 8 && pkg.format == "ra-book-assets-zip") { "不支持此资产版本，未导入" }
        require(pkg.ledger.size == pkg.books.size) { "缺少书籍账本" }
        pkg.books.zip(pkg.ledger).forEach { (b, expected) -> expected.requireMatches(b.ledger()) }
        require(pkg.books.isNotEmpty() && pkg.books.distinctBy { it.bookKey.lowercase() }.size == pkg.books.size) { "书籍为空或书键重复" }
        pkg.books.forEach { book ->
            book.validateForImport()?.let { error("${book.bookKey} 校验失败：$it") }
            BookMedia.validate(book)
            require(book.mediaBytes.keys == book.mediaSha256.keys) { "媒体长度清单缺失" }
            book.mediaSha256.forEach { (name, hash) ->
                require(File(stage,"books/${book.bookKey}/$name").length() == book.mediaBytes[name]) { "媒体长度变化" }
                if (name.startsWith("voices/")) BookMedia.inspectReference(File(stage,"books/${book.bookKey}/$name"))
                if (name.startsWith("audio_cache/")) require(File(stage,"books/${book.bookKey}/$name").isUsableCacheFile()) { "章节音频无效" }
                require(hashes.remove("books/${book.bookKey}/$name") == hash) { "文件缺失或校验和错误：$name" }
            }
        }
        require(hashes.isEmpty()) { "存在未登记的媒体文件：${hashes.keys.first()}" }
        return pkg.books.sortedBy { it.bookKey }
    }

    suspend fun prepareForCommit(book: ExportBookV8): ExportBookV8 {
        check(prepared.exists() || prepared.mkdirs()) { "无法创建导入切换目录" }
        val key = book.bookKey
        book.mediaSha256.forEach { (name, hash) ->
            val dest = File(prepared, BookMedia.path(key, name))
            dest.parentFile?.mkdirs()
            val written = File(stage, "books/$key/$name").inputStream().use { src -> dest.outputStream().use { transferBookBytes(src, it) } }
            check(written == hash) { "媒体暂存校验失败：$name" }
        }
        book.identities.firstOrNull()?.let { row ->
            val audio = File(prepared, "data/audio/$key")
            if (audio.isDirectory) File(audio, ".book_meta.json").writeText(RaJsonCodec.encode(AudioBookMeta(key, row.bookUrl, row.bookName, row.author)))
        }
        return book.copy(cards = book.cards.map { c ->
            if (c.portraitPath.isEmpty()) c else c.copy(portraitPath = File(root, c.portraitPath).absolutePath)
        })
    }

    /** 只在 Room 事务尾部做同卷 rename。事务提交失败时仍持有旧目录。 */
    fun swap(key: String) {
        for (dir in listOf("audio", "visual", "portraits")) {
            val rel = "data/$dir/$key"
            val live = File(root, rel)
            val next = File(prepared, rel)
            require(live.canonicalFile == File(root.canonicalFile, rel)) { "目标目录异常：$rel" }
            val backup = if (live.exists()) File(prepared, "backup/$dir/$key").also {
                it.parentFile?.mkdirs()
                check(live.isDirectory && live.renameTo(it)) { "无法备份原目录：$rel" }
            } else null
            changes.add(live to backup)
            if (next.exists()) {
                live.parentFile?.mkdirs()
                check(next.renameTo(live)) { "无法切换媒体目录：$rel" }
            }
        }
    }
    fun rollback() {
        changes.asReversed().forEachIndexed { i, (live, backup) ->
            if (live.exists() && !live.renameTo(File(prepared, "rejected_$i"))) keepBackup = true
            if (backup != null && !backup.renameTo(live)) keepBackup = true
        }
        check(!keepBackup) { "还原原目录失败，请保留备份：$prepared" }
    }
    override fun close() {
        stage.deleteRecursively()
        if (!keepBackup) prepared.deleteRecursively()
    }
}

/** Check at token level: parsing into a map first would silently discard repeated keys. */
private fun checkManifest(file: File) {
    android.util.JsonReader(file.bufferedReader()).use { reader ->
        fun value(depth: Int) {
            require(depth < 100) { "清单嵌套过深" }
            when (reader.peek()) {
                android.util.JsonToken.BEGIN_OBJECT -> {
                    val keys = hashSetOf<String>()
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val key = reader.nextName()
                        require(keys.add(key)) { "清单出现重复键" }
                        if (depth == 0 && key == "schemaVersion") {
                            require(reader.peek() == android.util.JsonToken.NUMBER && reader.nextInt() == 8) { "不支持此资产版本，未导入" }
                        } else value(depth + 1)
                    }
                    reader.endObject()
                }
                android.util.JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext()) value(depth + 1)
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
        }
        value(0)
        require(reader.peek() == android.util.JsonToken.END_DOCUMENT) { "清单尾部非法" }
    }
}
