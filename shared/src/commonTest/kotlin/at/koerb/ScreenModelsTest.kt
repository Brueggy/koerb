package at.koerb

import at.koerb.compare.BasketComparison
import at.koerb.compare.ProductComparison
import at.koerb.data.BasketRow
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.scan.ScanComparison
import at.koerb.ui.BasketCompareModel
import at.koerb.ui.BasketCompareState
import at.koerb.ui.SearchModel
import at.koerb.ui.SearchState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ScreenModelsTest {
    private val milk = Offer(Product(ProductKey(Chain.BILLA, "1"), "Vollmilch", "Clever", null, null), PriceScope.National, Cents(132))

    private fun TestScope.model(
        search: suspend (String) -> List<ChainSearchResult> = { listOf(ChainSearchResult(Chain.BILLA, listOf(milk))) },
        compare: suspend (Offer) -> ProductComparison = { ProductComparison(it, emptyList()) },
    ) = SearchModel(this, search, compare, { _, _ -> emptyList() }) { ScanComparison(it, null, emptyList()) }

    @Test fun backReturnsFromAComparisonToTheResults() = runTest {
        val model = model()
        assertFalse(model.canSearch) // nothing typed
        model.query = "vollmilch"
        model.submit()
        assertEquals(SearchState.Loading, model.state)
        runCurrent()
        val results = assertIs<SearchState.Results>(model.state)
        assertFalse(model.canGoBack) // from the results, back leaves the app
        val scrollPosition = model.listState

        model.compare(milk)
        runCurrent()
        assertIs<SearchState.Compare>(model.state)
        assertTrue(model.canGoBack)
        model.back()
        assertEquals(results, model.state)
        assertTrue(scrollPosition === model.listState) // same place in the list

        model.scanned("9000000000000")
        runCurrent()
        assertIs<SearchState.Comparison>(model.state)
        model.back()
        assertEquals(results, model.state)
    }

    @Test fun backStopsARunningRequest() = runTest {
        val answer = CompletableDeferred<ProductComparison>()
        val model = model(compare = { answer.await() })
        model.compare(milk)
        runCurrent()
        model.back()
        answer.complete(ProductComparison(milk, emptyList()))
        runCurrent()
        assertEquals(SearchState.Idle, model.state) // the late answer doesn't open the comparison
    }

    @Test fun aFailedSearchCanBeRepeated() = runTest {
        var fail = true
        val model = model(search = { if (fail) error("kaputt") else emptyList() })
        model.query = "milch"
        model.submit()
        runCurrent()
        assertEquals(SearchState.Failed("kaputt"), model.state)
        fail = false
        model.submit()
        runCurrent()
        assertIs<SearchState.Results>(model.state)
    }

    @Test fun everySearchDecidesAnewWhatIsClosed() = runTest {
        val similar = ChainSearchResult(Chain.SPAR, emptyList(), similar = listOf(milk))
        var answer = listOf(ChainSearchResult(Chain.BILLA, listOf(milk)), similar)
        val model = model(search = { answer })
        fun search() { model.query = "vollmilch"; model.submit(); runCurrent() }
        search()
        assertEquals(setOf(Chain.SPAR), model.collapsed)
        model.toggleCollapsed(Chain.SPAR)
        assertEquals(emptySet(), model.collapsed) // opened by hand
        search()
        assertEquals(setOf(Chain.SPAR), model.collapsed)
        answer = listOf(similar)
        search()
        assertEquals(emptySet(), model.collapsed)
    }

    @Test fun anotherBundeslandForgetsTheResults() = runTest {
        val model = model()
        model.query = "vollmilch"
        model.submit()
        runCurrent()
        model.compare(milk)
        runCurrent()
        model.forgetResults()
        assertEquals(SearchState.Idle, model.state)
        assertEquals("vollmilch", model.query)
    }

    @Test fun basketResultOnlyCountsForTheSameBasket() = runTest {
        var requests = 0
        val model = BasketCompareModel(this, { listOf(milk) }) { offers, _ -> requests++; BasketComparison(offers.map { it.product }, emptyList()) }
        fun row(key: String, cents: Long? = 132) = BasketRow(key, "x", "BILLA", null, null, "ANY_CHANGE", null, cents, null, null, true, null, null)
        model.start(1)
        assertEquals(BasketCompareState.Running(0, 1), model.stateFor(listOf(row("BILLA:1"))))
        runCurrent()
        assertIs<BasketCompareState.Done>(model.stateFor(listOf(row("BILLA:1"))))
        assertIs<BasketCompareState.Done>(model.stateFor(listOf(row("BILLA:1"), row("SPAR:2", cents = null)))) // never priced: wasn't compared
        assertEquals(BasketCompareState.None, model.stateFor(listOf(row("BILLA:1"), row("SPAR:2"))))
        val six = assertIs<BasketCompareState.Done>(model.stateFor(listOf(row("BILLA:1").copy(count = 6))))
        assertEquals(6, six.comparison.pieces) // another quantity needs no new requests
        assertEquals(1, requests)
    }
}
