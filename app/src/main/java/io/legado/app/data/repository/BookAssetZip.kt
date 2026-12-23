@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package io.legado.app.data.repository

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.File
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
) {
    val total get() = core + voices + portraits + shots + chapterAudio
}

/** 相对路径只有这五种映射，既不信任压缩包路径，也不把清单里的任意路径交给文件 API。 */
internal object BookMedia {
    private val key = Regex("[A-Za-z0-9_-]{1,160}")
    private val media = Regex("""(voices/[A-Za-z0-9_-]+\.mp3|portraits/(legacy|visual)/[A-Za-z0-9_-]+\.(webp|png|jpg|jpeg)|shots/[A-Za-z0-9_-]+\.(webp|png|jpg|jpeg)|audio_cache/[1-9][0-9]*/(?:title|[0-9]+)_[A-Za-z0-9_-]+\.mp3)""")
    fun validBook(book: String) = key.matches(book) && !book.equals("_styles", true)
    fun path(book: String, name: String): String {
        require(validBook(book) && ".." !in name && media.matches(name)) { "非法媒体路径：$name" }
        return when {
            name.startsWith("voices/") -> "data/audio/$book/$name"
            name.startsWith("portraits/legacy/") -> "data/portraits/$book/${name.substringAfterLast('/')}"
            name.startsWith("portraits/visual/") -> "data/visual/$book/portraits/${name.substringAfterLast('/')}"
            name.startsWith("shots/") -> "data/visual/$book/$name"
            else -> "data/audio/$book/${name.removePrefix("audio_cache/")}"
        }
    }

    fun collect(root: File, book: String, options: BookZipExportOptions): Map<String, File> = buildMap {
        require(validBook(book)) { "书籍标识不合法" }
        fun add(folder: String, prefix: String) {
            val dir = File(root, folder)
            require(dir.canonicalFile == File(root.canonicalFile, folder)) { "书籍目录异常：$folder" }
            dir.listFiles()?.forEach { file ->
                val name = "$prefix/${file.name}"
                if (file.isFile && file.length() > 0 && file.extension !in setOf("part", "tmp") &&
                    media.matches(name) && ".." !in name && file.canonicalFile.parentFile == dir.canonicalFile) put(name, file)
            }
        }
        if (options.includeVoiceRefs) add("data/audio/$book/voices", "voices")
        if (options.includePortraits) {
            add("data/portraits/$book", "portraits/legacy")
            add("data/visual/$book/portraits", "portraits/visual")
        }
        if (options.includeShots) add("data/visual/$book/shots", "shots")
        if (options.includeChapterAudio) File(root, "data/audio/$book").listFiles()?.forEach { dir ->
            if (dir.isDirectory && (dir.name.toIntOrNull() ?: 0) > 0) add("data/audio/$book/${dir.name}", "audio_cache/${dir.name}")
        }
    }

    fun portable(book: ExportBookV7, files: Map<String, File>, options: BookZipExportOptions): ExportBookV7 {
        val key = book.bookKey
        val paths = files.keys.mapTo(HashSet()) { path(key, it) }
        return book.copy(
            cards = book.cards.map { card ->
                val legacy = "data/portraits/$key/${card.internalId}.webp"
                val base = book.visualAssets.firstOrNull { it.internalCardId == card.internalId && it.kind == "portrait_base" && it.filePath in paths }
                val portrait = when {
                    legacy in paths && card.portraitPath.endsWith("/${card.internalId}.webp") -> legacy
                    base != null -> base.filePath
                    legacy in paths -> legacy
                    else -> ""
                }
                card.copy(portraitPath = portrait)
            },
            cardVoices = book.cardVoices.map { v ->
                val ref = v.localRefPath.takeIf { it in paths }.orEmpty()
                val reset = v.voiceMode == "design_cloud" || (v.voiceMode == "design_local" && ref.isEmpty())
                v.copy(cloudVoiceId = "", localRefPath = ref, voiceMode = if (reset) "pool" else v.voiceMode,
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

    fun validate(book: ExportBookV7) {
        val key = book.bookKey
        val paths = book.mediaSha256.keys.mapTo(HashSet()) { path(key, it) }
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
private suspend fun transfer(input: InputStream, out: OutputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(BUFFER)
    val context = currentCoroutineContext()
    while (true) {
        context.ensureActive()
        val n = input.read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
        out.write(buffer, 0, n)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal data class BookZipSnapshot(val book: ExportBookV7, val files: Map<String, File>)

internal fun List<BookZipSnapshot>.estimate(): ExportSizeBreakdown {
    val counter = object : OutputStream() {
        var size = 0L
        override fun write(b: Int) { size++ }
        override fun write(b: ByteArray, off: Int, len: Int) { size += len }
    }
    val books = map { s -> s.book.copy(mediaSha256 = s.files.mapValues { "0".repeat(64) }) }
    RaJsonCodec.json.encodeToStream(ExportPackageV7(books = books), counter)
    fun bytes(prefix: String) = sumOf { it.files.entries.sumOf { (path, f) -> if (path.startsWith(prefix)) f.length() else 0L } }
    return ExportSizeBreakdown(counter.size, bytes("voices/"), bytes("portraits/"), bytes("shots/"), bytes("audio_cache/"))
}

internal suspend fun List<BookZipSnapshot>.writeZip(out: OutputStream) {
    ZipOutputStream(out.buffered(BUFFER)).use { zip ->
        val books = map { snapshot ->
            val hashes = snapshot.files.mapValues { (path, file) ->
                zip.putNextEntry(ZipEntry("books/${snapshot.book.bookKey}/$path"))
                val hash = file.inputStream().use { transfer(it, zip) }
                zip.closeEntry()
                hash
            }
            snapshot.book.copy(mediaSha256 = hashes).also(BookMedia::validate)
        }
        zip.putNextEntry(ZipEntry(MANIFEST))
        RaJsonCodec.json.encodeToStream(ExportPackageV7(books = books), zip)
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

    suspend fun prepare(input: InputStream): List<ExportBookV7> {
        check(stage.mkdirs()) { "无法创建临时目录" }
        val archive = File(stage, "source.zip")
        archive.outputStream().use { transfer(input, it) }
        val index = ZipFile(archive).use { zip ->
            val entries = zip.entries().asSequence().associate { it.name to it.crc }
            require(entries.size == zip.size() && MANIFEST in entries) { "清单缺失或压缩包条目重复" }
            entries
        }
        val hashes = mutableMapOf<String, String>()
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
                val hash = file.outputStream().buffered(BUFFER).use { transfer(zip, it) }
                zip.closeEntry()
                require(e.crc == index[name] && file.length() > 0) { "条目损坏或为空：$name" }
                if (name != MANIFEST) hashes[name] = hash
            }
        }
        check(seen.size == index.size) { "压缩包不完整" }
        val pkg = File(stage, MANIFEST).inputStream().use { RaJsonCodec.json.decodeFromStream<ExportPackageV7>(it) }
        require(pkg.schemaVersion == 7 && pkg.format == "ra-book-assets-zip") { "仅支持 v7 书籍资产 ZIP 包" }
        require(pkg.books.isNotEmpty() && pkg.books.distinctBy { it.bookKey.lowercase() }.size == pkg.books.size) { "书籍为空或书键重复" }
        pkg.books.forEach { book ->
            book.validateForImport()?.let { error("${book.bookKey} 校验失败：$it") }
            BookMedia.validate(book)
            book.mediaSha256.forEach { (name, hash) ->
                require(hashes.remove("books/${book.bookKey}/$name") == hash) { "文件缺失或校验和错误：$name" }
            }
        }
        require(hashes.isEmpty()) { "存在未登记的媒体文件：${hashes.keys.first()}" }
        check(prepared.mkdirs()) { "无法在数据根创建切换目录" }
        return pkg.books.sortedBy { it.bookKey }.map { book ->
            val key = book.bookKey
            book.mediaSha256.forEach { (name, hash) ->
                val dest = File(prepared, BookMedia.path(key, name))
                dest.parentFile?.mkdirs()
                val written = File(stage, "books/$key/$name").inputStream().use { src -> dest.outputStream().use { transfer(src, it) } }
                check(written == hash) { "媒体暂存校验失败：$name" }
            }
            book.identities.firstOrNull()?.let { row ->
                val audio = File(prepared, "data/audio/$key")
                if (audio.isDirectory) File(audio, ".book_meta.json").writeText(RaJsonCodec.encode(AudioBookMeta(key, row.bookUrl, row.bookName, row.author)))
            }
            book.copy(cards = book.cards.map { c ->
                if (c.portraitPath.isEmpty()) c else c.copy(portraitPath = File(root, c.portraitPath).absolutePath)
            })
        }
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
