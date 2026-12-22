package at.koerb

import at.koerb.data.KoerbRepository
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.RegionContext
import at.koerb.refresh.BasketRefresher
import at.koerb.sources.CachedSource
import at.koerb.sources.ChainSource
import at.koerb.sources.RefreshResult
import at.koerb.sources.ShopPausedException
import at.koerb.sources.createHttpClient
import at.koerb.sources.shopErrorText
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private class TestClock(var now: Instant = Instant.parse("2026-12-22T15:43:00Z")) : Clock {
    override fun now() = now
}

/** A shop that answers every search with the same products, or with an HTTP error. */
private class FakeShop(override val chain: Chain, private val products: List<Pair<String, Long>>) : ChainSource {
    var requests = 0
    var status = HttpStatusCode.OK
    var retryAfter: String? = null
    private val http = createHttpClient(MockEngine {
        respond("", status, retryAfter?.let { headersOf(HttpHeaders.RetryAfter, it) } ?: headersOf())
    })

    fun offers() = products.map { (id, cents) -> Offer(Product(ProductKey(chain, id), "Produkt $id", null, null, null), PriceScope.National, Cents(cents)) }

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> {
        requests++
        http.get("https://shop.test/search")
        return offers()
    }
}

class CachedSourceTest {
    private val clock = TestClock()
    private val shop = FakeShop(Chain.DM, listOf("1" to 155, "2" to 199, "3" to 299))
    private val source = CachedSource(shop, clock)
    private val wien = RegionContext(Bundesland.WIEN)

    @Test fun answersARepeatedSearchFromMemory() = runTest {
        assertEquals(3, source.search("Milch", wien, 30).size)
        assertEquals(3, source.search(" milch ", wien, 30).size)
        assertEquals(1, shop.requests)

        source.search("milch", RegionContext(Bundesland.TIROL), 30) // other prices possible: asks again
        assertEquals(2, shop.requests)
        clock.now += 11.minutes
        source.search("milch", wien, 30)
        assertEquals(3, shop.requests)
    }

    @Test fun priceChecksAlwaysAskTheShop() = runTest {
        source.search("Produkt 1", wien, 50)
        val result = source.refresh(shop.offers().take(1).map { it.product }, wien)
        assertIs<RefreshResult.Found>(result.values.single())
        assertEquals(2, shop.requests)
    }

    @Test fun leavesTheShopAloneAfterARefusal() = runTest {
        shop.status = HttpStatusCode.TooManyRequests
        assertFailsWith<Exception> { source.search("milch", wien, 30) }
        val paused = assertFailsWith<ShopPausedException> { source.search("butter", wien, 30) }
        assertEquals("zu viele Anfragen, Körb fragt erst ab 16:49 wieder", shopErrorText(paused)) // 5 minutes, next full minute
        assertFailsWith<ShopPausedException> { source.refresh(shop.offers().map { it.product }, wien) }
        assertEquals(1, shop.requests)

        clock.now += 6.minutes
        shop.status = HttpStatusCode.OK
        assertEquals(3, source.search("milch", wien, 30).size)
        assertEquals(2, shop.requests)
    }

    @Test fun honoursRetryAfterButNotServerErrors() = runTest {
        shop.status = HttpStatusCode.TooManyRequests
        shop.retryAfter = "1200"
        assertFailsWith<Exception> { source.search("milch", wien, 30) }
        clock.now += 19.minutes
        assertFailsWith<ShopPausedException> { source.search("milch", wien, 30) }
        clock.now += 2.minutes
        shop.status = HttpStatusCode.InternalServerError // a broken server isn't a refusal: no pause
        shop.retryAfter = null
        repeat(2) { assertFailsWith<Exception> { source.search("milch", wien, 30) } }
        assertEquals(3, shop.requests)
    }

    @Test fun aRefusedCheckStopsAfterTheFirstProduct() = runTest {
        shop.status = HttpStatusCode.Forbidden
        val results = source.refresh(shop.offers().map { it.product }, wien)
        assertEquals(1, shop.requests) // not one request per product
        assertEquals(3, results.values.count { it is RefreshResult.Failed })
        assertFailsWith<ShopPausedException> { source.search("milch", wien, 30) }
    }
}

class RefreshProblemsTest {
    private val clock = TestClock()
    private val repository = KoerbRepository(FakeDao(), clock)

    @Test fun aShopThatDidNotAnswerIsRememberedUntilItDoes() = runTest {
        val dm = FakeShop(Chain.DM, listOf("1" to 155))
        val billa = FakeShop(Chain.BILLA, listOf("9" to 132))
        repository.addToBasket(dm.offers().single())
        repository.addToBasket(billa.offers().single())
        val refresher = BasketRefresher(repository, listOf(dm, billa).associateBy { it.chain }, clock = clock)
        assertNull(repository.observeRefreshProblems().first())

        clock.now += 60.minutes
        dm.status = HttpStatusCode.TooManyRequests
        refresher.refresh()
        val problems = assertNotNull(repository.observeRefreshProblems().first())
        val rows = repository.observeBasket().first().associateBy { it.chain }
        assertEquals("zu viele Anfragen, später nochmal versuchen", problems.reasonFor(rows.getValue("DM")))
        assertNull(problems.reasonFor(rows.getValue("BILLA"))) // checked fine

        clock.now += 60.minutes
        dm.status = HttpStatusCode.OK
        refresher.refresh()
        assertNull(repository.observeRefreshProblems().first())
    }

    @Test fun aProductAddedAfterTheFailedCheckIsUpToDate() = runTest {
        repository.setRefreshProblems(clock.now, mapOf(Chain.DM to "keine Verbindung"))
        clock.now += 1.minutes
        repository.addToBasket(FakeShop(Chain.DM, listOf("1" to 155)).offers().single())
        assertNull(repository.observeRefreshProblems().first()!!.reasonFor(repository.observeBasket().first().single()))
    }
}
