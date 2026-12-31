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
import at.koerb.receipt.PhotoPriceService
import at.koerb.receipt.PhotoText
import at.koerb.refresh.BasketRefresher
import at.koerb.refresh.RefreshPolicy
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
import at.koerb.ui.PhotoPricesModel
import at.koerb.ui.SalesModel
import at.koerb.ui.SearchModel
import at.koerb.ui.Tab
import at.koerb.update.UpdateChecker
import io.ktor.client.HttpClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.todayIn
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

/** Manual dependency wiring, shared by Android and iOS. */
class AppContainer(
    database: KoerbDatabase,
    http: HttpClient = createHttpClient(),
    clock: Clock = Clock.System,
    imageHttp: () -> HttpClient = { createImageClient(clock = clock) },
    /** The installed version, "0.5.1"; without it there's no check for a newer one. */
    internal val appVersion: String? = null,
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
    internal val updates = UpdateChecker(repository, http, appVersion, clock)

    /** For work the user started on a screen: goes on when the screen goes away. */
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    // reading the shops' answers and matching names is too much for the main thread, which draws the screen
    internal val searchModel by lazy {
        SearchModel(
            uiScope,
            searchAll = { query, onUpdate ->
                withContext(Dispatchers.Default) { search.search(query) { results, waiting -> withContext(Dispatchers.Main) { onUpdate(results, waiting) } } }
            },
            compareOffer = { offer -> withContext(Dispatchers.Default) { compare.compare(offer) } },
            compareBarcode = { code -> withContext(Dispatchers.Default) { scanCompare.compare(code) } },
        )
    }
    internal val basketModel = BasketModel()
    internal val basketCompareModel by lazy {
        BasketCompareModel(uiScope, { repository.basketSnapshot().mapNotNull { it.currentOffer() } }) { offers, onProgress ->
            withContext(Dispatchers.Default) { compare.compareBasket(offers, onProgress) }
        }
    }

    internal val salesModel by lazy {
        SalesModel(uiScope) { force, onProgress -> withContext(Dispatchers.Default) { salesChecker.check(force, onProgress) } }
    }

    private val photoPrices = PhotoPriceService(repository, search)
    internal val photoModel by lazy {
        PhotoPricesModel(
            uiScope,
            today = { clock.todayIn(RefreshPolicy.ZONE) },
            suggest = { chain, line -> withContext(Dispatchers.Default) { photoPrices.suggest(chain, line) } },
            find = { chain, line, query -> withContext(Dispatchers.Default) { photoPrices.find(chain, line, query) } },
            remember = photoPrices::remember,
            forget = photoPrices::forget,
            onChanged = searchModel::repeat,
        )
    }

    /**
     * The user took or chose a photo, see [PlatformActions.takePhoto]. [read] gets the text out of it, on the phone. Goes on
     * when the screen is rotated or was thrown away while the camera was open.
     */
    fun photoTaken(read: suspend () -> Photo?) = photoModel.photoTaken(read)

    /** Call it whenever the user comes back to the app: it asks at most about once a day. */
    fun checkForUpdate() {
        uiScope.launch { withContext(Dispatchers.Default) { updates.checkIfDue() } }
    }

    /** Where a tapped notification leads; the UI goes there and clears it. */
    internal var requestedTab by mutableStateOf<Tab?>(null)

    fun showBasket() {
        requestedTab = Tab.BASKET
    }

    fun showSales() {
        requestedTab = Tab.SALES
    }

    /** After a change of Bundesland or store: prices already on screen belong to the old one. */
    internal fun forgetResults() {
        searchModel.forgetResults()
        basketCompareModel.close()
    }
}

/**
 * A photo of a receipt or shelf label and the text that the phone recognised in it. Never leaves the phone and isn't stored.
 * [text] is measured in the pixels of [picture].
 */
class Photo(val text: PhotoText, val picture: ImageBitmap?, /** null if unknown (from the gallery). */ val takenOn: LocalDate?)

/** Something that the phone's settings don't allow Körb, and what the user misses because of it. */
enum class MissingPermission(val text: String, val button: String) {
    NOTIFICATIONS("Benachrichtigungen sind für Körb ausgeschaltet. Preisalarme und neue Aktionen siehst du nur, wenn du die App öffnest.", "Benachrichtigungen einschalten"),
    EXACT_TIME("Android darf die Prüfung um 07:15 verschieben, manchmal um mehr als eine Stunde.", "Pünktlich um 07:15 erlauben"),
}

/** What the shared UI needs from the platform (Android now, iOS later). */
interface PlatformActions {
    /** Start a background refresh of the basket now (Android: WorkManager job). */
    fun requestRefresh()

    /** Open the camera barcode scanner; returns the scanned code, or null if cancelled. Throws when the phone has none (yet). */
    suspend fun scanBarcode(): String?

    /**
     * Let the user photograph a receipt or shelf label, or choose a photo [fromGallery]. The result goes to
     * [AppContainer.photoTaken]. Returns false if there is no app for that.
     */
    fun takePhoto(fromGallery: Boolean): Boolean = false

    /**
     * Load older price history for the basket in the background (Android: WorkManager, Wi-Fi only).
     * [force] skips the once-a-day limit (button in Einstellungen).
     */
    fun requestHistoryImport(force: Boolean = false)

    /** Looked up again whenever the user comes back to the app. */
    val missingPermissions: StateFlow<Set<MissingPermission>> get() = MutableStateFlow(emptySet())

    /** Opens the phone's settings page for it. */
    fun openSettings(permission: MissingPermission) = Unit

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
     * Only from [SearchService.searchRaw]: every price known from another day (a normal price that the shop named, or one
     * from the user's photos), whatever was searched for. For products that [offers] doesn't have.
     */
    val rememberedPrices: List<Offer> = emptyList(),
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
     * No shop shows everything it sells: Lidl and PENNY little but offers, HOFER only a part. What is known from another
     * day follows: the normal price that the shop named last, or a price from the user's photos.
     *
     * [onUpdate] gets the results so far after every answer, and the chains still to come: the slowest shop can take 20 seconds.
     */
    suspend fun search(query: String, onUpdate: suspend (List<ChainSearchResult>, Set<Chain>) -> Unit = { _, _ -> }): List<ChainSearchResult> {
        // distinctBy: the result list uses the product keys as list keys, where a product listed twice would crash the app
        val terms = SearchTerms(query)
        return eachChain(onUpdate = onUpdate) { source, region ->
            val hits = source.search(query, region)
            val broader = terms.broader(source.chain)
            // HOFER, dm and PENNY send something else rather than nothing for a word they don't know
            val asksAgain = broader != null && (hits.isEmpty() || broader == terms.plain && terms.split(hits).exact.isEmpty())
            val shown = (if (asksAgain) hits + source.search(broader, region) else hits).distinctBy { it.product.key }
            repository.rememberNormalPrices(shown)
            val now = terms.split(repository.withSinglePrices(shown))
            // a search for just a number would fit everything
            val known = if (terms.required.isEmpty()) emptyList() else repository.rememberedPrices(source.chain)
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
        ChainSearchResult(source.chain, repository.withSinglePrices(offers), rememberedPrices = repository.rememberedPrices(source.chain))
    }

    private suspend fun eachChain(
        skip: Set<Chain> = emptySet(),
        onUpdate: suspend (List<ChainSearchResult>, Set<Chain>) -> Unit = { _, _ -> },
        block: suspend (ChainSource, RegionContext) -> ChainSearchResult,
    ): List<ChainSearchResult> = coroutineScope {
        val region = repository.regionContext()
        val chains = region.visibleChains()
            .filter { it !in skip && (it.status != SourceStatus.PRESENCE_ONLY || repository.rememberedPrices(it).isNotEmpty()) }
        val lock = Mutex()
        val finished = HashMap<Chain, ChainSearchResult>()
        chains.map { chain ->
            val source = sources[chain] ?: NothingOnline(chain).takeIf { chain.status == SourceStatus.PRESENCE_ONLY }
            async {
                val result = when {
                    source == null -> ChainSearchResult(chain, emptyList(), NOT_CONNECTED)
                    else -> try {
                        block(source, region)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ChainSearchResult(chain, emptyList(), shopErrorText(e))
                    }
                }
                lock.withLock {
                    finished[chain] = result
                    if (finished.size < chains.size) onUpdate(chains.mapNotNull(finished::get), chains.toSet() - finished.keys)
                }
                result
            }
        }.awaitAll()
    }

    /** A shop without prices on the internet: there are only those from the user's photos. */
    private class NothingOnline(override val chain: Chain) : ChainSource {
        override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> = emptyList()
    }

    companion object {
        const val NOT_CONNECTED = "noch nicht angebunden"
    }
}
