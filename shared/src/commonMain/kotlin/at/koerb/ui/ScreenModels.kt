package at.koerb.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.koerb.ChainSearchResult
import at.koerb.compare.BasketComparison
import at.koerb.compare.OwnPrice
import at.koerb.compare.ProductComparison
import at.koerb.compare.ResultOrder
import at.koerb.compare.SearchTerms
import at.koerb.compare.closedAtFirst
import at.koerb.compare.withOwn
import at.koerb.data.BasketRow
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product
import at.koerb.sales.SalesReport
import at.koerb.scan.ScanComparison
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

// State that must outlive its screen: switching tabs, rotating the phone or leaving the app with the back gesture
// throws the screen away. AppContainer keeps these models for as long as the app's process lives.

internal sealed interface SearchState {
    data object Idle : SearchState
    data object Loading : SearchState
    data class Results(val results: List<ChainSearchResult>) : SearchState
    data class Comparison(val comparison: ScanComparison) : SearchState
    data class Compare(val comparison: ProductComparison) : SearchState
    data class Failed(val message: String) : SearchState
}

/** The search tab: query, results (with their scroll position) and the comparison opened from them. */
internal class SearchModel(
    private val scope: CoroutineScope,
    private val searchAll: suspend (String) -> List<ChainSearchResult>,
    private val compareOffer: suspend (Offer) -> ProductComparison,
    /** Stores the user's own price for a product, or deletes it (null); returns all own prices. */
    private val storeOwnPrice: suspend (Product, Cents?) -> List<Offer>,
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

    private var lastResults: SearchState.Results? = null
    private var lastQuery = ""
    private var job: Job? = null

    val canSearch: Boolean get() = query.isNotBlank() && state != SearchState.Loading

    /** There is something to go back to inside the tab: from a comparison, an error or a running request. */
    val canGoBack: Boolean get() = state != SearchState.Idle && state !is SearchState.Results

    fun submit() {
        if (!canSearch) return
        showAll = emptySet()
        val asked = query.trim()
        run {
            SearchState.Results(searchAll(asked)).also {
                lastQuery = asked
                lastResults = it
                collapsed = it.results.closedAtFirst()
                listState = LazyListState()
            }
        }
    }

    fun compare(offer: Offer) = run { SearchState.Compare(compareOffer(offer)) }

    /** From the open comparison: what the product costs at [chain], or null to delete that price. Asks no shop. */
    fun setOwnPrice(chain: Chain, price: Cents?) {
        val shown = (state as? SearchState.Compare)?.comparison ?: return
        val like = shown.chains.firstOrNull { it.chain == chain }?.own?.offer?.product ?: shown.reference.product
        val product = OwnPrice.product(chain, like)
        scope.launch {
            val own = storeOwnPrice(product, price)
            lastResults = lastResults?.let { last -> SearchState.Results(last.results.map { it.withOwn(own, SearchTerms(lastQuery)) }) }
            collapsed = collapsed - chain
            val now = (state as? SearchState.Compare)?.comparison
            when {
                now == null -> if (state is SearchState.Results) lastResults?.let { state = it }
                price == null && now.reference.product.key == product.key -> back() // nothing left to compare with
                else -> state = SearchState.Compare(now.withOwnPrice(chain, own.firstOrNull { it.product.key == product.key }))
            }
        }
    }

    fun scanned(code: String) = run { SearchState.Comparison(compareBarcode(code)) }

    /** To the last results, stopping whatever is loading. */
    fun back() {
        job?.cancel()
        state = lastResults ?: SearchState.Idle
    }

    /** Results from another Bundesland or store don't count any more; the query stays. */
    fun forgetResults() {
        lastResults = null
        back()
    }

    fun toggleCollapsed(chain: Chain) {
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

    private fun run(block: suspend () -> SearchState) {
        job?.cancel()
        state = SearchState.Loading
        job = scope.launch {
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
