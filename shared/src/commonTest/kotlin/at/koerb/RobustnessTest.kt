package at.koerb

import at.koerb.compare.ProductComparison
import at.koerb.data.KoerbRepository
import at.koerb.model.BaseUnit
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.model.QuantityParser
import at.koerb.model.RegionContext
import at.koerb.refresh.BasketRefresher
import at.koerb.refresh.RefreshPolicy
import at.koerb.scan.ChainComparison
import at.koerb.scan.Match
import at.koerb.scan.ReferenceProduct
import at.koerb.scan.ScanComparison
import at.koerb.scan.barcodeIn
import at.koerb.sources.CachedSource
import at.koerb.sources.ChainSource
import at.koerb.sources.PoliteGate
import at.koerb.ui.SearchModel
import at.koerb.ui.SearchState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private class SetClock(var now: Instant = Instant.parse("2026-12-27T07:15:00Z")) : Clock {
    override fun now() = now
}

/** What the user notices when a shop is slow or fails, the phone's clock jumps, or the scanner doesn't open. */
@OptIn(ExperimentalCoroutinesApi::class)
class RobustnessTest {
    private val clock = SetClock()
    private val wien = RegionContext(Bundesland.WIEN)

    private fun offer(chain: Chain, id: String, name: String = "Vollmilch $id", cents: Long = 159, size: String? = null, promo: String? = null) =
        Offer(Product(ProductKey(chain, id), name, null, size?.let(QuantityParser::parse)), PriceScope.National, Cents(cents), promoText = promo)

    private inner class Shop(override val chain: Chain, vararg ids: String) : ChainSource {
        val offers = ids.map { offer(chain, it) }
        val asked = mutableListOf<String>()
        val broken = mutableSetOf<String>()
        var wait: suspend () -> Unit = {}
        override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> {
            asked += query
            wait()
            if (query in broken) error("kaputt")
            return offers.filter { it.product.name.contains(query, ignoreCase = true) }
        }
    }

    // --- amounts ---

    @Test fun computedAmountsHaveNoTail() {
        assertEquals("600 ml", QuantityParser.parse("Apfelsaft 3 x 0,2 l")?.label())
        assertEquals("300 ml", QuantityParser.parse("3 x 0,1 l")?.label())
        assertEquals(QuantityParser.parse("600 ml"), QuantityParser.parse("3 x 0,2 l"))
        assertEquals("600 ml", Quantity(600.0000000000001, BaseUnit.MILLILITER).label()) // as an earlier version stored it
        assertEquals("1,98 l", QuantityParser.parse("6 x 0,33 l")?.label())
        assertEquals("337,5 g", QuantityParser.parse("337,5 g")?.label())
    }

    // --- the phone's clock is set back ---

    @Test fun aClockSetBackDoesNotStopTheRequests() = runTest {
        val gate = PoliteGate(1.seconds, clock)
        gate.pass { }
        clock.now -= 3.days
        gate.pass { }
        assertTrue(currentTime <= 1_000, "waited $currentTime ms")
    }

    @Test fun aClockSetBackDoesNotStopTheDailyCheck() = runTest {
        assertTrue(RefreshPolicy.isRefreshDue(clock.now + 5.days, clock.now))
        assertFalse(RefreshPolicy.isRefreshDue(clock.now - 1.minutes, clock.now))

        val repository = KoerbRepository(FakeDao(), clock)
        repository.addToBasket(offer(Chain.BILLA, "1"))
        repository.markHistoryAttempt(error = null)
        assertFalse(repository.isHistoryImportDue())
        clock.now -= 5.days
        assertTrue(repository.isHistoryImportDue())
    }

    // --- the basket check ---

    private suspend fun basketOf(vararg shops: Shop) = KoerbRepository(FakeDao(), clock).also { repository -> shops.forEach { shop -> shop.offers.forEach { repository.addToBasket(it) } } }

    @Test fun aSecondAttemptOnlyAsksForWhatHadNoAnswer() = runTest {
        val billa = Shop(Chain.BILLA, "1", "2")
        val spar = Shop(Chain.SPAR, "3", "4")
        val repository = basketOf(billa, spar)
        val refresher = BasketRefresher(repository, listOf(billa, spar).associateBy { it.chain }, clock = clock)
        spar.broken += "Vollmilch 4"
        clock.now += 1.hours
        val first = refresher.refresh()
        assertTrue(first.shouldRetry) // the other shops did answer
        assertEquals(3, first.checked)

        listOf(billa, spar).forEach { it.asked.clear() }
        spar.broken.clear()
        clock.now += 1.minutes
        val second = refresher.refresh(onlyFailed = true)
        assertFalse(second.shouldRetry)
        assertEquals(emptyList(), billa.asked)
        assertEquals(listOf("Vollmilch 4"), spar.asked)
        assertNull(repository.observeRefreshProblems().first())
    }

    @Test fun aSecondAttemptAfterARestartAsksTheShopsThatFailed() = runTest {
        val billa = Shop(Chain.BILLA, "1")
        val spar = Shop(Chain.SPAR, "3")
        val repository = basketOf(billa, spar)
        val sources = listOf(billa, spar).associateBy { it.chain }
        spar.broken += "Vollmilch 3"
        clock.now += 1.hours
        BasketRefresher(repository, sources, clock = clock).refresh()
        listOf(billa, spar).forEach { it.asked.clear() }
        BasketRefresher(repository, sources, clock = clock).refresh(onlyFailed = true)
        assertEquals(0 to 1, billa.asked.size to spar.asked.size)
    }

    @Test fun theShopsAreCheckedSideBySide() = runTest {
        val slow = Shop(Chain.BILLA, "1").apply { wait = { kotlinx.coroutines.delay(10_000) } }
        val slowToo = Shop(Chain.SPAR, "2").apply { wait = { kotlinx.coroutines.delay(10_000) } }
        val refresher = BasketRefresher(basketOf(slow, slowToo), listOf(slow, slowToo).associateBy { it.chain }, clock = clock)
        val check = async { refresher.refresh() }
        runCurrent()
        assertTrue(refresher.isRunning.value)
        assertEquals(2, check.await().checked)
        assertFalse(refresher.isRunning.value)
        assertEquals(10_000, currentTime)
    }

    @Test fun aSearchNeedNotWaitForTheWholeCheck() = runTest {
        val shop = Shop(Chain.BILLA, *Array(20) { "$it" })
        val source = CachedSource(shop, clock)
        shop.wait = { kotlinx.coroutines.delay(1_000) }
        val check = launch { source.refresh(shop.offers.map { it.product }, wien) }
        runCurrent()
        source.search("butter", wien, 30)
        assertTrue(check.isActive)
        assertTrue(currentTime < 3_000, "waited $currentTime ms")
        check.join()
    }

    // --- searching ---

    @Test fun everyShopIsShownAsSoonAsItAnswers() = runTest {
        val slow = CompletableDeferred<Unit>()
        val billa = Shop(Chain.BILLA, "1")
        val spar = Shop(Chain.SPAR, "2").apply { wait = { slow.await() } }
        val service = SearchService(listOf(billa, spar).associateBy { it.chain }, KoerbRepository(FakeDao(), clock))
        val seen = mutableListOf<Pair<List<Chain>, Boolean>>()
        val all = async { service.search("vollmilch") { results, waiting -> seen += results.filter { it.offers.isNotEmpty() }.map { it.chain } to (Chain.SPAR in waiting) } }
        runCurrent()
        assertEquals(listOf(Chain.BILLA) to true, seen.last())
        slow.complete(Unit)
        assertEquals(listOf(Chain.BILLA, Chain.SPAR), all.await().filter { it.offers.isNotEmpty() }.map { it.chain }) // in their usual order
        assertTrue(seen.all { it.second }) // the last answer comes as the result
    }

    /** A model whose search first tells about BILLA and then waits for the rest. */
    private inner class Slow(scope: TestScope) {
        val billa = ChainSearchResult(Chain.BILLA, listOf(offer(Chain.BILLA, "1")))
        val spar = ChainSearchResult(Chain.SPAR, emptyList(), similar = listOf(offer(Chain.SPAR, "2")))
        val rest = CompletableDeferred<Unit>()
        val model = SearchModel(
            scope,
            searchAll = { _, onUpdate ->
                onUpdate(listOf(ChainSearchResult(Chain.DM, emptyList())), setOf(Chain.BILLA, Chain.SPAR))
                onUpdate(listOf(billa), setOf(Chain.SPAR))
                rest.await()
                listOf(billa, spar)
            },
            compareOffer = { ProductComparison(it, emptyList()) },
            compareBarcode = { ScanComparison(it, null, emptyList()) },
        )
    }

    @Test fun aComparisonDoesNotEndTheSearch() = runTest {
        val slow = Slow(this)
        val model = slow.model
        model.query = "vollmilch"
        model.submit()
        runCurrent()
        assertEquals(SearchState.Results(listOf(slow.billa), setOf(Chain.SPAR)), model.state)
        val list = model.listState
        model.toggleCollapsed(Chain.BILLA)

        model.compare(slow.billa.offers.single())
        runCurrent()
        slow.rest.complete(Unit)
        runCurrent()
        assertIs<SearchState.Compare>(model.state) // the late shop doesn't close it
        model.back()
        assertEquals(SearchState.Results(listOf(slow.billa, slow.spar)), model.state)
        assertTrue(list === model.listState) // nobody is thrown back to the top
        assertEquals(setOf(Chain.BILLA, Chain.SPAR), model.collapsed) // closed by hand, and only similar ones
    }

    @Test fun anotherBundeslandEndsARunningSearch() = runTest {
        val slow = Slow(this)
        slow.model.query = "vollmilch"
        slow.model.submit()
        runCurrent()
        slow.model.forgetResults()
        slow.rest.complete(Unit)
        runCurrent()
        assertEquals(SearchState.Idle, slow.model.state)
    }

    // --- barcodes ---

    @Test fun aTypedBarcodeIsLookedUp() = runTest {
        assertEquals("3017620422003", barcodeIn("3017620422003"))
        assertEquals("3017620422003", barcodeIn("3 017620 422003"))
        assertEquals("96385074", barcodeIn("96385074"))
        assertEquals("036000291452", barcodeIn("036000291452"))
        listOf("3017620422004", "milch", "12345", "1,5 l", "").forEach { assertNull(barcodeIn(it), it) }

        val model = Slow(this).model
        model.query = "3017620422003"
        model.submit()
        runCurrent()
        assertEquals("3017620422003", assertIs<SearchState.Comparison>(model.state).comparison.gtin)
    }

    @Test fun aMissingScannerIsNotSilent() = runTest {
        val model = Slow(this).model
        model.scan { error("Waiting for the Barcode UI module to be downloaded.") }
        runCurrent()
        assertTrue("Strichcode" in assertNotNull(model.hint))
        assertEquals(SearchState.Idle, model.state)
        model.scan { null } // cancelled
        runCurrent()
        assertNull(model.hint)
        model.scan { "96385074" }
        runCurrent()
        assertIs<SearchState.Comparison>(model.state)
    }

    @Test fun scansCountDealsAndTies() {
        val cola = ReferenceProduct("1", "Cola", quantity = Quantity(500.0, BaseUnit.MILLILITER))
        fun at(chain: Chain, cents: Long, size: String?, promo: String? = null) =
            ChainComparison(chain, Match(offer(chain, "1", "Cola", cents, size, promo), 0.9, sameGtin = false, sameSize = size == "500 ml"), emptyList(), null)
        fun winners(vararg chains: ChainComparison) = ScanComparison("1", cola, chains.toList()).winners
        assertEquals(setOf(Chain.SPAR), winners(at(Chain.BILLA, 129, "500 ml"), at(Chain.SPAR, 169, "500 ml", "1+1 gratis")))
        assertEquals(setOf(Chain.BILLA, Chain.SPAR), winners(at(Chain.BILLA, 129, "500 ml"), at(Chain.SPAR, 129, "500 ml")))
        // no Grundpreis everywhere: a smaller bottle doesn't win by its lower price
        assertEquals(setOf(Chain.BILLA), winners(at(Chain.BILLA, 129, "500 ml"), at(Chain.SPAR, 89, "250 ml"), at(Chain.HOFER, 149, null)))
        assertEquals(emptySet(), winners(at(Chain.BILLA, 129, "500 ml")))
    }
}
