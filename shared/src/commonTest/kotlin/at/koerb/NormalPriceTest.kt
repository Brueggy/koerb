package at.koerb

import at.koerb.alerts.AlertChoice
import at.koerb.alerts.AlertMode
import at.koerb.alerts.NotificationComposer
import at.koerb.alerts.PriceEvent
import at.koerb.compare.PriceCompareService
import at.koerb.compare.verdict
import at.koerb.data.KnownPrices
import at.koerb.data.KoerbRepository
import at.koerb.data.toPricePoints
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.MultiBuy
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.QuantityParser
import at.koerb.model.RegionContext
import at.koerb.refresh.BasketRefresher
import at.koerb.sales.NormalPriceReader
import at.koerb.sales.SaleLine
import at.koerb.sales.SalesChecker
import at.koerb.sales.isSale
import at.koerb.scan.OpenFoodFactsClient
import at.koerb.scan.ScanCompareService
import at.koerb.sources.ChainSource
import at.koerb.sources.LidlSource
import at.koerb.sources.SearchPage
import at.koerb.ui.availabilityNote
import at.koerb.ui.notFoundSentence
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.flow.first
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
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

private fun offer(
    chain: Chain, id: String, name: String, brand: String?, cents: Long, before: Long? = null, size: String? = "500 ml",
    gtin: String? = null, promo: String? = null, available: Boolean = true,
) = Offer(
    Product(ProductKey(chain, id), name, brand, size?.let(QuantityParser::parse), gtin, webUrl = "https://shop.test/$id"),
    PriceScope.National, Cents(cents), before?.let(::Cents), promo, available,
)

/** The white can as Lidl had it on offer from 16.12. to 19.12.2026. */
private val monster = offer(Chain.LIDL, "1", "MONSTER Energy Ultra White", "MONSTER", 84, before = 169)
private val billaCan = offer(Chain.BILLA, "b", "Monster Energy Ultra White", "Monster", 175)

/** Answers every search with everything it has. */
private class Shop(override val chain: Chain, var offers: List<Offer>, var broken: Boolean = false) : ChainSource {
    var searches = 0
    var lists = 0
    override val hasSalesList get() = true
    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> {
        searches++
        return if (broken) error("kaputt") else offers
    }
    override suspend fun salesPage(region: RegionContext, page: Int): SearchPage {
        lists++
        return if (broken) error("kaputt") else SearchPage(offers, hasMore = false)
    }
}

private class DayClock(var now: Instant = Instant.parse("2026-12-19T06:15:00Z")) : Clock {
    override fun now() = now
}

class LidlNormalPriceTest {
    /** Frame and fields as in the answers captured in ChainSourcesTest and in a public project's copy of 10.11.2026. */
    private fun item(title: String, price: String, more: String = "") = LidlSource.parseSearchResponse(
        """{"items":[{"gridbox":{"data":{"productId":1,"fullTitle":"$title","brand":{"name":"${title.substringBefore(' ')}"},$more"price":{$price}}}}]}""",
        Instant.parse("2026-12-23T00:00:00Z"),
    )

    @Test fun offersNameTheNormalPrice() {
        val powerade = item("POWERADE Powerade", """"price":1.49,"oldPrice":1.89,"packaging":{"text":"Je 0,5 l"},"discount":{"percentageDiscount":21,"deletedPrice":1.89,"fromRecommendedPrice":false}""").single()
        assertEquals(Cents(189), powerade.namedNormalPrice)
        val redBull = item("RED BULL Edition", """"price":0.95,"oldPrice":1.59,"packaging":{"text":"Ab 4 Stk. je 250 ml (Einzeln = 1.59)"}""").single()
        assertEquals(Cents(159), redBull.namedNormalPrice)
        assertNull(item("BARILLA Nudeln", """"price":1.99,"packaging":{"text":"Je 1 kg"}""").single().namedNormalPrice)
        // the manufacturer's recommended price isn't what Lidl asks
        val pepsi = item("PEPSI Limonade", """"price":0.59,"packaging":{"text":"Je 0,33 l"},"discount":{"deletedPrice":1.19,"percentageDiscount":50,"fromRecommendedPrice":true}""").single()
        assertNull(pepsi.namedNormalPrice)
    }

    @Test fun theSinglePriceCanStandElsewhere() {
        val mozzarella = item("Lovilio Mozzarella", """"price":0.65,"oldPrice":0.75,"packaging":{"text":"Ab 3 Stk. je 125 g"},"basePrice":{"text":"1 kg = 5.20 | Einzeln = 0.75"}""").single()
        assertEquals(Cents(75), mozzarella.price)
        assertEquals(MultiBuy(3, Cents(65)), mozzarella.multiBuy)
        assertEquals("125 g", mozzarella.product.quantity?.label())
        val aubergine = item("Melanzani", """"price":0.64,"packaging":{"text":"Bei 2 Stk. je Stk."},"basePrice":{"text":"Einzeln = 1.29"}""").single()
        assertEquals(Cents(129), aubergine.price)
        assertEquals("2 um € 1,28", aubergine.promoText)
        assertEquals("1 Stk", aubergine.product.quantity?.label())
        val onlyOld = item("WIESENTALER Landjäger", """"price":2.39,"oldPrice":2.99,"packaging":{"text":"Ab 2 Stk. je 200 g"}""").single()
        assertEquals(Cents(299), onlyOld.price)
    }

    @Test fun offersOnlyForLidlPlusAreMarked() {
        // price.price is missing, and lidlPlus stands next to price
        fun plus(title: String, price: String) = item(title, """"currencyCode":"EUR"""", """"lidlPlus":[{"price":{$price},"lidlPlusText":"Mit Lidl Plus"}],""").single()
        val nuts = plus("ALESTO Nüsse", """"price":2.19,"packaging":{"text":"Ab 2 Stk. je 200 g (Einzeln = 2.99)"}""")
        assertEquals(Cents(299), nuts.price) // a single pack costs this for everyone
        assertEquals("ab 2 Stk je € 2,19 · nur mit Lidl Plus", nuts.promoText)
        assertEquals(Cents(299), nuts.namedNormalPrice)
        val cola = plus("COCA COLA Coca-Cola,Fanta oder Sprite", """"price":0.67,"packaging":{"text":"Ab 6 Stk. je 0,33 l"},"basePrice":{"text":"1 l = 2.03 | Einzeln = 1.39"}""")
        assertEquals(Cents(139) to "330 ml", cola.namedNormalPrice to cola.product.quantity?.label())
        // the old price there can be the manufacturer's, without a word about it
        val ham = plus("Wiesentaler Toastschinken", """"price":1.99,"oldPrice":2.49,"packaging":{"text":"Je 200 g"}""")
        assertEquals(listOf<Any?>(Cents(199), null, null, "nur mit Lidl Plus"), listOf(ham.price, ham.regularPrice, ham.namedNormalPrice, ham.promoText))
        // for everyone, and cheaper with Lidl Plus: what everyone pays counts
        val sprite = item("SPRITE Sprite", """"price":1.29,"packaging":{"text":"Je 1,5 l"}""", """"lidlPlus":[{"price":{"price":0.99,"oldPrice":2.49}}],""").single()
        assertEquals(Cents(129) to "mit Lidl Plus € 0,99", sprite.price to sprite.promoText)
        assertTrue(LidlSource.parseSearchResponse("""{"items":[{"gridbox":{"data":{"productId":1,"fullTitle":"Kaputt","price":{},"lidlPlus":[]}}}]}""").isEmpty())
    }

    @Test fun theUsualPackNextToABiggerOne() = runTest {
        val eggs = item("- Eier aus Bodenhaltung", """"price":2.66,"packaging":{"text":"Je 12 Stück (Sortimentsprodukt: 10 Stk. = 2.66)"}""")
        assertEquals(setOf("Eier aus Bodenhaltung" to null), eggs.map { it.product.name to it.product.brand }.toSet())
        assertEquals(listOf("12 Stk" to Cents(266), "10 Stk" to Cents(266)), eggs.map { it.product.quantity?.label() to it.price })
        assertEquals(listOf(PriceScope.National, PriceScope.NormalPrice(LocalDate(2026, 12, 23))), eggs.map { it.scope })
        val tomatoes = item("Romatomaten", """"price":1.99,"packaging":{"text":"Je 750 g | 1 kg = 2.65 €"},"basePrice":{"text":"(Sortimentsprodukt: 500 g = 1.99 | 1 kg = 3.98)"}""")
        assertEquals("500 g" to Cents(199), tomatoes.last().run { product.quantity?.label() to price })
        assertEquals(2, eggs.map { it.product.key }.toSet().size)

        val clock = DayClock(Instant.parse("2026-12-23T12:00:00Z"))
        val repository = KoerbRepository(FakeDao(), clock)
        repository.followLine(SaleLine.wholeStore(Chain.LIDL))
        SalesChecker(repository, mapOf(Chain.LIDL to Shop(Chain.LIDL, eggs)), clock).check()
        assertEquals("10 Stk", repository.rememberedPrices(Chain.LIDL).single().product.quantity?.label())
        assertFalse(eggs.last().isSale)
        // seen again later as a remembered price: keeps its date
        clock.now += 5.days
        repository.rememberNormalPrices(listOf(eggs.last()))
        assertEquals(PriceScope.NormalPrice(LocalDate(2026, 12, 23)), repository.rememberedPrices(Chain.LIDL).single().scope)
    }

    @Test fun severalKindsAreNamed() {
        val drink = item("MONSTER Energy Drink", """"price":0.84,"oldPrice":1.69,"packaging":{"text":"Je 0,5 l"}""", """"keyfacts":{"description":"<ul><li>Verschiedene Sorten</li></ul>"},""").single()
        assertEquals("MONSTER Energy Drink versch. Sorten", drink.product.name)
        assertEquals(listOf("MONSTER Energy Drink"), LidlSource(HttpClient(MockEngine { error("not asked") })).refreshQueries(drink.product))
    }
}

class NormalPriceTest {
    private val clock = DayClock()
    private val repository = KoerbRepository(FakeDao(), clock)
    private val lidl = Shop(Chain.LIDL, listOf(monster))
    private val billa = Shop(Chain.BILLA, listOf(billaCan))
    private val sources = mapOf<Chain, ChainSource>(Chain.LIDL to lidl, Chain.BILLA to billa)
    private val search = SearchService(sources, repository)
    private val reader = NormalPriceReader(repository, sources, clock)
    private val refresher = BasketRefresher(repository, sources, clock = clock)
    private suspend fun lidlHits(query: String) = search.search(query).first { it.chain == Chain.LIDL }
    private suspend fun row() = repository.observeBasket().first().single()

    /** Lidl's list was read while the can was on offer; now it's over. */
    private suspend fun offerIsOver() {
        reader.readIfDue()
        lidl.offers = emptyList()
        clock.now += 4.days
    }

    @Test fun theScopeSurvivesTheDatabase() {
        val scope = PriceScope.NormalPrice(LocalDate(2026, 12, 19))
        assertEquals(scope, PriceScope.parse(scope.asString()))
        assertEquals(PriceScope.National, scope.area)
        assertEquals(PriceScope.National, PriceScope.parse("normal:kaputt"))
        assertEquals(PriceScope.Store("7"), PriceScope.parse("store:7").area)
    }

    @Test fun readsTheListOnceADay() = runTest {
        assertTrue(reader.isDue())
        reader.readIfDue()
        assertFalse(reader.isDue())
        clock.now += 3.hours
        reader.readIfDue()
        assertEquals(1, lidl.lists)
        assertEquals(0, billa.lists) // shows its normal prices anyway
        clock.now += 1.days
        assertTrue(reader.isDue())
        assertEquals(listOf(Cents(169)), repository.rememberedPrices(Chain.LIDL).map { it.price })
    }

    @Test fun pennyNamesItsNormalPricesToo() = runTest {
        // PENNY's offer until 02.12.2026
        val penny = Shop(Chain.PENNY, listOf(offer(Chain.PENNY, "p", "Monster Energy Drink versch. Sorten", "Monster", 85, before = 169)))
        val sources = sources + (Chain.PENNY to penny)
        val reader = NormalPriceReader(repository, sources, clock)
        reader.readIfDue()
        assertEquals(1 to 1, lidl.lists to penny.lists)
        penny.offers = emptyList()
        clock.now += 4.days
        val hit = SearchService(sources, repository).search("monster ultra white").first { it.chain == Chain.PENNY }.offers.single()
        assertEquals(Cents(169), hit.price)
        assertEquals("derzeit nicht im Angebot · Normalpreis vom 19.12.2026", availabilityNote(Chain.PENNY, hit.scope, hit.available, today = LocalDate(2026, 12, 23)))
    }

    @Test fun aShopThatDoesNotAnswerIsLeftAlone() = runTest {
        lidl.broken = true
        reader.readIfDue()
        reader.readIfDue()
        assertEquals(1, lidl.lists)
        clock.now += NormalPriceReader.RETRY_AFTER
        lidl.broken = false
        lidl.offers = emptyList() // more likely the list has moved than that there's nothing on offer
        reader.readIfDue()
        assertNull(repository.offersReadAt(Chain.LIDL))
        clock.now += NormalPriceReader.RETRY_AFTER
        assertTrue(reader.isDue())
    }

    @Test fun aFollowedStoreIsNotReadTwice() = runTest {
        repository.followLine(SaleLine.wholeStore(Chain.LIDL))
        SalesChecker(repository, sources, clock).check()
        assertFalse(reader.isDue())
        reader.readIfDue()
        assertEquals(1, lidl.lists)
        assertEquals(Cents(169), repository.rememberedPrices(Chain.LIDL).single().price)
    }

    @Test fun keepsTheNewestPriceOfAProductAndForgetsOldOnes() = runTest {
        repository.rememberNormalPrices(listOf(monster.copy(product = monster.product.copy(gtin = "5060337500401")), billaCan.copy(regularPrice = Cents(199))))
        clock.now += 60.days
        // the next offer: another number and name, the same barcode
        repository.rememberNormalPrices(listOf(offer(Chain.LIDL, "2", "MONSTER Ultra White", "MONSTER", 99, before = 179, gtin = "05060337500401")))
        val known = repository.rememberedPrices(Chain.LIDL).single()
        assertEquals(Cents(179), known.price)
        assertEquals(PriceScope.NormalPrice(LocalDate(2027, 2, 17)), known.scope)
        assertNull(known.product.webUrl) // Lidl's page is gone after the offer
        assertTrue(repository.rememberedPrices(Chain.BILLA).isEmpty())
        // for the one in the basket, under its own number
        val mine = assertNotNull(repository.rememberedPrice(monster.product.copy(gtin = "5060337500401")))
        assertEquals("1" to Cents(179), mine.product.key.chainProductId to mine.price)
        clock.now += KoerbRepository.FORGET_NORMAL_PRICES + 1.days
        assertTrue(repository.rememberedPrices(Chain.LIDL).isEmpty())
    }

    @Test fun searchShowsTheNormalPriceWhenTheOfferIsOver() = runTest {
        assertEquals(listOf(monster), lidlHits("monster ultra white").offers) // on offer: once, as it is
        offerIsOver()
        val hit = lidlHits("monster ultra white").offers.single()
        assertEquals(Cents(169), hit.price)
        assertFalse(hit.isPromo)
        assertTrue(hit.available)
        assertEquals("derzeit nicht im Angebot · Normalpreis vom 19.12.2026", availabilityNote(Chain.LIDL, hit.scope, hit.available, today = LocalDate(2026, 12, 23)))
        assertTrue(lidlHits("milch").run { offers.isEmpty() && similar.isEmpty() })
        assertTrue(lidlHits("0,5").offers.isEmpty()) // fits everything
        assertEquals(1, lidlHits("monster energy white dose").similar.size)
        lidl.offers = listOf(offer(Chain.LIDL, "9", "MONSTER Energy Ultra White Multipack", "MONSTER", 599, size = "4x 0,5 l"))
        assertEquals(listOf("9", "1"), lidlHits("monster ultra white").offers.map { it.product.key.chainProductId }) // what's on offer comes first
        lidl.broken = true
        assertTrue(lidlHits("monster ultra white").run { error != null && offers.isEmpty() })
    }

    @Test fun comparisonsCountTheNormalPrice() = runTest {
        offerIsOver()
        val compare = PriceCompareService(search)
        val comparison = compare.compare(billaCan)
        assertEquals(setOf(Chain.LIDL), comparison.winners)
        assertEquals(Cents(169), comparison.cheapest?.match?.offer?.price)
        assertTrue(comparison.cheapest!!.match!!.certain)

        val basket = compare.compareBasket(listOf(billaCan))
        val best = assertNotNull(basket.cheapestComplete)
        assertEquals(Triple(Chain.LIDL, Cents(169), 1), Triple(best.chain, best.total, best.atNormalPrice))
        assertTrue("1 von 1 Preisen bei Lidl sind Normalpreise aus früheren Aktionen: derzeit nicht im Angebot." in basket.verdict().notes)
    }

    @Test fun anAnnouncedOfferDoesNotCountYet() = runTest {
        val soon = monster.copy(available = false, promoText = "in der Filiale von 28.12. - 29.12.")
        lidl.offers = listOf(soon)
        val lidlPrice = PriceCompareService(search).compare(billaCan).chains.first { it.chain == Chain.LIDL }.match!!.offer
        assertEquals(Cents(169), lidlPrice.price)
        assertEquals("bald € 0,84 · in der Filiale von 28.12. - 29.12.", lidlPrice.promoText)
        assertNull(lidlPrice.multiBuy)
        assertEquals(listOf(soon), lidlHits("monster ultra white").offers) // says "statt € 1,69" itself
    }

    @Test fun offersForAllKindsMatchUnsurely() = runTest {
        lidl.offers = listOf(offer(Chain.LIDL, "3", "MONSTER Energy Drink versch. Sorten", "MONSTER", 84, before = 169))
        offerIsOver()
        val match = PriceCompareService(search).compare(billaCan).chains.first { it.chain == Chain.LIDL }.match!!
        assertEquals(Cents(169), match.offer.price)
        assertFalse(match.certain)
        assertEquals(Cents(169), lidlHits("monster ultra white").offers.single().price)
        assertTrue(lidlHits("red bull white edition").offers.isEmpty())
    }

    @Test fun aNewInstallationKnowsPricesFromBefore() = runTest {
        assertEquals(KnownPrices.all.size, KnownPrices.all.map { it.product.key }.toSet().size)
        assertTrue(KnownPrices.all.all { it.product.key.chain.listsOnlyOffers && it.isNormalPrice && it.price.value > 0 })
        lidl.offers = emptyList()
        val repository = KoerbRepository(FakeDao(), clock, KnownPrices.all)
        val search = SearchService(sources, repository)
        suspend fun hits() = search.search("monster ultra white").first { it.chain == Chain.LIDL }.offers
        val known = hits().single()
        assertEquals(Cents(169), known.price)
        val note = "derzeit nicht im Angebot · Normalpreis vom 06.10.2026"
        assertEquals(note, availabilityNote(Chain.LIDL, known.scope, known.available, today = LocalDate(2027, 1, 4)))
        assertEquals("$note, kann sich geändert haben", availabilityNote(Chain.LIDL, known.scope, known.available, today = LocalDate(2027, 1, 5)))
        val match = PriceCompareService(search).compare(billaCan).chains.first { it.chain == Chain.LIDL }.match!!
        assertEquals(Cents(169) to false, match.offer.price to match.certain)
        assertTrue(repository.rememberedPrices(Chain.BILLA).isEmpty())

        // next to the can itself, on offer or not, the price for all kinds isn't needed
        lidl.offers = listOf(monster)
        assertEquals(listOf(monster), hits())
        lidl.offers = emptyList()
        assertEquals(listOf(monster.product.name), hits().map { it.product.name })
        lidl.offers = listOf(offer(Chain.LIDL, "8", "MONSTER Energy Drink versch. Sorten", "MONSTER", 84, before = 169, gtin = "5060337500401"))
        assertEquals(listOf("8", "1"), hits().map { it.product.key.chainProductId })
        lidl.offers = emptyList()
        clock.now += 1.days

        // what Lidl says from now on counts more
        repository.rememberNormalPrices(listOf(offer(Chain.LIDL, "7", known.product.name, "MONSTER", 89, before = 179, gtin = "5060337500401")))
        assertEquals(1, repository.rememberedPrices(Chain.LIDL).count { it.product.name == known.product.name })
        assertEquals(Cents(179), repository.rememberedPrices(Chain.LIDL).first { it.product.name == known.product.name }.price)
        clock.now += KoerbRepository.FORGET_NORMAL_PRICES + 7.days // the newest ones are from 24.12.2026
        assertTrue(repository.rememberedPrices(Chain.LIDL).isEmpty())
    }

    @Test fun aScanFindsTheNormalPrice() = runTest {
        offerIsOver()
        val openFoodFacts = OpenFoodFactsClient(HttpClient(MockEngine {
            respond("""{"status":1,"product":{"product_name":"Monster Energy Ultra White","brands":"Monster","quantity":"500 ml"}}""")
        }))
        val scan = ScanCompareService(search, openFoodFacts).compare("5060337500401")
        val best = scan.chains.first { it.chain == Chain.LIDL }.best!!.offer
        assertEquals(Cents(169) to true, best.price to best.isNormalPrice)
        assertEquals(setOf(Chain.LIDL), scan.winners)
    }

    @Test fun inTheBasketTheNormalPriceFollowsTheOffer() = runTest {
        repository.addToBasket(monster)
        reader.readIfDue()
        lidl.offers = emptyList()
        clock.now += 1.days
        assertTrue(refresher.refresh().events.isEmpty()) // once can be a mistake
        clock.now += 1.days
        val rose = assertIs<PriceEvent.Rose>(refresher.refresh().events.single())
        assertEquals("↑ MONSTER Energy Ultra White · Lidl € 1,69 (Normalpreis, vorher € 0,84)", NotificationComposer.line(rose))
        assertEquals("Nicht mehr im Angebot", NotificationComposer.compose(listOf(rose))?.title)
        assertEquals(listOf<Any?>(169L, true, "normal:2026-12-19"), row().run { listOf(priceCents, available, scope) })
        clock.now += 1.days
        assertTrue(refresher.refresh().events.isEmpty())
        // both prices are one history
        assertEquals(listOf(Cents(84), Cents(169)), repository.observeHistory("LIDL:1").first().toPricePoints().map { it.price })

        clock.now += 1.days
        lidl.offers = listOf(monster.copy(available = false, promoText = "in der Filiale von 28.12. - 29.12."))
        assertTrue(refresher.refresh().events.isEmpty()) // announced: still the normal price, and nothing is missing
        assertEquals(169L to "bald € 0,84 · in der Filiale von 28.12. - 29.12.", row().run { priceCents to promoText })
        clock.now += 1.days
        lidl.offers = listOf(monster)
        assertIs<PriceEvent.Dropped>(refresher.refresh().events.single())
        assertEquals(84L to "national", row().run { priceCents to scope })
    }

    @Test fun withoutAKnownPriceItIsJustNotOnOffer() = runTest {
        val noodles = offer(Chain.LIDL, "4", "BARILLA Nudeln", "BARILLA", 199, size = "1 kg")
        lidl.offers = listOf(noodles)
        repository.addToBasket(noodles)
        lidl.offers = emptyList()
        refresher.refresh()
        val gone = refresher.refresh().events.single()
        assertEquals("✕ BARILLA Nudeln · bei Lidl derzeit nicht im Angebot", NotificationComposer.line(gone))
        assertEquals("derzeit nicht im Angebot", availabilityNote(Chain.LIDL, PriceScope.parse(row().scope!!), row().available!!))
        // learning the price later is no news: the product isn't back
        repository.rememberNormalPrices(listOf(noodles.copy(regularPrice = Cents(249))))
        assertTrue(refresher.refresh().events.isEmpty())
        assertEquals(249L to true, row().run { priceCents to available })
    }

    @Test fun theUsersAlarmSettingsStillCount() = runTest {
        repository.addToBasket(monster)
        repository.setAlert("LIDL:1", AlertChoice(AlertMode.DROPS_ONLY, null))
        offerIsOver()
        repeat(3) { assertTrue(refresher.refresh().events.isEmpty()) }
        assertEquals(169L, row().priceCents)
    }

    @Test fun whatIsSaidWhenAShopHasNothing() {
        assertEquals("Derzeit nicht im Angebot. Lidl zeigt online fast nur Aktionen. Im Geschäft gibt es mehr. Tipp: Preis vom Foto.", notFoundSentence(Chain.LIDL))
        assertTrue(notFoundSentence(Chain.PENNY).startsWith("Derzeit nicht im Angebot. PENNY"))
        assertEquals("Online nicht gefunden. HOFER zeigt online nicht alles, was es im Geschäft gibt. Tipp: Preis vom Foto.", notFoundSentence(Chain.HOFER))
        assertEquals("Online nicht gefunden.", notFoundSentence(Chain.SPAR))
        assertEquals("derzeit nicht verfügbar", availabilityNote(Chain.BILLA, PriceScope.National, false))
        assertNull(availabilityNote(Chain.LIDL, PriceScope.National, true))
    }
}
