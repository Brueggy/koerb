package at.koerb

import at.koerb.alerts.PriceChangeDetector
import at.koerb.compare.PriceCompareService
import at.koerb.compare.SearchTerms
import at.koerb.data.KoerbDatabase
import at.koerb.data.KoerbRepository
import at.koerb.history.HistoryImporter
import at.koerb.compare.withOwn
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product
import at.koerb.model.RegionContext
import at.koerb.model.SourceStatus
import at.koerb.refresh.BasketRefresher
import at.koerb.sales.SalesChecker
import at.koerb.scan.OpenFoodFactsClient
import at.koerb.scan.ScanCompareService
import at.koerb.sources.BillaSource
import at.koerb.sources.CachedSource
import at.koerb.sources.ChainSource
import at.koerb.sources.DmSource
import at.koerb.sources.HoferSource
import at.koerb.sources.LidlSource
import at.koerb.sources.MpreisSource
import at.koerb.sources.PennySource
import at.koerb.sources.SparSource
import at.koerb.sources.createHttpClient
import at.koerb.sources.createImageClient
import at.koerb.sources.shopErrorText
import at.koerb.ui.BasketCompareModel
import at.koerb.ui.BasketModel
import at.koerb.ui.SalesModel
import at.koerb.ui.SearchModel
import io.ktor.client.HttpClient
import androidx.compose.runtime.Composable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

/** Manual dependency wiring, shared by Android and iOS. */
class AppContainer(
    database: KoerbDatabase,
    http: HttpClient = createHttpClient(),
    clock: Clock = Clock.System,
    imageHttp: () -> HttpClient = { createImageClient(clock = clock) },
) {
    val repository = KoerbRepository(database.dao(), clock)

    /** For product pictures only; created when the first one is shown (the daily check needs none). */
    internal val imageClient by lazy(imageHttp)

    val sources: Map<Chain, ChainSource> = listOf(
        BillaSource(http),
        SparSource(http),
        LidlSource(http),
        HoferSource(http),
        PennySource(http),
        MpreisSource(http),
        DmSource(http),
    ).map { CachedSource(it, clock) }.associateBy { it.chain }

    val search = SearchService(sources, repository)
    val scanCompare = ScanCompareService(search, OpenFoodFactsClient(http))
    val compare = PriceCompareService(search)
    val refresher = BasketRefresher(repository, sources, PriceChangeDetector(), clock)
    val salesChecker = SalesChecker(repository, sources, clock)
    val historyImporter = HistoryImporter(repository, http)

    /** For work the user started on a screen: goes on when the screen goes away. */
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    internal val searchModel by lazy { SearchModel(uiScope, search::search, compare::compare, ::storeOwnPrice, scanCompare::compare) }
    internal val basketModel = BasketModel()
    internal val basketCompareModel by lazy {
        BasketCompareModel(uiScope, { repository.basketSnapshot().mapNotNull { it.currentOffer() } }, compare::compareBasket)
    }

    internal val salesModel by lazy {
        SalesModel(uiScope) { force, onProgress -> withContext(Dispatchers.Default) { salesChecker.check(force, onProgress) } }
    }

    /** Stores [price] for [product] (see [at.koerb.compare.OwnPrice]), or deletes it (null). Returns all own prices. */
    private suspend fun storeOwnPrice(product: Product, price: Cents?): List<Offer> {
        if (price != null) repository.setOwnPrice(product, price) else repository.deleteOwnPrice(product.key)
        basketCompareModel.close() // it was made without this price
        return repository.ownOffers()
    }

    /** After a change of Bundesland or store: prices already on screen belong to the old one. */
    internal fun forgetResults() {
        searchModel.forgetResults()
        basketCompareModel.close()
    }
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

    /** The system's back gesture calls [onBack] while [enabled]; otherwise it leaves the app as usual. */
    @Composable
    fun BackHandler(enabled: Boolean, onBack: () -> Unit)
}

data class ChainSearchResult(
    val chain: Chain,
    val offers: List<Offer>,
    val error: String? = null,
    /** Only when [offers] is empty: hits that match most of the search words. */
    val similar: List<Offer> = emptyList(),
)

/** Searches all chains that exist in the user's Bundesland, in parallel; one failing chain doesn't hide the others. */
class SearchService(
    private val sources: Map<Chain, ChainSource>,
    private val repository: KoerbRepository,
) {
    /**
     * For the search screen: only hits that contain every search word, closest first. When a chain has none,
     * hits with most of the words are offered as similar; if it answers with nothing at all and the search
     * has 3+ words, the chain is asked once more with a broader search, see [SearchTerms.broader] (Spar finds nothing
     * for "monster ultra white" but has the can among its "monster energy"). Hofer, dm and Penny send partial hits by
     * themselves, so asking them again would only be one more request.
     */
    suspend fun search(query: String): List<ChainSearchResult> {
        // distinctBy: the result list uses the product keys as list keys, where a product listed twice would crash the app
        val terms = SearchTerms(query)
        val results = eachChain { source, region ->
            val hits = source.search(query, region)
            var split = terms.split(hits.distinctBy { it.product.key })
            val broader = terms.broader(source.chain)
            if (hits.isEmpty() && broader != null) {
                split = terms.split(source.search(broader, region).distinctBy { it.product.key })
            }
            ChainSearchResult(source.chain, split.exact, similar = split.similar)
        }
        val own = ownOffers()
        return results.map { it.withOwn(own, terms) }
    }

    /** The prices the user entered, of all chains. */
    suspend fun ownOffers(): List<Offer> = repository.ownOffers()

    /** The chains' own answers, unfiltered, for matching code that judges the hits itself (scan, comparisons). */
    suspend fun searchRaw(query: String, skip: Set<Chain> = emptySet()): List<ChainSearchResult> =
        eachChain(skip) { source, region -> ChainSearchResult(source.chain, source.search(query, region)) }

    private suspend fun eachChain(
        skip: Set<Chain> = emptySet(),
        block: suspend (ChainSource, RegionContext) -> ChainSearchResult,
    ): List<ChainSearchResult> = coroutineScope {
        val region = repository.regionContext()
        region.visibleChains()
            .filter { it.status != SourceStatus.PRESENCE_ONLY && it !in skip }
            .map { chain ->
                val source = sources[chain]
                async {
                    when {
                        source == null -> ChainSearchResult(chain, emptyList(), NOT_CONNECTED)
                        else -> try {
                            block(source, region)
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
