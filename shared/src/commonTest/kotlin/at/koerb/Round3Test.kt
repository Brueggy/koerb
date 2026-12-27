package at.koerb

import at.koerb.compare.ProductComparison
import at.koerb.compare.ResultOrder
import at.koerb.compare.cheapestFirst
import at.koerb.compare.closedAtFirst
import at.koerb.history.PricePoint
import at.koerb.history.PriceStatistics
import at.koerb.model.BaseUnit
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.scan.ScanComparison
import at.koerb.ui.BasketModel
import at.koerb.ui.SearchModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** Sorting search results by price, and the one line a closed basket card shows. */
class Round3Test {
    private fun offer(chain: Chain, name: String, cents: Long, size: Quantity? = null, promo: String? = null, available: Boolean = true) =
        Offer(Product(ProductKey(chain, name), name, quantity = size), PriceScope.National, Cents(cents), promoText = promo, available = available)

    private fun ml(amount: Int) = Quantity(amount.toDouble(), BaseUnit.MILLILITER)
    private fun g(amount: Int) = Quantity(amount.toDouble(), BaseUnit.GRAM)

    private val results = listOf(
        ChainSearchResult(Chain.BILLA, listOf(offer(Chain.BILLA, "0,5 l", 99, ml(500)), offer(Chain.BILLA, "1,5 l", 189, ml(1500)))),
        ChainSearchResult(Chain.SPAR, listOf(offer(Chain.SPAR, "1 l", 199, ml(1000), promo = "1+1 gratis"), offer(Chain.SPAR, "Pulver", 50, g(100)))),
        ChainSearchResult(Chain.LIDL, listOf(offer(Chain.LIDL, "ab Montag", 10, ml(500), available = false))),
        ChainSearchResult(Chain.PENNY, emptyList(), similar = listOf(offer(Chain.PENNY, "ähnlich", 5, ml(500)))),
        ChainSearchResult(Chain.HOFER, emptyList(), error = "keine Antwort"),
        ChainSearchResult(Chain.DM, listOf(offer(Chain.DM, "ohne Größe", 120))),
    )

    private fun names(order: ResultOrder, hidden: Set<Chain> = emptySet()) =
        results.cheapestFirst(order, hidden).groups.map { group -> group.title to group.offers.map { it.product.name } }

    @Test fun byPriceAcrossAllChains() {
        // 1+1 counts with € 1,00 each; what can't be bought yet comes last; similar hits don't compete
        assertEquals(
            listOf(null to listOf("Pulver", "0,5 l", "1 l", "ohne Größe", "1,5 l", "ab Montag"), "Kein genauer Treffer, aber ähnlich" to listOf("ähnlich")),
            names(ResultOrder.PRICE),
        )
        assertEquals(mapOf(Chain.HOFER to "keine Antwort"), results.cheapestFirst(ResultOrder.PRICE).failed)
        assertEquals(listOf(null to listOf("Pulver", "1 l", "ohne Größe", "ab Montag")), names(ResultOrder.PRICE, hidden = setOf(Chain.BILLA, Chain.PENNY)))
        assertTrue(emptyList<ChainSearchResult>().cheapestFirst(ResultOrder.PRICE).groups.isEmpty())
    }

    @Test fun byUnitPriceNeverMixesLitresAndKilos() {
        assertEquals(
            listOf(
                "Preis je l" to listOf("1 l", "1,5 l", "0,5 l", "ab Montag"),
                "Preis je kg" to listOf("Pulver"),
                "Ohne Grundpreis" to listOf("ohne Größe"),
                "Kein genauer Treffer, aber ähnlich" to listOf("ähnlich"),
            ),
            names(ResultOrder.UNIT_PRICE),
        )
        // one basis for everything: no title needed
        assertEquals(listOf(null to listOf("1,5 l", "0,5 l")), results.take(1).cheapestFirst(ResultOrder.UNIT_PRICE).groups.map { it.title to it.offers.map { o -> o.product.name } })
    }

    @Test fun similarProductsStayClosedNextToARealHit() {
        assertEquals(setOf(Chain.PENNY), results.closedAtFirst()) // not HOFER, which has nothing to open
        assertEquals(emptySet(), results.filter { it.offers.isEmpty() }.closedAtFirst()) // similar is the best there is
        assertEquals(emptySet(), emptyList<ChainSearchResult>().closedAtFirst())
    }

    @Test fun shopsThatListOnlyAPartSaySo() {
        assertEquals(setOf(Chain.HOFER, Chain.LIDL, Chain.PENNY, Chain.SUTTERLUETY), Chain.entries.filter { it.rangeNote != null }.toSet())
    }

    @Test fun theOrderStaysAndStartsAtTheTop() = runTest {
        val model = SearchModel(this, { _, _ -> emptyList() }, { ProductComparison(it, emptyList()) }, { ScanComparison(it, null, emptyList()) })
        val before = model.listState
        model.sortBy(ResultOrder.MATCH)
        assertTrue(before === model.listState) // nothing changed
        model.sortBy(ResultOrder.PRICE)
        assertFalse(before === model.listState)
        model.query = "milch"
        model.submit()
        assertEquals(ResultOrder.PRICE, model.order)
    }

    @Test fun aBasketCardOpensAndCloses() {
        val model = BasketModel()
        model.toggle("BILLA:1")
        model.toggle("SPAR:2")
        model.toggle("BILLA:1")
        assertEquals(setOf("SPAR:2"), model.open)
    }

    @Test fun headlineOfAPrice() {
        val now = Instant.parse("2026-12-23T08:00:00Z")
        fun headline(vararg points: Pair<Int, Long>) =
            PriceStatistics.compute(points.map { (daysAgo, cents) -> PricePoint(now - daysAgo.days, Cents(cents)) }, now).headline
        assertNull(headline())
        assertNull(headline(400 to 199)) // never changed
        assertEquals("⬇ Tiefstpreis seit einem Jahr" to true, headline(400 to 199, 2 to 149)?.let { it.text to it.cheaper })
        assertEquals("+0,30 € seit einer Woche" to false, headline(400 to 199, 2 to 229)?.let { it.text to it.cheaper })
        assertEquals("⬇ Tiefstpreis seit einem Monat", headline(400 to 149, 300 to 199, 20 to 149)?.text)
        // same as a week ago, cheaper than a month ago, but it was that cheap once in between
        assertEquals("−0,50 € seit einem Monat" to true, headline(400 to 199, 25 to 149, 22 to 199, 20 to 149)?.let { it.text to it.cheaper })
    }
}
