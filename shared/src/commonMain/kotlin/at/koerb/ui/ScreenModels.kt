package at.koerb.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import at.koerb.ChainSearchResult
import at.koerb.Photo
import at.koerb.compare.BasketComparison
import at.koerb.compare.ProductComparison
import at.koerb.compare.ResultOrder
import at.koerb.compare.closedAtFirst
import at.koerb.data.BasketRow
import at.koerb.data.KoerbRepository
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.receipt.PhotoKind
import at.koerb.receipt.PhotoLine
import at.koerb.receipt.PhotoPrices
import at.koerb.receipt.PhotoReading
import at.koerb.receipt.ReceiptCountry
import at.koerb.receipt.ReceiptNameMatcher
import at.koerb.receipt.Suggestion
import at.koerb.sales.SalesReport
import at.koerb.scan.barcodeIn
import at.koerb.scan.ScanComparison
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.daysUntil
import kotlin.coroutines.cancellation.CancellationException

// State that must outlive its screen: switching tabs, rotating the phone or leaving the app with the back gesture
// throws the screen away. AppContainer keeps these models for as long as the app's process lives.

internal enum class Tab(val label: String, val icon: ImageVector) {
    SEARCH("Suche", Icons.Search),
    BASKET("Korb", Icons.Basket),
    SALES("Aktionen", Icons.Tag),
    SETTINGS("Einstellungen", Icons.Settings),
}

internal sealed interface SearchState {
    data object Idle : SearchState
    data object Loading : SearchState
    /** [waiting]: chains that haven't answered yet. */
    data class Results(val results: List<ChainSearchResult>, val waiting: Set<Chain> = emptySet()) : SearchState
    data class Comparison(val comparison: ScanComparison) : SearchState
    data class Compare(val comparison: ProductComparison) : SearchState
    data class Failed(val message: String) : SearchState
}

/** The search tab: query, results (with their scroll position) and the comparison opened from them. */
internal class SearchModel(
    private val scope: CoroutineScope,
    private val searchAll: suspend (query: String, onUpdate: suspend (List<ChainSearchResult>, Set<Chain>) -> Unit) -> List<ChainSearchResult>,
    private val compareOffer: suspend (Offer) -> ProductComparison,
    private val compareBarcode: suspend (String) -> ScanComparison,
) {
    var query by mutableStateOf("")
    var state by mutableStateOf<SearchState>(SearchState.Idle)
        private set
    var collapsed by mutableStateOf(emptySet<Chain>())
        private set
    var showAll by mutableStateOf(emptySet<Chain>())
        private set

    /** Stays for the next searches. */
    var order by mutableStateOf(ResultOrder.MATCH)
        private set

    // A new search gets a new list state and so starts at the top. Don't call scrollToItem while loading: it waits
    // for the list to be laid out, which only happens after loading, so the search would never finish.
    var listState by mutableStateOf(LazyListState())
        private set

    /** What the user should know, such as that the scanner didn't open. */
    var hint by mutableStateOf<String?>(null)
        private set

    private var lastResults: SearchState.Results? = null
    private var lastQuery = ""

    /** The search itself goes on while the user looks at a comparison. */
    private var searchJob: Job? = null
    private var besideJob: Job? = null

    /** A comparison is open or loading, so new results stay in the background. */
    private var beside = false

    /** Sections the user opened or closed since the search. */
    private var byHand = emptySet<Chain>()

    val canSearch: Boolean get() = query.isNotBlank() && state != SearchState.Loading

    /** There is something to go back to inside the tab: from a comparison, an error or a running request. */
    val canGoBack: Boolean get() = state != SearchState.Idle && state !is SearchState.Results

    fun submit() {
        if (!canSearch) return
        val asked = query.trim()
        barcodeIn(asked)?.let { return scanned(it) }
        showAll = emptySet()
        var started = false
        find(asked) { results ->
            if (!started) {
                started = true
                byHand = emptySet()
                listState = LazyListState()
            } else if (listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0) {
                // The list would hold on to the shop that is at the top now, and hide one that comes in above it. Further
                // down, that is right: nothing moves away under the finger.
                listState.requestScrollToItem(0)
            }
            collapsed = results.results.closedAtFirst() - byHand + (collapsed intersect byHand)
        }
    }

    fun compare(offer: Offer) = beside { SearchState.Compare(compareOffer(offer)) }

    fun scanned(code: String) = beside { SearchState.Comparison(compareBarcode(code)) }

    /** [read] opens the camera scanner. Not tied to the screen, which may be thrown away meanwhile. */
    fun scan(read: suspend () -> String?) {
        hint = null
        scope.launch {
            try {
                read()?.let(::scanned)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                hint = SCANNER_MISSING
            }
        }
    }

    /** To the last results, stopping whatever is loading. */
    fun back() {
        besideJob?.cancel()
        if (!beside && state == SearchState.Loading) searchJob?.cancel()
        beside = false
        state = lastResults ?: SearchState.Idle
    }

    /** Results from another Bundesland or store don't count any more; the query stays. */
    fun forgetResults() {
        searchJob?.cancel()
        lastResults = null
        back()
    }

    /** The same search again, after a price was added. The shops' answers are still at hand, see CachedSource. */
    fun repeat() {
        if (lastResults == null || state !is SearchState.Results) return
        find(lastQuery) {}
    }

    private fun find(asked: String, onResults: (SearchState.Results) -> Unit) {
        searchJob?.cancel()
        besideJob?.cancel()
        beside = false
        hint = null
        state = SearchState.Loading
        fun show(results: SearchState.Results) {
            lastResults = results
            lastQuery = asked
            onResults(results)
            if (!beside) state = results
        }
        searchJob = scope.launch {
            try {
                val all = searchAll(asked) { results, waiting ->
                    // the first shops may not have it: that's nothing to show yet
                    if (results.any { it.offers.isNotEmpty() || it.similar.isNotEmpty() }) show(SearchState.Results(results, waiting))
                }
                show(SearchState.Results(all))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!beside) state = SearchState.Failed(e.message ?: "Fehler")
            }
        }
    }

    fun toggleCollapsed(chain: Chain) {
        byHand = byHand + chain
        collapsed = if (chain in collapsed) collapsed - chain else collapsed + chain
    }

    fun showAll(chain: Chain) {
        showAll = showAll + chain
    }

    fun sortBy(order: ResultOrder) {
        if (order == this.order) return
        this.order = order
        listState = LazyListState() // from the top: the cheapest
    }

    private fun beside(block: suspend () -> SearchState) {
        besideJob?.cancel()
        beside = true
        hint = null
        state = SearchState.Loading
        besideJob = scope.launch {
            state = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SearchState.Failed(e.message ?: "Fehler")
            }
        }
    }
}

private const val SCANNER_MISSING = "Der Scanner lässt sich gerade nicht öffnen. Beim ersten Mal muss ihn das Handy noch laden, dann geht es in ein paar " +
    "Minuten. Oder tippe die Zahl unter dem Strichcode ins Suchfeld."

/** One price in the photo, and what the user has said about it so far. */
internal data class PhotoLineState(
    val line: PhotoLine,
    /** A sum in the photo proves the price, or the user compared it with the photo. */
    val priceChecked: Boolean = line.verified,
    val skipped: Boolean = false,
    /** "Is it this one?" */
    val suggestion: Product? = null,
    val choosing: Boolean = false,
    val query: String = "",
    val searching: Boolean = false,
    val found: List<Product>? = null,
    val error: String? = null,
    /** The price that counts for the chosen product from now on. */
    val remembered: Offer? = null,
)

/**
 * "Preis vom Foto": prices from a photographed receipt or shelf label. The user can only confirm or reject what was read,
 * never type a price: only what the shop itself has printed counts.
 */
internal class PhotoPricesModel(
    private val scope: CoroutineScope,
    private val today: () -> LocalDate,
    private val suggest: suspend (Chain, PhotoLine) -> Suggestion?,
    private val find: suspend (Chain, PhotoLine, String) -> List<Product>,
    private val remember: suspend (Chain, LocalDate, PhotoKind, PhotoLine, Product?) -> Offer,
    private val forget: suspend (ProductKey) -> Unit,
    /** Prices were added or removed, and the user goes back to the search. */
    private val onChanged: () -> Unit,
) {
    var isOpen by mutableStateOf(false)
        private set
    var kind by mutableStateOf(PhotoKind.RECEIPT)
        private set

    /** What the user says. A receipt that names its shop is believed more, see [chain]. */
    var shop by mutableStateOf<Chain?>(null)
        private set
    private var chosenDay by mutableStateOf<LocalDate?>(null)
    var isReading by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var photo by mutableStateOf<Photo?>(null)
        private set
    var reading by mutableStateOf<PhotoReading?>(null)
        private set
    var lines by mutableStateOf(emptyList<PhotoLineState>())
        private set
    var listState by mutableStateOf(LazyListState())
        private set
    private var changed = false
    private var job: Job? = null

    val chain: Chain? get() = reading?.chain ?: shop
    val day: LocalDate? get() = reading?.day ?: chosenDay
    val isTooOld: Boolean get() = day?.let { it.daysUntil(today()) > KoerbRepository.FORGET_NORMAL_PRICES.inWholeDays } == true

    /** Shop and day are known: products can be chosen. */
    val isReady: Boolean get() = reading != null && chain != null && day != null && !isTooOld

    fun open() {
        isOpen = true
    }

    /** Back: first from the photo to the start, then out. */
    fun back() {
        if (photo != null || isReading) return clear()
        isOpen = false
        message = null
        if (changed) onChanged()
        changed = false
    }

    private fun clear() {
        job?.cancel()
        isReading = false
        photo = null
        reading = null
        lines = emptyList()
        chosenDay = null
        message = null
        listState = LazyListState()
    }

    fun choose(kind: PhotoKind) {
        this.kind = kind
        photo?.let(::evaluate)
    }

    fun choose(shop: Chain) {
        this.shop = shop
        photo?.let(::evaluate)
    }

    fun choose(day: LocalDate) {
        if (day > today()) return
        chosenDay = day
        photo?.let(::evaluate)
    }

    /** [read]: gets the text out of the photo that was just taken or chosen. */
    fun photoTaken(read: suspend () -> Photo?) {
        clear()
        isOpen = true
        isReading = true
        job = scope.launch {
            val photo = try {
                read()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            isReading = false
            if (photo == null) message = "Das Foto konnte nicht gelesen werden. Versuch es bitte noch einmal." else evaluate(photo)
        }
    }

    fun failed(text: String) {
        message = text
    }

    private fun evaluate(photo: Photo) {
        job?.cancel()
        this.photo = photo
        val read = PhotoPrices.read(kind, photo.text, shop, today(), photo.takenOn)
        reading = read
        lines = read?.lines.orEmpty().map { PhotoLineState(it, query = ReceiptNameMatcher.searchWords(it.printedName, mayBeCut = kind == PhotoKind.RECEIPT)) }
        message = if (read != null) null else when {
            ReceiptCountry.isForeign(kind, photo.text) -> "Das ist offenbar nicht aus Österreich. In anderen Ländern gelten andere Preise, deshalb merkt sich Körb nur österreichische."
            kind == PhotoKind.RECEIPT -> "Auf dem Foto habe ich keine Preise mit Produktnamen gefunden. Leg den Kassenbon flach hin, sorg für gutes Licht und fotografiere ihn ganz. Lange Bons gehen auch in Teilen."
            else -> "Auf dem Foto habe ich keinen Preis gefunden. Fotografiere ein einzelnes Preisschild gerade von vorne und so nah, dass es das Bild füllt."
        }
        suggestProducts()
    }

    private fun suggestProducts() {
        val shop = chain
        val on = day
        if (!isReady || shop == null || on == null) return
        job = scope.launch {
            lines.indices.forEach { i ->
                val state = lines.getOrNull(i) ?: return@launch
                val suggestion = attempt { suggest(shop, state.line) } ?: return@forEach
                change(i) { it.copy(suggestion = suggestion.product) }
                // confirmed with an earlier photo, and the price is certain: nothing left to ask
                if (suggestion.confirmed && state.line.verified) keep(i, suggestion.product)
            }
        }
    }

    /** The user compared the price with the photo. */
    fun confirmPrice(index: Int) = change(index) { it.copy(priceChecked = true) }

    fun skip(index: Int) = change(index) { it.copy(skipped = true, choosing = false) }

    fun unskip(index: Int) = change(index) { it.copy(skipped = false) }

    /** Opens the choice of a product, and looks for it at the shops. */
    fun chooseProduct(index: Int) {
        change(index) { it.copy(choosing = true) }
        if (lines.getOrNull(index)?.found == null) search(index)
    }

    fun setQuery(index: Int, query: String) = change(index) { it.copy(query = query) }

    fun search(index: Int) {
        val shop = chain ?: return
        val state = lines.getOrNull(index) ?: return
        val query = state.query.trim()
        if (query.isEmpty() || state.searching) return
        change(index) { it.copy(searching = true, error = null) }
        val asked = photo
        scope.launch {
            val result = runCatching { find(shop, state.line, query) }
            (result.exceptionOrNull() as? CancellationException)?.let { throw it }
            if (photo !== asked) return@launch
            change(index) { it.copy(searching = false, found = result.getOrNull() ?: it.found, error = result.exceptionOrNull()?.let { e -> e.message ?: "Fehler" }) }
        }
    }

    /** [product] null: none fits, take the printed name. */
    fun choose(index: Int, product: Product?) {
        val asked = photo
        scope.launch { if (photo === asked) keep(index, product) }
    }

    private suspend fun keep(index: Int, product: Product?) {
        val shop = chain ?: return
        val on = day ?: return
        val state = lines.getOrNull(index)?.takeIf { it.priceChecked && isReady } ?: return
        val offer = attempt { remember(shop, on, kind, state.line, product) }
        if (offer != null) changed = true
        change(index) { if (offer == null) it.copy(error = "Der Preis konnte nicht gespeichert werden.") else it.copy(remembered = offer, choosing = false, skipped = false, error = null) }
    }

    /** Wrong product after all. */
    fun undo(index: Int) {
        val offer = lines.getOrNull(index)?.remembered ?: return
        scope.launch {
            attempt { forget(offer.product.key) }
            changed = true
            change(index) { it.copy(remembered = null, suggestion = null) }
        }
    }

    /** From the list of all prices that came from photos. */
    fun delete(productKey: ProductKey) {
        scope.launch {
            attempt { forget(productKey) }
            changed = true
        }
    }

    private fun change(index: Int, update: (PhotoLineState) -> PhotoLineState) {
        lines = lines.mapIndexed { i, state -> if (i == index) update(state) else state }
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}

/** The basket tab: the only chain to show, and the products whose card is open. */
internal class BasketModel {
    var chain by mutableStateOf<String?>(null)
    var open by mutableStateOf(emptySet<String>())
        private set

    fun toggle(productKey: String) {
        open = if (productKey in open) open - productKey else open + productKey
    }
}

internal sealed interface BasketCompareState {
    data object None : BasketCompareState
    data class Running(val done: Int, val total: Int) : BasketCompareState
    data class Done(val comparison: BasketComparison) : BasketCompareState
    data class Failed(val message: String) : BasketCompareState
}

/** "Günstigsten Markt für den Korb finden" in the basket tab. */
internal class BasketCompareModel(
    private val scope: CoroutineScope,
    private val basketOffers: suspend () -> List<Offer>,
    private val compareBasket: suspend (List<Offer>, (Int, Int) -> Unit) -> BasketComparison,
) {
    private var state by mutableStateOf<BasketCompareState>(BasketCompareState.None)
    private var job: Job? = null

    /**
     * The result only counts for the products it was made for: after adding or removing one it's gone. Other
     * quantities are worked out from the same shop answers.
     */
    fun stateFor(rows: List<BasketRow>): BasketCompareState {
        val s = state
        if (s !is BasketCompareState.Done) return s
        val priced = rows.filter { it.priceCents != null }.mapTo(HashSet()) { it.productKey }
        if (s.comparison.items.mapTo(HashSet()) { it.key.asString() } != priced) return BasketCompareState.None
        return BasketCompareState.Done(s.comparison.withCounts(rows.associate { it.productKey to it.count }))
    }

    fun start(items: Int) {
        if (state is BasketCompareState.Running) return
        state = BasketCompareState.Running(0, items)
        job = scope.launch {
            state = try {
                BasketCompareState.Done(compareBasket(basketOffers()) { done, total -> state = BasketCompareState.Running(done, total) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                BasketCompareState.Failed(e.message ?: "Fehler")
            }
        }
    }

    fun close() {
        job?.cancel()
        state = BasketCompareState.None
    }
}

/** The sales tab: which brand is shown, choosing brands, and a check the user started. */
internal class SalesModel(
    private val scope: CoroutineScope,
    private val check: suspend (force: Boolean, onProgress: (Int, Int) -> Unit) -> SalesReport,
) {
    /** [at.koerb.sales.SaleLine.key] of the only brand to show, or null for all. */
    var filter by mutableStateOf<String?>(null)
    var choosing by mutableStateOf(false)
        private set

    /** Brands done and brands to do, while a check runs. */
    var progress by mutableStateOf<Pair<Int, Int>?>(null)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var listState by mutableStateOf(LazyListState())
        private set

    fun show(lineKey: String?) {
        filter = lineKey
        listState = LazyListState() // from the top
    }

    fun choose() {
        choosing = true
        message = null
    }

    /** Closes the choice and looks through the brands that were added. */
    fun chosen() {
        choosing = false
        start(force = false)
    }

    /** "Jetzt prüfen" */
    fun checkNow() = start(force = true)

    private fun start(force: Boolean) {
        if (progress != null) return
        progress = 0 to 0
        message = null
        scope.launch {
            try {
                val report = check(force) { done, total -> progress = done to total }
                if (force && report.checked == 0 && report.failed.isEmpty()) message = "Gerade erst geprüft. In ein paar Minuten geht es wieder."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "Fehler: ${e.message ?: "unbekannt"}"
            } finally {
                progress = null
            }
        }
    }
}
