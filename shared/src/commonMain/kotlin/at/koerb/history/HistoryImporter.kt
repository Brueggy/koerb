package at.koerb.history

import at.koerb.data.KoerbRepository
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.buffer
import okio.use

data class HistoryImportReport(val looked: Int, val matched: Int, val itemsRead: Int)

/**
 * Fills in older price history for basket products from the Heisse Preise archive.
 * The platform decides *when* (Android: WorkManager, Wi-Fi only); this class downloads to a temporary file,
 * streams through it, keeps only the basket's matches and deletes the file again.
 */
class HistoryImporter(
    private val repository: KoerbRepository,
    private val http: HttpClient,
    private val url: String = HeissePreiseArchive.URL,
) {
    suspend fun isDue(force: Boolean = false): Boolean = repository.isHistoryImportDue(force)

    suspend fun run(fileSystem: FileSystem, tempDir: Path): HistoryImportReport {
        val targets = repository.pendingHistoryTargets()
        if (targets.isEmpty()) return HistoryImportReport(0, 0, 0)
        val file = tempDir / "heisse-preise-latest-canonical.tar.gz"
        try {
            download(fileSystem, file)
            val report = withContext(Dispatchers.Default) {
                fileSystem.source(file).use { source -> importFrom(targets, source) }
            }
            repository.markHistoryAttempt(error = null)
            return report
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            repository.markHistoryAttempt(error = e.message ?: e::class.simpleName ?: "Fehler")
            throw e
        } finally {
            withContext(Dispatchers.IO) { fileSystem.delete(file, mustExist = false) }
        }
    }

    /** Streams the archive once, matching [targets], and stores the result. */
    suspend fun importFrom(targets: List<HistoryTarget>, archive: okio.Source): HistoryImportReport {
        val matcher = ArchiveMatcher(targets)
        val read = HeissePreiseArchive.readTarGz(archive, matcher::accepts, matcher::offer)
        val matches = matcher.results()
        repository.saveHistoryImport(targets, matches, read.coverageEnd)
        return HistoryImportReport(looked = targets.size, matched = matches.size, itemsRead = read.itemsRead)
    }

    private suspend fun download(fileSystem: FileSystem, file: Path) {
        http.prepareGet(url) {
            header(HttpHeaders.Accept, "application/gzip, application/octet-stream")
            timeout {
                requestTimeoutMillis = DOWNLOAD_TIMEOUT_MS
                socketTimeoutMillis = 60_000
            }
        }.execute { response ->
            val channel = response.bodyAsChannel()
            withContext(Dispatchers.IO) {
                fileSystem.sink(file).buffer().use { sink ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = channel.readAvailable(buffer, 0, buffer.size)
                        if (read == -1) break
                        total += read
                        if (total > MAX_BYTES) error("Archiv größer als erwartet")
                        sink.write(buffer, 0, read)
                    }
                }
            }
        }
    }

    private companion object {
        const val DOWNLOAD_TIMEOUT_MS = 15 * 60 * 1000L
        const val MAX_BYTES = 200L * 1024 * 1024
    }
}
