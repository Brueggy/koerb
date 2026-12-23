package at.koerb

import at.koerb.compare.OwnPrice
import at.koerb.compare.PriceCompareService
import at.koerb.compare.ProductName
import at.koerb.compare.SameProduct
import at.koerb.compare.SearchTerms
import at.koerb.data.KoerbRepository
import at.koerb.data.isOwnPrice
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.QuantityParser
import at.koerb.model.RegionContext
import at.koerb.refresh.BasketRefresher
import at.koerb.sources.ChainSource
import at.koerb.sources.RefreshResult
import at.koerb.sources.SparSource
import at.koerb.ui.SearchModel
import at.koerb.ui.SearchState
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

private fun offer(chain: Chain, name: String, brand: String?, cents: Long, size: String? = "500 ml", promo: String? = null, available: Boolean = true) =
    Offer(Product(ProductKey(chain, "$name $size"), name, brand, size?.let(QuantityParser::parse)), PriceScope.National, Cents(cents), promoText = promo, available = available)

/** Answers each search from a list; everything else is "no hits". */
private class ListShop(override val chain: Chain, private val answers: Map<String, List<Offer>> = emptyMap()) : ChainSource {
    val asked = mutableListOf<String>()
    var down = false
    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> {
        asked += query
        if (down) error("down")
        return answers[query].orEmpty()
    }
}

/**
 * SPAR sells the white can as "Monster Energy" + "Energy Drink zero sugar". Names and addresses as SPAR has them on
 * 23.12.2026; the frame is that of the captured answers in SourcesAndScanTest.
 */
class SparWhiteCanTest {
    private fun hit(id: String, name1: String, name2: String?, slug: String) =
        """{"id":"AT$id","masterValues":{"productId":"$id","name1":"$name1",${name2?.let { "\"name2\":\"$it\"," }.orEmpty()}"name3":"0,5 L","slug":"$slug-p$id",
           "geoInformation":[{"market":"8999","geoValues":{"calculatedPrice":1.69,"basePrice":1.69,"comparisonPrice_price":3.38}}]}}"""

    private val cans = listOf(
        hit("2020005429284", "Monster Energy", "Ultra Violet zero sugar", "monster-energy-drink-ultra-violet"),
        hit("2020005440838", "Monster Energy", "Energy Drink zero sugar", "monster-energy-drink-ultra-white"),
        hit("2020005439061", "Monster", "Energy Drink", "monster-energy-drink"),
    )
    private val asked = mutableListOf<String>()
    private val http = HttpClient(MockEngine { request ->
        val query = request.url.parameters["query"].orEmpty()
        asked += query
        val hits = when (query) {
            "monster energy", "Monster Energy" -> cans
            "monster ultra" -> cans.take(1)
            else -> emptyList()
        }
        respond("""{"hits":[${hits.joinToString(",")}],"totalHits":${hits.size}}""")
    })

    @Test fun theAddressNamesTheCan() {
        val names = SparSource.parseSearchResponse("""{"hits":[${cans.joinToString(",")}]}""").map { it.product.name }
        assertEquals(listOf("Monster Energy Ultra Violet zero sugar", "Monster Energy Ultra White Energy Drink zero sugar", "Monster Energy Drink"), names)
    }

    @Test fun onlyNamesWithoutAKindAreCompleted() {
        fun name(brand: String, title: String?, address: String) = ProductName.completed(brand, title, address)
        assertEquals("Rieder Joy Limonade Limonade", name("Rieder", "Limonade Limonade", "joy"))
        assertEquals("Zwettler Export Lager Dose 5l", name("Zwettler", "Dose 5l", "zwettler-export-lager"))
        // addresses that are out of date or only repeat the kind of product
        assertEquals("Mezzo Mix zero", name("Mezzo Mix", "zero", "mezzo-mix-orange"))
        assertEquals("Fanta crimson cherry", name("Fanta", "crimson cherry", "fanta-apple-sour-cherry"))
        assertEquals("Storck Toffifee 24 Stück", name("Storck Toffifee", "24 Stück", "storck-toffifee-24-stuecke"))
        assertEquals("SPAR Fischstäbchen", name("SPAR", "Fischstäbchen", "spar-qualitaetsmarke-fischstaebchen-15-stueck"))
        assertEquals("Red Bull zero    0,25l Dose", name("Red Bull zero    0,25l Dose", null, "red-bull-energy-drink-zero-calories"))
    }

    @Test fun searchingForItFindsIt() = runTest {
        val service = SearchService(mapOf(Chain.SPAR to SparSource(http)), KoerbRepository(FakeDao()))
        val spar = service.search("monster ultra white").first { it.chain == Chain.SPAR }
        assertEquals(listOf("Monster Energy Ultra White Energy Drink zero sugar"), spar.offers.map { it.product.name })
        assertEquals(Cents(169), spar.offers.single().price)
        assertTrue(spar.similar.isEmpty())
        assertEquals(listOf("monster ultra white", "monster energy"), asked)
    }

    @Test fun inTheBasketItIsFoundAgainByItsBrand() = runTest {
        val can = SparSource.parseSearchResponse("""{"hits":[${cans[1]}]}""").single().product
        val result = SparSource(http).refresh(listOf(can), RegionContext(Bundesland.WIEN))[can.key]
        assertEquals(Cents(169), assertIs<RefreshResult.Found>(result).offer.price)
        assertEquals(listOf("Monster Energy Ultra White Energy Drink zero sugar", "Monster Energy"), asked)
        assertEquals(listOf("SPAR Vollmilch"), SparSource(http).refreshQueries(can.copy(name = "SPAR Vollmilch", brand = "SPAR"))) // the brand would find anything
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class OwnPriceTest {
    private class TestClock(var now: Instant = Instant.parse("2026-12-23T10:00:00Z")) : Clock {
        override fun now() = now
    }

    private val clock = TestClock()
    private val repository = KoerbRepository(FakeDao(), clock)
    private val white = offer(Chain.BILLA, "Monster Energy Ultra White", "Monster", 169)
    private val billa = ListShop(Chain.BILLA, mapOf("monster ultra white" to listOf(white), "Monster Ultra White" to listOf(white)))
    private val hofer = ListShop(Chain.HOFER)
    private val lidl = ListShop(Chain.LIDL)
    private val search = SearchService(listOf(billa, hofer, lidl).associateBy { it.chain }, repository)
    private val compare = PriceCompareService(search)

    @Test fun itIsFoundAndCompared() = runTest {
        repository.setOwnPrice(OwnPrice.product(Chain.HOFER, white.product), Cents(149))
        val hit = search.search("monster ultra white").first { it.chain == Chain.HOFER }.offers.single()
        assertEquals(Cents(149), hit.price)
        assertEquals(PriceScope.Own(LocalDate(2026, 12, 23)), hit.scope)
        assertEquals("eigener Preis vom 23.12.2026", hit.scope.label())
        assertTrue(search.search("vollmilch").all { it.offers.isEmpty() })

        val comparison = compare.compare(white)
        assertEquals(setOf(Chain.HOFER), comparison.winners)
        assertTrue(comparison.chains.first().isOwn && comparison.chains.first().match!!.certain)
        val basket = compare.compareBasket(listOf(white))
        assertEquals(Chain.HOFER, basket.cheapestComplete?.chain)
        assertEquals(1, basket.cheapestComplete?.entered)
        // opened from the own price: the other shops are compared with it
        val fromOwn = compare.compare(hit)
        assertEquals(listOf(Chain.HOFER, Chain.BILLA), fromOwn.chains.filter { it.match != null }.map { it.chain })
        assertTrue(fromOwn.chains.first().isOwn)
    }

    @Test fun anotherPriceReplacesItAndKeepsTheHistory() = runTest {
        val product = OwnPrice.product(Chain.HOFER, white.product)
        assertEquals(product, OwnPrice.product(Chain.HOFER, product)) // entering it from the own price means the same product
        assertEquals(Chain.LIDL, OwnPrice.product(Chain.LIDL, product).key.chain)
        repository.setOwnPrice(product, Cents(149))
        clock.now = Instant.parse("2026-12-30T10:00:00Z")
        repository.setOwnPrice(product, Cents(149)) // still the same: seen again
        assertEquals("eigener Preis vom 30.12.2026", repository.ownOffers().single().scope.label())
        repository.setOwnPrice(product, Cents(159))
        assertEquals(listOf(Cents(159)), repository.ownOffers().map { it.price })
        assertEquals(listOf(149L, 159L), repository.observeHistory(product.key.asString()).first().map { it.priceCents })
        repository.addToBasket(repository.ownOffers().single())
        repository.deleteOwnPrice(product.key)
        assertTrue(repository.ownOffers().isEmpty() && repository.basketSnapshot().isEmpty())
        repository.addToBasket(white)
        repository.deleteOwnPrice(white.product.key) // not an own price
        assertEquals(1, repository.basketSnapshot().size)
    }

    @Test fun theDailyCheckLeavesItAlone() = runTest {
        repository.setOwnPrice(OwnPrice.product(Chain.HOFER, white.product), Cents(149))
        repository.addToBasket(repository.ownOffers().single())
        val refresher = BasketRefresher(repository, listOf(billa, hofer, lidl).associateBy { it.chain }, clock = clock)
        repeat(3) { assertTrue(refresher.refresh().events.isEmpty()) }
        assertTrue(hofer.asked.isEmpty())
        val row = repository.observeBasket().first().single()
        assertTrue(row.isOwnPrice && row.available == true)
        assertNotNull(repository.lastSuccessfulRefresh()) // nothing to ask for is no failure
        assertTrue(repository.pendingHistoryTargets().isEmpty())
        hofer.down = true
        repository.addToBasket(offer(Chain.HOFER, "HOFER Milch", null, 99))
        clock.now = Instant.parse("2026-12-24T10:00:00Z")
        refresher.refresh()
        val problems = assertNotNull(repository.observeRefreshProblems().first())
        assertEquals(listOf(false, true), repository.observeBasket().first().sortedBy { !it.isOwnPrice }.map { problems.reasonFor(it) != null })
    }

    @Test fun theShopsOwnAnswerCountsFirst() {
        fun match(o: Offer) = SameProduct.find(white.product, listOf(o))
        val own = match(Offer(OwnPrice.product(Chain.LIDL, white.product), PriceScope.Own(), Cents(169)))
        val sure = match(offer(Chain.LIDL, "MONSTER Energy Ultra White", "MONSTER", 179))
        assertEquals(sure, OwnPrice.choose(sure, own))
        // this week's offer for all kinds beats the normal price, but not the other way round
        val sale = assertNotNull(match(offer(Chain.LIDL, "MONSTER Energy Drink versch. Sorten", "MONSTER", 84)))
        assertFalse(sale.certain)
        assertEquals(sale, OwnPrice.choose(sale, own))
        assertEquals(own, OwnPrice.choose(match(offer(Chain.LIDL, "MONSTER Energy Drink versch. Sorten", "MONSTER", 199)), own))
        assertEquals(own, OwnPrice.choose(match(offer(Chain.LIDL, "MONSTER Energy Ultra White", "MONSTER", 84, available = false)), own)) // starts next week
        assertEquals(own, OwnPrice.choose(match(offer(Chain.LIDL, "MONSTER Energy Ultra White", "MONSTER", 499, "4 l")), own))
        assertEquals(own, OwnPrice.choose(null, own))
        assertNull(OwnPrice.choose(null, null))
        assertNull(match(offer(Chain.LIDL, "MONSTER Energy Drink", "MONSTER", 84))) // the plain green one, for all Körb knows
    }

    @Test fun anOfferForTheWholeBrandIsShownAsSimilar() {
        fun similar(chain: Chain, name: String, brand: String) = SearchTerms("monster ultra white").split(listOf(offer(chain, name, brand, 84))).similar.size
        assertEquals(1, similar(Chain.LIDL, "MONSTER Energy Drink", "MONSTER"))
        assertEquals(0, similar(Chain.LIDL, "RED BULL Energy Drink", "RED BULL"))
        assertEquals(0, similar(Chain.LIDL, "MONSTER Energy Mango Loco", "MONSTER"))
        assertEquals(0, similar(Chain.HOFER, "MONSTER Energy Drink", "MONSTER")) // lists its normal range, not offers for several kinds
    }

    @Test fun enteringItOnTheScreenAsksNoShop() = runTest {
        val model = SearchModel(this, search::search, compare::compare, { product, price ->
            if (price != null) repository.setOwnPrice(product, price) else repository.deleteOwnPrice(product.key)
            repository.ownOffers()
        }) { error("not scanned") }
        fun shown() = assertIs<SearchState.Compare>(model.state).comparison
        fun hoferHits() = assertIs<SearchState.Results>(model.state).results.first { it.chain == Chain.HOFER }.offers.map { it.price.value }
        model.query = "monster ultra white"
        model.submit(); runCurrent()
        model.compare(white); runCurrent()
        val requests = hofer.asked.size
        model.setOwnPrice(Chain.HOFER, Cents(149)); runCurrent()
        assertEquals(setOf(Chain.HOFER), shown().winners)
        model.setOwnPrice(Chain.HOFER, Cents(189)); runCurrent()
        assertEquals(setOf(Chain.BILLA), shown().winners)
        model.back()
        assertEquals(listOf(189L), hoferHits())

        model.compare(repository.ownOffers().single()); runCurrent()
        val asked = hofer.asked.size
        model.setOwnPrice(Chain.HOFER, Cents(159)); runCurrent()
        assertEquals(Cents(159), shown().reference.price) // the product that was opened has the new price
        model.setOwnPrice(Chain.HOFER, null); runCurrent()
        assertEquals(emptyList(), hoferHits()) // nothing left to compare with: back to the hits
        assertEquals(asked, hofer.asked.size)
        assertEquals(requests, asked) // comparing from HOFER's own price asks only the others
    }
}
