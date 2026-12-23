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
import at.koerb.sales.FollowedLine
import at.koerb.sales.SaleLine
import at.koerb.sales.SaleOffer
import at.koerb.sales.SalesChecker
import at.koerb.sales.SalesNotification
import at.koerb.sales.SalesReport
import at.koerb.sales.discountPercent
import at.koerb.sales.isSale
import at.koerb.sources.BillaSource
import at.koerb.sources.CachedSource
import at.koerb.sources.ChainSource
import at.koerb.sources.Departments
import at.koerb.sources.DmSource
import at.koerb.sources.HoferSource
import at.koerb.sources.LidlSource
import at.koerb.sources.MpreisSource
import at.koerb.sources.PennySource
import at.koerb.sources.PoliteGate
import at.koerb.sources.SearchPage
import at.koerb.sources.SparSource
import at.koerb.sources.onlySales
import at.koerb.sources.SourceException
import at.koerb.sources.createHttpClient
import at.koerb.ui.SalesModel
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private fun product(chain: Chain, id: String, name: String, brand: String?) = Product(ProductKey(chain, id), name, brand)

private fun offer(chain: Chain, id: String, name: String, brand: String?, cents: Long, before: Long? = null, promo: String? = null, available: Boolean = true) =
    Offer(product(chain, id, name, brand), PriceScope.National, Cents(cents), before?.let(::Cents), promo, available)

class SaleLineTest {
    private fun SaleLine.has(name: String, brand: String?) = product(chain, "1", name, brand) in this

    @Test fun findsABrandHoweverTheShopWritesIt() {
        val naturPur = SaleLine(Chain.SPAR, "SPAR Natur*pur")
        assertTrue(naturPur.has("SPAR Natur*pur Bio-Vollmilch", "SPAR Natur*pur"))
        assertTrue(naturPur.has("NATUR PUR Bio-Vollmilch", "NATUR PUR"))
        assertFalse(naturPur.has("SPAR Vollmilch", "SPAR"))
        assertFalse(naturPur.has("Pfanner Natur Apfelsaft pur", "Pfanner"))

        val billaBio = SaleLine(Chain.BILLA, "BILLA Bio")
        assertTrue(billaBio.has("BILLA Bio Bananen", "BILLA"))
        assertTrue(billaBio.has("BILLA Bio Bananen", null)) // some items have no brand
        assertFalse(billaBio.has("Ja! Natürlich Bio Bananen", "Ja! Natürlich"))
        assertFalse(billaBio.has("Bio Bananen", "Chiquita"))

        assertTrue(SaleLine(Chain.BILLA, "Ja! Natürlich").has("Bio Butter", "Ja! Natürlich"))
        assertTrue(SaleLine(Chain.BILLA, "clever").has("Clever Haltbarmilch 0.5%", null))
        assertTrue(SaleLine(Chain.SPAR, "S-BUDGET").has("S-BUDGET Toast", "S-BUDGET"))
        assertTrue(SaleLine(Chain.PENNY, "Echt B!o").has("Echt Bio Haferflocken", "Echt Bio"))
        assertFalse(SaleLine(Chain.SPAR, "SPAR PREMIUM").has("Premium Lachs", "Friedrichs Premium"))
    }

    @Test fun asksTheShopWithoutSpecialSigns() {
        assertEquals(listOf("SPAR Natur pur", "SPAR Natur*pur"), SaleLine(Chain.SPAR, "SPAR Natur*pur").queries)
        assertEquals(listOf("Ja Natürlich", "Ja! Natürlich"), SaleLine(Chain.BILLA, "Ja! Natürlich").queries)
        assertEquals(listOf("S-BUDGET"), SaleLine(Chain.SPAR, "S-BUDGET").queries)
        assertEquals("Echt Bio", SaleLine(Chain.PENNY, "Echt B!o").queries.first())
        assertEquals(listOf("A b"), SaleLine(Chain.PENNY, "A/b").queries) // "/" would change the address
    }

    @Test fun anyOtherBrandCanBeFollowed() {
        assertEquals(SaleLine(Chain.SPAR, "Milka"), SaleLine.of(Chain.SPAR, "  Milka "))
        assertEquals(SaleLine(Chain.SPAR, "milka").key, SaleLine.of(Chain.SPAR, "MILKA")!!.key) // no brand twice
        assertNull(SaleLine.of(Chain.SPAR, " * "))
        assertNull(SaleLine.of(Chain.SPAR, ""))
        val all = SaleLine.suggestions.values.flatten()
        assertEquals(all.size, all.map { it.key }.toSet().size)
        assertTrue(SaleLine.suggestions.values.all { it.size <= SaleLine.MAX_PER_CHAIN })
    }

    @Test fun aWholeStoreIsNoBrand() {
        val penny = SaleLine.wholeStore(Chain.PENNY)
        assertTrue(penny.has("Irgendwas", null))
        assertFalse(product(Chain.BILLA, "1", "Irgendwas", null) in penny)
        assertNotEquals(penny.key, SaleLine.of(Chain.PENNY, "Alle Aktionen")!!.key) // a brand typed like that
        assertEquals(penny, SaleLine.stored(penny.key, Chain.PENNY, penny.name))
        assertFalse(SaleLine.stored("PENNY:echt b o", Chain.PENNY, "Echt B!o").wholeStore)
        assertEquals("PENNY · alle Aktionen" to "PENNY", penny.title to penny.label)
        assertEquals("SPAR Natur*pur · SPAR", SaleLine(Chain.SPAR, "SPAR Natur*pur").title)
    }

    @Test fun knowsWhatIsASaleAndHowBig() {
        assertFalse(offer(Chain.BILLA, "1", "A", null, 199).isSale)
        val reduced = offer(Chain.BILLA, "1", "A", null, 149, before = 199, promo = "Aktion")
        assertTrue(reduced.isSale)
        assertEquals(25, reduced.discountPercent)
        assertEquals(50, offer(Chain.BILLA, "1", "A", null, 200, promo = "1+1 gratis").discountPercent)
        val unknown = offer(Chain.LIDL, "1", "A", null, 89) // Lidl lists only offers, often without the old price
        assertTrue(unknown.isSale)
        assertNull(unknown.discountPercent)
    }
}

/** A shop with [size] hits per page; [fail] makes it refuse. */
private class PagedShop(override val chain: Chain, var hits: List<Offer>, private val size: Int = 10) : ChainSource {
    val requests = mutableListOf<String>()
    var fail = false
    var beforeAnswer: suspend () -> Unit = {}
    private val refusal = createHttpClient(MockEngine { respond("", HttpStatusCode.TooManyRequests) })

    override suspend fun search(query: String, region: RegionContext, limit: Int) = hits
    override suspend fun searchPage(query: String, region: RegionContext, page: Int): SearchPage {
        requests += "$query/$page"
        beforeAnswer()
        if (fail) refusal.get("https://shop.test")
        return SearchPage.of(hits.drop(page * size).take(size), hits.size, page, size)
    }
}

/** A shop with a list of everything it has on sale, given page by page. */
private class ListingShop(override val chain: Chain, var pages: List<List<Offer>>, override val hasSalesList: Boolean = true) : ChainSource {
    var requests = 0
    var turns = true
    override suspend fun search(query: String, region: RegionContext, limit: Int) = error("not asked for")
    override suspend fun salesPage(region: RegionContext, page: Int): SearchPage {
        requests++
        return if (turns) SearchPage(pages.getOrElse(page) { emptyList() }, hasMore = page + 1 < pages.size) else SearchPage(pages[0], hasMore = true)
    }
}

class SalesCheckerTest {
    private class TestClock(var now: Instant = Instant.parse("2026-12-22T06:15:00Z")) : Clock {
        override fun now() = now
    }

    private val clock = TestClock()
    private val repository = KoerbRepository(FakeDao(), clock)
    private val naturPur = SaleLine(Chain.SPAR, "SPAR Natur*pur")
    private val budget = SaleLine(Chain.SPAR, "S-BUDGET")
    private fun ofBrand(ids: IntRange, sale: (Int) -> Boolean = { false }) = ids.map {
        offer(Chain.SPAR, "$it", "SPAR Natur*pur Produkt $it", "SPAR Natur*pur", 150, before = if (sale(it)) 200 else null)
    }
    private fun others(ids: IntRange) = ids.map { offer(Chain.SPAR, "$it", "SPAR Produkt $it", "SPAR", 100, before = 200) }
    private fun checker(vararg shops: ChainSource) = SalesChecker(repository, shops.map { CachedSource(it, clock) }.associateBy { it.chain }, clock)
    private suspend fun followed() = repository.observeFollowedLines().first()

    @Test fun goesThroughTheWholeBrandAndNoFurther() = runTest {
        val shop = PagedShop(Chain.SPAR, ofBrand(1..25) { it % 5 == 0 } + others(100..199))
        repository.followLine(naturPur)
        val report = checker(shop).check()
        assertEquals(1, report.checked)
        assertEquals(listOf(0, 1, 2, 3), shop.requests.map { it.substringAfter('/').toInt() }) // page 3 has only other brands
        val line = followed().single()
        assertEquals(25, line.products)
        assertTrue(line.complete)
        assertEquals(5, line.current.size) // other brands' sales aren't in it
        assertEquals("5 von 25 Produkten in Aktion, im Schnitt −25 %, bis −25 %", line.summary())
    }

    @Test fun stopsAtTheLimitAndSaysSo() = runTest {
        val shop = PagedShop(Chain.SPAR, ofBrand(1..500))
        repository.followLine(naturPur)
        checker(shop).check()
        assertEquals(SalesChecker.MAX_PAGES, shop.requests.size)
        assertFalse(followed().single().complete)
    }

    @Test fun aShopThatDoesNotTurnThePageIsAskedOnlyTwice() = runTest {
        repository.followLine(naturPur)
        val shop = object : ChainSource {
            var requests = 0
            override val chain = Chain.SPAR
            override suspend fun search(query: String, region: RegionContext, limit: Int) = ofBrand(1..10)
            override suspend fun searchPage(query: String, region: RegionContext, page: Int): SearchPage {
                requests++
                return SearchPage(search(query, region, 10), hasMore = true)
            }
        }
        checker(shop).check()
        assertEquals(2, shop.requests)
        assertEquals(10, followed().single().products)
        assertFalse(followed().single().complete) // it said there was more
    }

    @Test fun anUnknownBrandCostsFewRequests() = runTest {
        repository.followLine(naturPur)
        val shop = PagedShop(Chain.SPAR, others(1..100))
        checker(shop).check()
        assertEquals(listOf("SPAR Natur pur/0", "SPAR Natur pur/1", "SPAR Natur*pur/0", "SPAR Natur*pur/1"), shop.requests)
        assertEquals("Keine Produkte dieser Marke gefunden", followed().single().summary())
    }

    @Test fun reportsOnlySalesThatWereNotThereBefore() = runTest {
        val shop = PagedShop(Chain.SPAR, ofBrand(1..9) { it <= 2 })
        repository.followLine(naturPur)
        val checker = checker(shop)
        assertTrue(checker.isDue())
        assertTrue(checker.check().news.isEmpty()) // the first check: nothing to compare with
        assertTrue(followed().single().run { current.none(::isNew) })

        assertFalse(checker.isDue()) // once a day
        assertEquals(0, checker.check().checked)
        clock.now += 5.minutes
        assertEquals(0, checker.check(force = true).checked) // "Jetzt prüfen" twice
        assertEquals(1, shop.requests.size)

        clock.now += 1.days
        shop.hits = ofBrand(1..9) { it in 2..3 }
        val news = checker.check().news
        assertEquals(mapOf(naturPur to listOf("3")), news.mapValues { (_, offers) -> offers.map { it.product.key.chainProductId } })
        val line = followed().single()
        assertEquals(listOf("2" to false, "3" to true), line.current.map { it.offer.product.key.chainProductId to line.isNew(it) }) // 1 is over

        clock.now += 1.days
        assertTrue(checker.check().news.isEmpty())
        assertTrue(followed().single().run { current.none(::isNew) })
    }

    @Test fun anAnnouncedOfferIsNewWhenItStarts() = runTest {
        fun announced(available: Boolean) = listOf(offer(Chain.HOFER, "1", "FairHOF Schinken", "FairHOF", 299, promo = "ab 24.12.", available = available))
        val shop = PagedShop(Chain.HOFER, announced(false))
        val line = SaleLine(Chain.HOFER, "FairHOF")
        repository.followLine(line)
        val checker = checker(shop)
        checker.check()
        assertEquals("Derzeit nichts von 1 Produkt in Aktion, 1 startet bald", followed().single().summary())
        clock.now += 1.days
        assertTrue(checker.check().news.isEmpty())
        clock.now += 1.days
        shop.hits = announced(true)
        assertEquals(1, checker.check().news.getValue(line).size)
    }

    @Test fun aRefusalKeepsTheOldSalesAndIsNotRepeated() = runTest {
        val shop = PagedShop(Chain.SPAR, ofBrand(1..9) { it <= 2 })
        repository.followLine(naturPur)
        val checker = checker(shop)
        checker.check()
        repository.followLine(budget)
        clock.now += 1.days
        shop.fail = true
        shop.requests.clear()
        val report = checker.check()
        assertEquals(1, shop.requests.size) // the second brand isn't asked for any more
        assertEquals(setOf(naturPur, budget), report.failed.keys)
        val line = followed().first()
        assertEquals(2, line.current.size)
        assertEquals("zu viele Anfragen, später nochmal versuchen", line.error)

        shop.fail = false
        clock.now += 1.days
        checker.check()
        assertNull(followed().first().error)
    }

    @Test fun aBrandUnfollowedDuringTheCheckStaysGone() = runTest {
        val reached = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val shop = PagedShop(Chain.SPAR, ofBrand(1..9) { true })
        shop.beforeAnswer = { reached.complete(Unit); go.await() }
        repository.followLine(naturPur)
        val check = async { checker(shop).check() }
        reached.await()
        repository.unfollowLine(naturPur)
        go.complete(Unit)
        assertTrue(check.await().news.isEmpty())
        assertTrue(followed().isEmpty())
        repository.followLine(naturPur)
        assertTrue(followed().single().sales.isEmpty())
    }

    @Test fun onlyChainsInTheUsersBundeslandAreAsked() = runTest {
        val shop = PagedShop(Chain.MPREIS, listOf(offer(Chain.MPREIS, "1", "Bio vom Berg Käse", "Bio vom Berg", 399, before = 499)))
        repository.followLine(SaleLine(Chain.MPREIS, "Bio vom Berg"))
        val checker = checker(shop)
        repository.setBundesland(Bundesland.WIEN)
        assertFalse(checker.isDue())
        repository.setBundesland(Bundesland.TIROL)
        assertEquals(1, checker.check().checked)
    }

    @Test fun anotherStoreStartsOver() = runTest {
        val line = SaleLine(Chain.BILLA, "clever")
        val shop = PagedShop(Chain.BILLA, listOf(offer(Chain.BILLA, "1", "clever Mehl", "clever", 79, before = 99)))
        repository.followLine(line)
        val checker = checker(shop)
        checker.check()
        repository.setStoreId(Chain.BILLA, "") // no change
        assertEquals(1, followed().single().sales.size)
        repository.setStoreId(Chain.BILLA, "00-1234")
        assertTrue(followed().single().sales.isEmpty())
        assertTrue(checker.isDue())
        assertTrue(checker.check().news.isEmpty()) // not "new", only another store
    }

    private val penny = SaleLine.wholeStore(Chain.PENNY)
    private fun onSale(ids: IntRange, available: Boolean = true) =
        ids.map { offer(Chain.PENNY, "$it", "Produkt $it", null, 150, before = 200, promo = "Aktion", available = available) }

    @Test fun aWholeStoreIsReadFromItsList() = runTest {
        // the middle page has only offers that are over, which the adapter leaves out
        val shop = ListingShop(Chain.PENNY, listOf(onSale(1..3) + offer(Chain.PENNY, "9", "Ohne Text", null, 99), emptyList(), onSale(3..5) + onSale(6..7, available = false)))
        repository.followLine(penny)
        val checker = checker(shop)
        assertTrue(checker.isDue())
        checker.check()
        assertEquals(3, shop.requests)
        val line = followed().single()
        assertEquals(penny, line.line) // still the whole store after reading it back
        assertTrue(line.complete)
        assertEquals("6 Aktionen, im Schnitt −25 %, bis −25 %, 2 starten bald", line.summary()) // everything in the list counts
        clock.now += 1.days
        shop.pages = listOf(onSale(1..7))
        assertEquals(setOf("6", "7"), checker.check().news.getValue(penny).map { it.product.key.chainProductId }.toSet())
        assertEquals("7 Aktionen, im Schnitt −25 %, bis −25 %", followed().single().summary())
    }

    @Test fun aLongOrStuckListIsNotReadForever() = runTest {
        repository.followLine(penny)
        val long = ListingShop(Chain.PENNY, List(SalesChecker.MAX_LIST_PAGES + 10) { page -> onSale(page * 10..page * 10 + 9) })
        checker(long).check()
        assertEquals(SalesChecker.MAX_LIST_PAGES, long.requests)
        assertFalse(followed().single().complete)
        clock.now += 1.days
        val stuck = ListingShop(Chain.PENNY, listOf(onSale(1..10))).apply { turns = false }
        checker(stuck).check()
        assertEquals(2, stuck.requests)
        assertFalse(followed().single().complete)
    }

    @Test fun aListByDepartmentIsReadToTheEnd() = runTest {
        // the second department has nothing on sale, the third only products of the first, on two pages
        val departments = Departments("a", "b", "c", "d")
        val content = mapOf("a" to listOf(onSale(1..2), onSale(3..4)), "b" to listOf(emptyList()), "c" to listOf(onSale(1..2), onSale(3..4)), "d" to listOf(onSale(5..6)))
        val asked = mutableListOf<String>()
        val shop = object : ChainSource {
            override val chain = Chain.PENNY
            override val hasSalesList = true
            override suspend fun search(query: String, region: RegionContext, limit: Int) = error("not asked for")
            override suspend fun salesPage(region: RegionContext, page: Int): SearchPage {
                val (name, number) = departments.at(page)
                asked += "$name$number"
                return departments.answer(content.getValue(name)[number], more = number + 1 < content.getValue(name).size, page)
            }
        }
        repository.followLine(penny)
        checker(shop).check()
        assertEquals(listOf("a0", "a1", "b0", "c0", "c1", "d0"), asked)
        assertEquals(6, followed().single().current.size)
        assertTrue(followed().single().complete)
    }

    @Test fun aListThatIsNoLongerFilteredIsAnError() {
        val normal = offer(Chain.BILLA, "1", "Mehl", null, 99)
        val sale = offer(Chain.BILLA, "2", "Butter", null, 199, before = 299)
        assertEquals(listOf(sale), onlySales(Chain.BILLA, listOf(normal, sale)))
        assertTrue(onlySales(Chain.BILLA, emptyList()).isEmpty())
        assertFailsWith<SourceException> { onlySales(Chain.BILLA, listOf(normal)) }
    }

    @Test fun anEmptyListIsAnErrorAndKeepsTheSales() = runTest {
        repository.followLine(penny)
        val shop = ListingShop(Chain.PENNY, listOf(onSale(1..3)))
        val checker = checker(shop)
        checker.check()
        clock.now += 1.days
        shop.pages = emptyList()
        assertEquals("die Liste der Aktionen ist leer", checker.check().failed.getValue(penny))
        assertEquals(3, followed().single().current.size)
    }

    @Test fun aStoreWithoutAListIsNotAskedFor() = runTest {
        repository.followLine(SaleLine.wholeStore(Chain.BILLA))
        val shop = ListingShop(Chain.BILLA, listOf(onSale(1..3)), hasSalesList = false)
        assertFalse(checker(shop).isDue())
        assertEquals(0, checker(shop).check(force = true).checked)
        assertEquals(0, shop.requests)
    }

    @Test fun aProductOfAFollowedBrandAndStoreIsToldOnce() {
        val oats = offer(Chain.PENNY, "1", "Echt B!o Haferflocken", "Echt B!o", 99, before = 149)
        val ham = offer(Chain.PENNY, "2", "Schinken", null, 199, before = 249)
        val content = SalesNotification.compose(mapOf(penny to listOf(oats, ham), SaleLine(Chain.PENNY, "Echt B!o") to listOf(oats)))!!
        assertEquals("2 Produkte neu in Aktion", content.title)
        assertEquals("Echt B!o 1 · PENNY 1", content.summary)
        assertEquals(2, content.lines.size)
    }

    @Test fun oneNotificationNamesEveryBrand() {
        assertNull(SalesNotification.compose(emptyMap()))
        val content = SalesNotification.compose(
            mapOf(
                naturPur to listOf(
                    offer(Chain.SPAR, "1", "SPAR Natur*pur Milch", null, 135, before = 150),
                    offer(Chain.SPAR, "2", "SPAR Natur*pur Butter", null, 199, before = 299),
                ),
                SaleLine(Chain.BILLA, "BILLA Bio") to listOf(offer(Chain.BILLA, "3", "BILLA Bio Eier", null, 400, promo = "ab 2 Stk je € 3,00")),
            ),
        )!!
        assertEquals("3 Produkte neu in Aktion", content.title)
        assertEquals("SPAR Natur*pur 2 · BILLA Bio 1", content.summary)
        assertEquals(
            listOf(
                "🏷️ SPAR Natur*pur Butter · SPAR € 1,99 (−33 %)",
                "🏷️ BILLA Bio Eier · BILLA € 3,00 je Stück ab 2 Stk. (−25 %)",
                "🏷️ SPAR Natur*pur Milch · SPAR € 1,35 (−10 %)",
            ),
            content.lines,
        )
    }

    @Test fun bestReductionsComeFirst() {
        val sales = listOf(
            offer(Chain.SPAR, "1", "A", null, 89, promo = "Aktion"), offer(Chain.SPAR, "2", "B", null, 90, before = 100), offer(Chain.SPAR, "3", "C", null, 50, before = 100),
        ).map { SaleOffer(it, clock.now) }
        val line = FollowedLine(naturPur, clock.now, clock.now, products = 40, sales = sales)
        assertEquals(listOf("C", "B", "A"), line.current.map { it.offer.product.name })
        assertEquals("3 von 40 Produkten in Aktion, im Schnitt −30 %, bis −50 %", line.summary())
    }

    @Test fun theScreenShowsProgressAndWhyNothingHappened() = runTest {
        val answer = CompletableDeferred<SalesReport>()
        val asked = mutableListOf<Boolean>()
        val model = SalesModel(this) { force, onProgress -> asked += force; onProgress(1, 3); answer.await() }
        model.choose()
        assertTrue(model.choosing)
        model.chosen()
        runCurrent()
        assertFalse(model.choosing)
        assertEquals(1 to 3, model.progress)
        model.checkNow() // one is running already
        runCurrent()
        assertEquals(listOf(false), asked)
        answer.complete(SalesReport(0, emptyMap(), emptyMap()))
        runCurrent()
        assertNull(model.progress)
        assertNull(model.message)
        model.checkNow()
        runCurrent()
        assertNotEquals(null, model.message) // checked a moment ago
        val before = model.listState
        model.show("SPAR:s budget")
        assertFalse(before === model.listState)
    }
}

/** Every adapter asks for the right page in its shop's own way. */
class SearchPageTest {
    private val requests = mutableListOf<HttpRequestData>()
    private fun http(answer: String): HttpClient = createHttpClient(MockEngine { requests += it; respond(answer) })
    private val gate = PoliteGate(Duration.ZERO)
    private val wien = RegionContext(Bundesland.WIEN)
    private fun parameter(name: String) = requests.last().url.parameters[name]

    @Test fun reweShopsCountFromZero() = runTest {
        for (source in listOf(BillaSource(http("""{"total":120,"results":[]}"""), gate), PennySource(http("""{"total":120,"results":[]}"""), gate))) {
            assertTrue(source.searchPage("clever", wien, 1).hasMore)
            assertEquals("1", parameter("page"))
            assertEquals("50", parameter("pageSize"))
            assertFalse(source.searchPage("clever", wien, 2).hasMore)
            source.search("clever", wien, 30)
            assertEquals("0" to "30", parameter("page") to parameter("pageSize"))
        }
    }

    @Test fun sparCountsFromOne() = runTest {
        val source = SparSource(http("""{"totalHits":45,"hits":[],"paging":{"currentPage":1,"hitsPerPage":32,"pageCount":2}}"""), gate)
        assertTrue(source.searchPage("s-budget", wien, 0).hasMore)
        assertEquals("1", parameter("page"))
        assertFalse(source.searchPage("s-budget", wien, 1).hasMore)
        assertEquals("2" to "32", parameter("page") to parameter("hitsPerPage"))
    }

    @Test fun hoferAndLidlCountProducts() = runTest {
        val hofer = HoferSource(http("""{"meta":{"pagination":{"totalCount":135}},"data":[]}"""), gate)
        assertTrue(hofer.searchPage("fairhof", wien, 1).hasMore)
        assertEquals("60" to "60", parameter("offset") to parameter("limit"))
        assertFalse(hofer.searchPage("fairhof", wien, 2).hasMore)
        val lidl = LidlSource(http("""{"numFound":60,"items":[]}"""), gate)
        assertTrue(lidl.searchPage("milbona", wien, 0).hasMore)
        assertFalse(lidl.searchPage("milbona", wien, 1).hasMore)
        assertEquals("50" to "50", parameter("offset") to parameter("fetchsize"))
    }

    @Test fun listsOfAllSales() = runTest {
        val penny = PennySource(http("""{"total":250,"results":[]}"""), gate)
        assertTrue(penny.salesPage(wien, 1).hasMore)
        assertEquals("/api/product-discovery/categories/alle-angebote-99000000/products", requests.last().url.encodedPath)
        assertEquals("1" to "100", parameter("page") to parameter("pageSize"))
        assertFalse(penny.salesPage(wien, 2).hasMore)
        val lidl = LidlSource(http("""{"numFound":150,"items":[]}"""), gate)
        assertTrue(lidl.salesPage(wien, 0).hasMore)
        assertFalse(lidl.salesPage(wien, 1).hasMore)
        assertEquals("10068374", parameter("category.id"))
        assertNull(parameter("q"))
        assertEquals("100" to "100", parameter("offset") to parameter("fetchsize"))
        val http = http("{}")
        val all = listOf(penny, lidl, BillaSource(http, gate), SparSource(http, gate), HoferSource(http, gate), MpreisSource(http, gate), DmSource(http, gate))
        assertEquals(setOf(Chain.HOFER, Chain.DM), all.filterNot { CachedSource(it).hasSalesList }.map { it.chain }.toSet())
    }

    @Test fun billaListsItsSalesByDepartment() = runTest {
        val billa = BillaSource(http("""{"count":100,"offset":0,"total":101,"results":[]}"""), gate)
        val first = billa.salesPage(wien, 0)
        assertEquals("/api/product-discovery/categories/obst-und-gemuese-13751/products", requests.last().url.encodedPath)
        assertEquals(listOf("true", "relevance", "0", "100"), listOf("inPromotion", "sortBy", "page", "pageSize").map(::parameter))
        billa.salesPage(wien, first.next!!)
        assertEquals("1", parameter("page"))

        // every department once, one page each
        val small = BillaSource(http("""{"count":0,"offset":0,"total":0,"results":[]}"""), gate)
        requests.clear()
        var page: Int? = 0
        while (page != null) page = small.salesPage(wien, page).let { answer -> answer.next.takeIf { answer.hasMore } }
        assertEquals(13, requests.map { it.url.encodedPath }.toSet().size)
        assertEquals(13, requests.size)
        assertTrue(requests.size + 4 <= SalesChecker.MAX_LIST_PAGES) // the big departments had 4 more pages on 22.12.2026
    }

    @Test fun aShopThatSendsLessThanAskedForIsReadOn() = runTest {
        val billa = BillaSource(http("""{"count":50,"offset":50,"total":120,"results":[]}"""), gate)
        assertEquals(2, billa.salesPage(wien, 1).next) // 100 of 120 seen, not 200
        val spar = SparSource(http("""{"totalHits":120,"hits":[],"paging":{"hitsPerPage":50,"pageCount":3}}"""), gate)
        assertEquals(2, spar.salesPage(wien, 1).next)
    }

    @Test fun sparListsFoodAndDrinksOnOffer() = runTest {
        val spar = SparSource(http("""{"totalHits":950,"hits":[]}"""), gate)
        val food = spar.salesPage(wien, 0)
        assertEquals("/ecom/pw/v1/search/v1/navigation", requests.last().url.encodedPath)
        assertEquals(listOf("inAngebot:true", "pwCategoryIds:lebensmittel"), requests.last().url.parameters.getAll("filter"))
        assertEquals(listOf("*", "1", "8999", "32"), listOf("query", "page", "marketId", "hitsPerPage").map(::parameter))
        assertEquals(1, food.next)
        assertEquals(29, spar.salesPage(wien, 28).next)
        val drinks = spar.salesPage(wien, 29) // the last page of food
        assertTrue(drinks.hasMore)
        spar.salesPage(wien, drinks.next!!)
        assertEquals(listOf("inAngebot:true", "pwCategoryIds:getraenke"), requests.last().url.parameters.getAll("filter"))
        assertEquals("1", parameter("page"))
    }

    @Test fun dmAndMpreis() = runTest {
        val dm = DmSource(http("""{"count":621,"products":[]}"""), gate)
        assertTrue(dm.searchPage("dmbio", wien, 0).hasMore)
        assertNull(parameter("currentPage"))
        dm.searchPage("dmbio", wien, 3)
        assertEquals("3", parameter("currentPage"))
        val mpreis = MpreisSource(http("""{"results":[{"found":70,"hits":[]}]}"""), gate)
        assertFalse(mpreis.searchPage("bio vom berg", wien, 1).hasMore)
        assertTrue("\"page\":2,\"per_page\":50" in (requests.last().body as TextContent).text)
    }
}
