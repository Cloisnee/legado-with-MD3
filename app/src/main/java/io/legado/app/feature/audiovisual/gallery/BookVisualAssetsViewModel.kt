package io.legado.app.feature.audiovisual.gallery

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
internal data class BookAlbum(val key: String, val name: String, val portraits: ImmutableList<String>, val shots: ImmutableList<String>)

@Stable
internal data class AssetsUiState(
    val books: ImmutableList<RaBookSummary> = persistentListOf(),
    val albums: ImmutableList<BookAlbum> = persistentListOf(),
)

internal sealed interface AssetsIntent {
    data object Refresh : AssetsIntent
    data class Clear(val book: String) : AssetsIntent
    data class Export(val keys: List<String>, val uri: Uri) : AssetsIntent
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

    init {
        viewModelScope.launch { scheduler.events.filter { it.state == "READY" }.collect { refresh() } }
    }

    fun onIntent(intent: AssetsIntent) {
        when (intent) {
            AssetsIntent.Refresh -> refresh()
            is AssetsIntent.Export -> exportBooks(intent.keys, intent.uri)
            is AssetsIntent.Import -> importBooks(intent.uri)
            is AssetsIntent.Clear -> viewModelScope.launch {
                try {
                    scheduler.cancelBook(intent.book)
                    visual.clearAlbum(intent.book)
                    messages.emit("本书图片已清空")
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
                        BookAlbum(book.bookKey, book.name, it.portraits.toImmutableList(), it.shots.toImmutableList())
                    } }.toImmutableList()
                }
                state.value = AssetsUiState(books, albums)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { messages.emit(e.message ?: "读取书籍资产失败") }
        }
    }

    private fun exportBooks(bookKeys: List<String>, uri: Uri) {
        viewModelScope.launch {
            val count = doExportBooks(bookKeys, uri)
            messages.tryEmit(
                when {
                    count < 0 -> "导出失败"
                    count == 0 -> "没有可导出的数据"
                    else -> "已导出 $count 本书资产"
                },
            )
        }
    }

    private suspend fun doExportBooks(bookKeys: List<String>, uri: Uri): Int = withContext(Dispatchers.IO) {
        runCatching {
            app.contentResolver.openOutputStream(uri)?.use { out ->
                maintenance.exportBooksJson(bookKeys, out)
            } ?: -1
        }.getOrDefault(-1)
    }

    private fun importBooks(uri: Uri) {
        viewModelScope.launch {
            val (ok, msg) = doImportBooks(uri)
            messages.tryEmit(msg)
            if (ok) refresh()
        }
    }

    private suspend fun doImportBooks(uri: Uri): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        runCatching {
            app.contentResolver.openInputStream(uri)?.use { maintenance.importBooksJson(it) }
                ?: (false to "读取文件失败")
        }.getOrElse { false to "导入失败：${it.localizedMessage ?: it.javaClass.simpleName}" }
    }
}
