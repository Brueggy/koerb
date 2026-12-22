package at.koerb

import at.koerb.alerts.AlertChoice
import at.koerb.alerts.AlertMode
import at.koerb.data.KoerbRepository
import at.koerb.data.lineTotal
import at.koerb.data.targetReached
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.sources.USER_AGENT
import at.koerb.sources.createImageClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class BasketTest {
    private val repository = KoerbRepository(FakeDao())
    private val milk = Offer(Product(ProductKey(Chain.BILLA, "1"), "Vollmilch"), PriceScope.National, Cents(150))
    private suspend fun row() = repository.observeBasket().first().single()

    @Test fun quantityStaysBetween1And99() = runTest {
        repository.addToBasket(milk)
        assertEquals(1, row().count)
        repository.changeCount("BILLA:1", -1)
        assertEquals(1, row().count)
        repeat(5) { repository.changeCount("BILLA:1", 1) }
        assertEquals(6, row().count)
        assertEquals(Cents(900), row().lineTotal)
        assertEquals(Cents(900), repository.observeBasketHistory().first().basket.currentTotal)
        repeat(120) { repository.changeCount("BILLA:1", 1) }
        assertEquals(99, row().count)
    }

    @Test fun lineTotalUsesTheDealItReaches() = runTest {
        repository.addToBasket(milk.copy(promoText = "1+1 gratis"))
        assertEquals(Cents(150), row().lineTotal)
        repeat(2) { repository.changeCount("BILLA:1", 1) }
        assertEquals(Cents(300), row().lineTotal) // 3 pieces: one pair and a single one
    }

    @Test fun undoBringsBackQuantityAndAlarm() = runTest {
        repository.addToBasket(milk)
        repeat(3) { repository.changeCount("BILLA:1", 1) }
        repository.setAlert("BILLA:1", AlertChoice(AlertMode.BELOW_TARGET, Cents(129)))
        val before = row()

        val removed = assertNotNull(repository.removeFromBasket("BILLA:1"))
        assertTrue(repository.observeBasket().first().isEmpty())
        repository.setMissCount("BILLA:1", 1) // a price check that was still running must not bring it back
        assertTrue(repository.observeBasket().first().isEmpty())
        repository.restoreToBasket(removed)
        assertEquals(before, row())
        assertNull(repository.removeFromBasket("SPAR:9")) // nothing to undo
    }

    @Test fun undoDoesNotOverwriteAProductAddedAgain() = runTest {
        repository.addToBasket(milk)
        repository.changeCount("BILLA:1", 4)
        val removed = repository.removeFromBasket("BILLA:1")!!
        repository.addToBasket(milk)
        repository.restoreToBasket(removed)
        assertEquals(1, row().count)
    }

    @Test fun addingAgainKeepsQuantityAndAlarm() = runTest {
        repository.addToBasket(milk)
        repository.changeCount("BILLA:1", 1)
        repository.setAlert("BILLA:1", AlertChoice(AlertMode.DROPS_ONLY, Cents(129)))
        repository.addToBasket(milk.copy(price = Cents(125)))
        assertEquals(2, row().count)
        assertEquals("DROPS_ONLY", row().alertMode)
        assertEquals(Cents(125).value, row().priceCents)
        assertTrue(row().targetReached)
        repository.setAlert("BILLA:1", AlertChoice(AlertMode.ANY_CHANGE, null))
        assertFalse(row().targetReached)
    }
}

class ImageClientTest {
    private var now = Instant.parse("2026-12-22T18:00:00Z")
    private val clock = object : Clock { override fun now() = this@ImageClientTest.now }

    @Test fun leavesAPictureServerAloneAfterARefusal() = runTest {
        val asked = mutableListOf<String>()
        var status = HttpStatusCode.Forbidden
        val client = createImageClient(MockEngine { request ->
            asked += request.url.host
            assertEquals(USER_AGENT, request.headers[HttpHeaders.UserAgent])
            respond("", if (request.url.host == "a.test") status else HttpStatusCode.OK)
        }, clock)
        client.get("https://a.test/1.png")
        assertFailsWith<Exception> { client.get("https://a.test/2.png") }
        client.get("https://b.test/1.png") // other servers go on
        assertEquals(listOf("a.test", "b.test"), asked)
        now += 61.minutes
        status = HttpStatusCode.OK
        assertEquals(HttpStatusCode.OK, client.get("https://a.test/2.png").status)
    }

    @Test fun loadsAtMostTwoPicturesAtATimePerServer() = runTest {
        var running = 0
        var most = 0
        // on the test's own thread: the mock engine uses several by default, and then these counters drift
        val engine = MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                running++
                most = maxOf(most, running)
                delay(50)
                running--
                respond("")
            }
        })
        val client = createImageClient(engine, clock)
        (1..8).map { async { client.get("https://a.test/$it.png") } }.awaitAll()
        assertEquals(2, most)
    }
}
