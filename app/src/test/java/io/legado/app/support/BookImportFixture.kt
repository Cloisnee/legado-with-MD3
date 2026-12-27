package io.legado.app.support

import io.legado.app.data.repository.RaBookMaintenanceRepository
import java.io.InputStream
import kotlinx.coroutines.CancellationException

/** 旧往返夹具模拟用户明确确认。生产端不存在一步覆盖入口。 */
internal suspend fun RaBookMaintenanceRepository.importBooksZip(input: InputStream): Pair<Boolean, String> = try {
    confirmImportBooksZip(previewBooksZip(input).token)
} catch (e: CancellationException) { throw e }
catch (e: Exception) { false to "导入失败：${e.message.orEmpty()}" }
