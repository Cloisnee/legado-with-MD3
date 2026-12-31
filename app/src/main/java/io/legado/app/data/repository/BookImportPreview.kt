package io.legado.app.data.repository

import java.io.File

data class BookImportPreview(val token: String, val summary: String)

internal fun ExportBookV8.actorLabel(id: String): String {
    val actor = cards.firstOrNull { it.internalId == id } ?: return "未命名角色"
    return "${actor.displayName.ifBlank { "未命名角色" }}（#${actor.cardNumber}）"
}

/** 只从本书实际目录计文件，重名跨章不去重；拒绝遍历链接。 */
internal fun bookFiles(root: File, key: String): List<File> = listOf("audio", "visual", "portraits").flatMap { kind ->
    File(root, "data/$kind/$key").walkTopDown().onEnter {
        require(it.canonicalFile == it.absoluteFile) { "资产目录异常" }; true
    }.onFail { _, e -> throw e }.filter { it.isFile }.onEach {
        require(it.canonicalFile == it.absoluteFile) { "资产文件路径异常" }
    }.toList()
}.sortedBy { it.path }

internal fun importImpact(old: ExportBookV8, next: ExportBookV8, files: Set<String>): String = buildString {
    val key = next.bookKey
    val incoming = next.mediaSha256.keys.mapTo(hashSetOf()) { BookMedia.path(key, it) }
    fun counts(title: String, unit: String, before: Set<String>, after: Set<String>) {
        appendLine("$title：将写入 ${after.size} $unit（其中覆盖 ${before.intersect(after).size} $unit），将移除 ${(before - after).size} $unit")
    }
    fun ExportBookV8.records() = buildSet {
        cards.forEach { add("卡/${it.internalId}") }; cardVersions.forEach { add("版本/${it.id}") }
        analyses.forEach { add("分析/${it.id}") }; chapterCards.forEach { add("章卡/${it.id}") }
        segments.forEach { add("剧本/${it.id}") }; directionPlans.forEach { add("规划/${it.id}") }
        slices.forEach { add("切片/${it.analysisId}/${it.sliceNo}") }
    }
    fun ExportBookV8.chapters() = (analyses.map { it.chapterIndex } + slices.map { it.chapterIndex } +
        segments.map { it.chapterIndex }).distinct().sorted().joinToString("、") { (it + 1).toString() }.ifBlank { "无" }
    val title = (next.identities + old.identities).firstOrNull { it.bookName.isNotBlank() }?.bookName ?: "未命名书籍"
    appendLine("《$title》· ${key.takeLast(10)}")
    appendLine("分析、切片与剧本：原章 ${old.chapters()} → 包内章 ${next.chapters()}")
    counts("分析及剧本记录", "项", old.records(), next.records())
    val children = (old.visualAssets + next.visualAssets).filter { it.kind in setOf("portrait_emotion", "portrait_appearance") }
        .mapTo(hashSetOf()) { it.filePath }
    fun media(name: String, unit: String, filter: (String) -> Boolean) =
        counts(name, unit, files.filterTo(hashSetOf(), filter), incoming.filterTo(hashSetOf(), filter))
    media("参考音", "个") { it.startsWith("data/audio/$key/voices/") }
    val newVoices = next.cardVoices.associateBy { it.internalCardId }
    val lost = old.cardVoices.filter { it.localRefPath.isNotBlank() && it.localRefPath in files &&
        newVoices[it.internalCardId]?.localRefPath != it.localRefPath }.map { old.actorLabel(it.internalCardId) }
    appendLine("失去原参考音 ${lost.size} 名：${lost.joinToString("、").ifBlank { "无" }}")
    media("基准头像", "张") { it.startsWith("data/portraits/$key/") || it.startsWith("data/visual/$key/portraits/") && it !in children }
    media("情绪与演进子图", "张") { it in children }
    media("分镜图", "张") { it.startsWith("data/visual/$key/shots/") }
    media("章节音频", "条") { it.startsWith("data/audio/$key/") && it.substringBeforeLast('/').substringAfterLast('/').toIntOrNull() != null }
    val cloud = old.cardVoices.filter { it.cloudVoiceId.isNotBlank() }
    appendLine("云端绑定失效 ${cloud.size} 项：${cloud.joinToString("、") { old.actorLabel(it.internalCardId) }.ifBlank { "无" }}")
    append("未随包携带本地参考音的云端声线无法还原。正文缓存和书架不变。")
}
