package at.koerb

import at.koerb.alerts.PriceChangeDetector
import at.koerb.data.KoerbDatabase
import at.koerb.data.KoerbRepository
import at.koerb.history.HistoryImporter
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.SourceStatus
import at.koerb.refresh.BasketRefresher
import at.koerb.scan.OpenFoodFactsClient
import at.koerb.scan.ScanCompareService
import at.koerb.sources.BillaSource
import at.koerb.sources.ChainSource
import at.koerb.sources.DmSource
import at.koerb.sources.HoferSource
import at.koerb.sources.LidlSource
import at.koerb.sources.MpreisSource
import at.koerb.sources.PennySource
import at.koerb.sources.SparSource
import at.koerb.sources.createHttpClient
import at.koerb.sources.shopErrorText
import io.ktor.client.HttpClient
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

/** Manual dependency wiring, shared by Android and iOS. */
class AppContainer(
    database: KoerbDatabase,
    http: HttpClient = createHttpClient(),
    clock: Clock = Clock.System,
) {
    val repository = KoerbRepository(database.dao(), clock)

    val sources: Map<Chain, ChainSource> = listOf(
        BillaSource(http),
        SparSource(http),
        LidlSource(http),
        HoferSource(http),
        PennySource(http),
        MpreisSource(http),
        DmSource(http),
    ).associateBy { it.chain }

    val search = SearchService(sources, repository)
    val scanCompare = ScanCompareService(search, OpenFoodFactsClient(http))
    val refresher = BasketRefresher(repository, sources, PriceChangeDetector(), clock)
    val historyImporter = HistoryImporter(repository, http)
}

/** What the shared UI needs from the platform (Android now, iOS later). */
interface PlatformActions {
    /** Start a background refresh of the basket now (Android: WorkManager job). */
    fun requestRefresh()

    /** Open the camera barcode scanner; returns the scanned code, or null if cancelled/unavailable. */
    suspend fun scanBarcode(): String?

    /**
     * Load older price history for the basket in the background (Android: WorkManager, Wi-Fi only).
     * [force] skips the once-a-day limit (button in Einstellungen).
     */
    fun requestHistoryImport(force: Boolean = false)
}

data class ChainSearchResult(val chain: Chain, val offers: List<Offer>, val error: String? = null)

/** Searches all chains that exist in the user's Bundesland, in parallel; one failing chain doesn't hide the others. */
class SearchService(
    private val sources: Map<Chain, ChainSource>,
    private val repository: KoerbRepository,
) {
    /** One result per chain that exists in the user's Bundesland; chains without an adapter say so. */
    suspend fun search(query: String): List<ChainSearchResult> = coroutineScope {
        val region = repository.regionContext()
        region.visibleChains()
            .filter { it.status != SourceStatus.PRESENCE_ONLY }
            .map { chain ->
                val source = sources[chain]
                async {
                    when {
                        source == null -> ChainSearchResult(chain, emptyList(), NOT_CONNECTED)
                        else -> try {
                            ChainSearchResult(chain, source.search(query, region))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ChainSearchResult(chain, emptyList(), shopErrorText(e))
                        }
                    }
                }
            }.awaitAll()
    }

    companion object {
        const val NOT_CONNECTED = "noch nicht angebunden"
    }
}
