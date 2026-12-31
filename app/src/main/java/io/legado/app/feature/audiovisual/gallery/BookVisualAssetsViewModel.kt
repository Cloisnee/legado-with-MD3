package io.legado.app.feature.audiovisual.gallery

import io.legado.app.data.repository.BookImportPreview
import io.legado.app.data.repository.BookExportDestination
import io.legado.app.data.repository.BookZipExportOptions
import io.legado.app.data.repository.ExportSizeBreakdown

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.data.repository.RaBookMaintenanceRepository
import io.legado.app.data.repository.RaVisualRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.domain.model.readaloud.v4.RaBookSummary
import io.legado.app.help.readaloud.visual.ImageSynthScheduler
import kotlinx.collections.immutable.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

@Stable
internal data class BookAlbum(val key: String, val name: String, val portraits: ImmutableList<String>, val shots: ImmutableList<String>, val impact: io.legado.app.data.repository.ImageImpact)

@Stable
internal data class AssetsUiState(
    val books: ImmutableList<RaBookSummary> = persistentListOf(),
    val albums: ImmutableList<BookAlbum> = persistentListOf(),
    val estimates: ImmutableMap<String, EstimateRow> = persistentMapOf(),
    val estimated: AssetsIntent.Estimate? = null,
    val selectFolder: String? = null,
    val completed: String? = null,
    val transferError: Pair<String, String>? = null,
    val pendingImport: BookImportPreview? = null,
    val transferring: Boolean = false,
)

internal sealed interface EstimateRow {
    data object Loading : EstimateRow
    data class Known(val bytes: ExportSizeBreakdown) : EstimateRow
    data class Failed(val reason: String) : EstimateRow
}

internal sealed interface AssetsIntent {
    data class Pack(val keys: List<String>, val options: BookZipExportOptions) : AssetsIntent
    data class FolderOpened(val token: String) : AssetsIntent
    data object CancelExport : AssetsIntent
    data object Refresh : AssetsIntent
    data class Clear(val book: String, val impact: io.legado.app.data.repository.ImageImpact) : AssetsIntent
    data class Export(val keys: List<String>, val uri: Uri, val options: BookZipExportOptions) : AssetsIntent
    data class Estimate(val keys: List<String>, val options: BookZipExportOptions) : AssetsIntent
    data object DismissTransferError : AssetsIntent
    data class ConfirmImport(val token: String) : AssetsIntent
    data class CancelImport(val token: String) : AssetsIntent
    data class Import(val uri: Uri) : AssetsIntent
}

internal class BookVisualAssetsViewModel(
    private val app: Application, private val catalog: ReadAloudCatalogRepository,
    private val visual: RaVisualRepository, private val scheduler: ImageSynthScheduler,
    private val maintenance: RaBookMaintenanceRepository,
) : ViewModel() {
    private val state = MutableStateFlow(AssetsUiState())
    val uiState = state.asStateFlow()
    private val messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val effects = messages.asSharedFlow()
    private var reading: Job? = null
    private var estimating: Job? = null
    private var estimateId = 0L
    private data class Packed(val file: java.io.File, val keys: List<String>, val options: BookZipExportOptions)
    @Volatile private var prepared: Packed? = null

    init {
        viewModelScope.launch { scheduler.events.filter { it.state == "READY" }.collect { refresh() } }
    }

    fun onIntent(intent: AssetsIntent) {
        when (intent) {
            AssetsIntent.Refresh -> refresh()
            is AssetsIntent.Pack -> pack(intent.keys, intent.options)
            is AssetsIntent.FolderOpened -> state.update { if (it.selectFolder == intent.token) it.copy(selectFolder = null) else it }
            AssetsIntent.CancelExport -> { prepared?.file?.delete(); prepared = null }
            is AssetsIntent.Export -> exportBooks(intent.keys, intent.uri, intent.options)
            AssetsIntent.DismissTransferError -> state.update { it.copy(transferError = null) }
            is AssetsIntent.Estimate -> {
                estimating?.cancel()
                val ticket = ++estimateId
                val rows = intent.keys.distinct().associateWith<String, EstimateRow> { EstimateRow.Loading }.toMutableMap()
                state.update { it.copy(estimated = intent, estimates = rows.toImmutableMap()) }
                estimating = viewModelScope.launch {
                    for (key in rows.keys.toList()) {
                        val item = try {
                            EstimateRow.Known(maintenance.estimateExportSizeBytes(listOf(key), intent.options))
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { EstimateRow.Failed(e.localizedMessage?.take(160) ?: "预估失败") }
                        if (ticket != estimateId) return@launch
                        rows[key] = item
                        state.update { it.copy(estimates = rows.toImmutableMap()) }
                    }
                }
            }
            is AssetsIntent.Import -> if (state.value.pendingImport == null) preview(intent.uri)
            is AssetsIntent.CancelImport -> if (state.value.pendingImport?.token == intent.token) {
                state.update { it.copy(pendingImport = null) }
                maintenance.cancelImportPreview(intent.token)
            }
            is AssetsIntent.ConfirmImport -> if (!state.value.transferring && state.value.pendingImport?.token == intent.token) {
                state.update { it.copy(pendingImport = null) }
                transfer("导入书籍资产失败") {
                    val (ok, message) = maintenance.confirmImportBooksZip(intent.token)
                    check(ok) { message }
                    message
                }
            }
            is AssetsIntent.Clear -> viewModelScope.launch {
                try {
                    val p = intent.impact
                    require(p.book==intent.book && p.all)
                    messages.emit(maintenance.images.confirm(p))
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { messages.emit(e.message ?: "清理失败") }
                refresh()
            }
        }
    }

    private fun refresh() {
        reading?.cancel()
        reading = viewModelScope.launch {
            try {
                val books = catalog.booksWithData().toImmutableList()
                val albums = withContext(Dispatchers.IO) {
                    books.mapNotNull { book -> visual.album(book.bookKey)?.let {
                        BookAlbum(book.bookKey, book.name, it.portraits.toImmutableList(), it.shots.toImmutableList(),maintenance.images.preview(book.bookKey,all=true))
                    } }.toImmutableList()
                }
                state.update { it.copy(books = books, albums = albums) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { messages.emit(e.message ?: "读取书籍资产失败") }
        }
    }

    private fun transfer(title: String, work: suspend () -> String?) {
        if (state.value.transferring) return
        state.update { it.copy(transferring = true, transferError = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { work() }?.let { messages.emit(it); refresh() }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val reason = e.localizedMessage.orEmpty().lineSequence().take(3).joinToString("\n")
                    .replace(Regex("""(?:https?://|content://|/storage/|/data/)[^\s]+"""),"[路径已隐藏]")
                    .take(480).ifBlank { "请检查文件格式、权限及剩余空间" }
                state.update { it.copy(transferError = title to reason) }
            } finally { state.update { it.copy(transferring = false) } }
        }
    }

    private fun pack(bookKeys: List<String>, options: BookZipExportOptions) = transfer("预检资产包失败") {
        val current = state.value
        check(bookKeys.isNotEmpty() && current.estimated?.options == options && current.estimates.keys == bookKeys.toSet() &&
            current.estimates.values.all { it is EstimateRow.Known }) { "计算未完成或有失败书籍，请检查后重试" }
        check(prepared == null) { "上次导出尚未结束" }
        val zip = java.io.File.createTempFile("book-assets-", ".zip", app.cacheDir)
        try {
            val count = zip.outputStream().use { maintenance.exportBooksZip(bookKeys,it,options) }
            currentCoroutineContext().ensureActive()
            check(count == bookKeys.size && zip.length() > 0L) { "预检不完整，未写入" }
            prepared = Packed(zip,bookKeys.toList(),options)
            if (!viewModelScope.isActive) throw CancellationException()
            state.update { it.copy(selectFolder = zip.name) }
        } catch (e: Throwable) { prepared = null; zip.delete(); throw e }
        null
    }

    private fun exportBooks(bookKeys: List<String>, uri: Uri, options: BookZipExportOptions) = transfer("导出书籍资产失败") {
        val ready = requireNotNull(prepared) { "预检结果已失效，请重新打包" }
        prepared = null
        val zip = ready.file
        try {
            check(ready.keys == bookKeys && ready.options == options) { "选择已变化，请重新打包" }
            val name = BookExportDestination.save(app,uri,zip)
            state.update { it.copy(completed = name) }
            "已导出 ${bookKeys.size} 本书资产包：$name"
        } finally { zip.delete() }
    }

    private fun preview(uri: Uri) = transfer("导入书籍资产失败") {
        val pending = app.contentResolver.openInputStream(uri)?.use { maintenance.previewBooksZip(it) }
            ?: error("无法读取所选文件，请检查文件权限")
        state.update { it.copy(pendingImport = pending) }
        if (!viewModelScope.isActive) maintenance.cancelImportPreview(pending.token)
        null
    }

    override fun onCleared() {
        prepared?.file?.delete()
        state.value.pendingImport?.let { maintenance.cancelImportPreview(it.token) }
    }
}
