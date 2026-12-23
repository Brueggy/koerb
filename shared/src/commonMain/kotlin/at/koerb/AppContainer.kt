package at.koerb

import at.koerb.alerts.PriceChangeDetector
import at.koerb.compare.PriceCompareService
import at.koerb.compare.SearchTerms
import at.koerb.data.KnownPrices
import at.koerb.data.KoerbDatabase
import at.koerb.data.KoerbRepository
import at.koerb.data.isSameItemAs
import at.koerb.history.HistoryImporter
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.RegionContext
import at.koerb.model.SourceStatus
import at.koerb.refresh.BasketRefresher
import at.koerb.sales.NormalPriceReader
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
    val repository = KoerbRepository(database.dao(), clock, KnownPrices.all)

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
    val normalPriceReader = NormalPriceReader(repository, sources, clock)
    val historyImporter = HistoryImporter(repository, http)

    /** For work the user started on a screen: goes on when the screen goes away. */
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    internal val searchModel by lazy { SearchModel(uiScope, search::search, compare::compare, scanCompare::compare) }
    internal val basketModel = BasketModel()
    internal val basketCompareModel by lazy {
        BasketCompareModel(uiScope, { repository.basketSnapshot().mapNotNull { it.currentOffer() } }, compare::compareBasket)
    }

    internal val salesModel by lazy {
        SalesModel(uiScope) { force, onProgress -> withContext(Dispatchers.Default) { salesChecker.check(force, onProgress) } }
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
    /**
     * Only from [SearchService.searchRaw]: every normal price known for a shop that shows nothing but offers, whatever
     * was searched for. For products that [offers] doesn't have.
     */
    val normalPrices: List<Offer> = emptyList(),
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
     *
     * Lidl and PENNY show little but offers. Products they aren't offering now follow with their last known normal price.
     */
    suspend fun search(query: String): List<ChainSearchResult> {
        // distinctBy: the result list uses the product keys as list keys, where a product listed twice would crash the app
        val terms = SearchTerms(query)
        return eachChain { source, region ->
            val hits = source.search(query, region)
            val broader = terms.broader(source.chain)
            val shown = (if (hits.isEmpty() && broader != null) source.search(broader, region) else hits).distinctBy { it.product.key }
            repository.rememberNormalPrices(shown)
            val now = terms.split(shown)
            // a search for just a number would fit everything
            val known = if (terms.required.isEmpty()) emptyList() else repository.normalPrices(source.chain)
            val later = terms.split(known.filter { offer -> shown.none { it.product.isSameItemAs(offer.product) } })
            // an old price for all kinds says nothing next to a closer hit
            val exact = (now.exact.ifEmpty { now.allKinds } + later.exact).ifEmpty { later.allKinds }
            ChainSearchResult(source.chain, exact, similar = if (exact.isEmpty()) (now.similar + later.similar).take(SearchTerms.MAX_SIMILAR) else emptyList())
        }
    }

    /** The chains' own answers, unfiltered, for matching code that judges the hits itself (scan, comparisons). */
    suspend fun searchRaw(query: String, skip: Set<Chain> = emptySet()): List<ChainSearchResult> = eachChain(skip) { source, region ->
        val offers = source.search(query, region)
        repository.rememberNormalPrices(offers)
        ChainSearchResult(source.chain, offers, normalPrices = repository.normalPrices(source.chain))
    }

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
