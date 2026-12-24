package at.koerb

import at.koerb.compare.PriceCompareService
import at.koerb.data.KoerbRepository
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.QuantityParser
import at.koerb.model.RegionContext
import at.koerb.receipt.PhotoArea
import at.koerb.receipt.PhotoKind
import at.koerb.receipt.PhotoLine
import at.koerb.receipt.PhotoPriceService
import at.koerb.receipt.PhotoPrices
import at.koerb.receipt.PhotoProducts
import at.koerb.receipt.PhotoText
import at.koerb.receipt.ReceiptNameMatcher
import at.koerb.receipt.TextFragment
import at.koerb.receipt.TextPoint
import at.koerb.refresh.BasketRefresher
import at.koerb.sources.ChainSource
import at.koerb.ui.PhotoPricesModel
import at.koerb.ui.availabilityNote
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

private class Shelf(override val chain: Chain, var offers: List<Offer> = emptyList()) : ChainSource {
    val queries = mutableListOf<String>()
    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> {
        queries += query
        return offers
    }
}

private class Calendar(var now: Instant = Instant.parse("2026-12-24T10:00:00Z")) : Clock {
    override fun now() = now
}

class PhotoPricesTest {
    private val today = LocalDate(2026, 12, 24)
    private val bought = LocalDate(2026, 12, 22)

    private fun piece(text: String, x: Float, end: Float, y: Float, height: Float = 30f) = TextFragment(text, TextPoint(x, y), TextPoint(end, y), height)

    /** "name | price" per line, as in ReceiptTest. */
    private fun receipt(text: String) = PhotoText(
        text.trimIndent().lines().flatMapIndexed { i, line ->
            val (name, price) = line.split("|").map { it.trim() }.let { it[0] to it.getOrNull(1).orEmpty() }
            val y = 100f + i * 40f
            listOfNotNull(
                piece(name, 50f, 50f + name.length * 20f, y).takeIf { name.isNotEmpty() },
                piece(price, 800f, 950f, y).takeIf { price.isNotEmpty() },
            )
        },
    )

    private fun hofer(total: String = "4,56", day: String = "22.12.2026") = receipt(
        """
        HOFER KG
        | EUR
        2 x 1,69 |
        431234 Monster Ultra Whi. | 3,38 A
        106872 Vollmilch 1L | 1,18 A
        HOFER PREIS | $total
        $day/
        """,
    )

    private fun offer(chain: Chain, id: String, name: String, brand: String?, cents: Long, size: String = "500 ml", gtin: String? = null) =
        Offer(Product(ProductKey(chain, id), name, brand, QuantityParser.parse(size), gtin, webUrl = "https://shop.test/$id"), PriceScope.National, Cents(cents))

    private val billaCan = offer(Chain.BILLA, "b", "Monster Energy Ultra White", "Monster", 175)
    private val clock = Calendar()
    private val dao = FakeDao()
    private val repository = KoerbRepository(dao, clock)
    private val billa = Shelf(Chain.BILLA, listOf(billaCan))
    private val hoferShelf = Shelf(Chain.HOFER)
    private val lidl = Shelf(Chain.LIDL)
    private val sources: Map<Chain, ChainSource> = listOf(billa, hoferShelf, lidl).associateBy { it.chain }
    private val search = SearchService(sources, repository)
    private val service = PhotoPriceService(repository, search)
    private suspend fun hoferHits(query: String = "monster ultra white") = search.search(query).first { it.chain == Chain.HOFER }

    private fun lines(photo: PhotoText = hofer()) = assertNotNull(PhotoPrices.read(PhotoKind.RECEIPT, photo, null, today, null)).lines

    @Test fun aReceiptSaysShopDayAndPrices() {
        val reading = assertNotNull(PhotoPrices.read(PhotoKind.RECEIPT, hofer(), shop = Chain.LIDL, today, takenOn = null))
        assertEquals(Chain.HOFER to bought, reading.chain to reading.day)
        assertEquals(listOf(Cents(169), Cents(118)), reading.lines.map { it.price })
        assertTrue(reading.addsUp == true && reading.lines.all { it.verified })
        // the part of the photo to compare with has the line itself and the one with the count above it
        val area = assertNotNull(reading.lines.first().area)
        assertTrue(area.top < 180f && area.bottom > 220f && area.bottom < 245f && area.right >= 950f, "$area")
        assertFalse(assertNotNull(PhotoPrices.read(PhotoKind.RECEIPT, hofer(total = "4,86"), null, today, null)).lines.any { it.verified })
    }

    @Test fun aReceiptWithoutItsShopNeedsTheUser() {
        val cut = PhotoText(hofer().fragments.filter { "HOFER" !in it.text })
        assertNull(assertNotNull(PhotoPrices.read(PhotoKind.RECEIPT, cut, null, today, null)).chain)
        assertEquals(Chain.HOFER, assertNotNull(PhotoPrices.read(PhotoKind.RECEIPT, cut, Chain.HOFER, today, null)).chain)
        assertNull(PhotoPrices.read(PhotoKind.RECEIPT, PhotoText(emptyList()), null, today, null))
    }

    /** Receipts from abroad look the same up to the tax lines. Made up, like all receipts here. */
    @Test fun onlyPricesFromAustria() {
        fun photo(vararg lines: String, code: String? = null) = PhotoText(
            lines.flatMapIndexed { i, line ->
                val (name, price) = line.split("|").map { it.trim() }.let { it[0] to it.getOrNull(1) }
                listOfNotNull(piece(name, 50f, 50f + name.length * 20f, 100f + i * 50f, 30f), price?.let { piece(it, 800f, 950f, 100f + i * 50f, 30f) })
            },
            listOfNotNull(code),
        )
        fun read(photo: PhotoText, kind: PhotoKind = PhotoKind.RECEIPT) = PhotoPrices.read(kind, photo, Chain.LIDL, today, today)
        val goods = arrayOf("Eisbergsalat | 0,89 A", "Zitronen | 0,39 A", "Lidl Plus Rabatt | -0,10", "zu zahlen | 1,18")

        assertNotNull(read(photo(*goods))) // nothing says where
        assertNotNull(read(photo("Lidl Österreich GmbH", *goods, "A 10% | 0,11")))
        listOf(
            photo(*goods, "A 7 % | 0,08"), photo(*goods, "A 7,0% 1,10 | 0,08"), photo(*goods, "UST-ID-NR: DE123456789"), photo(*goods, "TSE-Transaktion: 12345"),
            photo(*goods, code = "V0;12345;Kassenbeleg-V1;Beleg^1.18"), photo("CHF", *goods), photo(*goods, "DDV 22%"), photo(*goods, "P.IVA 01234567890"),
        ).forEach { assertNull(read(it), it.toString()) }

        // Austrian after all: its own tax number or code, the special rate of 19 %, or 10 % misread
        assertNotNull(read(photo("ATU 37893801", *goods, "A 7 % | 0,08")))
        assertNotNull(read(photo(*goods, "A 7 % | 0,08", code = "_R1-AT3_K1_77_2026-12-22T15:56:43_0,00_1,18_0,00_0,00_0,00_abc=_1a2b_def=_ghi=")))
        assertNotNull(read(photo(*goods, "A 19 % | 0,19")))

        val label = arrayOf(piece("Vegane Butter", 610f, 1440f, 1830f, 120f), piece("1.99", 1600f, 2300f, 2200f, 300f))
        assertNotNull(read(PhotoText(label.toList()), PhotoKind.LABEL))
        assertNull(read(PhotoText(label.toList() + piece("CHF", 1500f, 1590f, 2200f, 90f)), PhotoKind.LABEL))
    }

    @Test fun aLabelKeepsTheNormalPriceUnverified() {
        val label = PhotoText(
            listOf(
                piece("Vemondo", 630f, 1080f, 1670f, 87f), piece("Vegane Butter", 610f, 1440f, 1830f, 120f), piece("250 g", 630f, 880f, 2210f, 95f),
                piece("1.49", 1920f, 2190f, 2640f, 115f), piece("1.29", 2030f, 2780f, 2910f, 365f), piece("1 KG = 5.16", 2440f, 3010f, 3220f, 115f),
            ),
        )
        val reading = assertNotNull(PhotoPrices.read(PhotoKind.LABEL, label, Chain.LIDL, today, takenOn = today))
        val line = reading.lines.single()
        assertEquals(Cents(149) to Cents(129), line.price to line.offerPrice)
        assertFalse(line.verified) // the unit price only proves the offer's price
        assertEquals("Vemondo Vegane Butter", line.printedName)
        assertEquals(today, reading.day)
    }

    @Test fun turnedPhotosKeepTheirPlaces() {
        val upright = TextFragment("Gurke", TextPoint(100f, 50f), TextPoint(200f, 50f), 20f)
        assertEquals(PhotoArea(100f, 40f, 200f, 60f), upright.area)
        assertEquals(PhotoArea(40f, 100f, 60f, 200f), TextFragment("Gurke", TextPoint(50f, 100f), TextPoint(50f, 200f), 20f).area)
    }

    @Test fun searchWordsAreWhatTheShopsUnderstand() {
        assertEquals("monster ultra white", ReceiptNameMatcher.searchWords("MONSTER ULTRA WHITE 0,5L"))
        assertEquals("joghurt nach", ReceiptNameMatcher.searchWords("JOGHURT NACH GRIEC")) // cut at the end of the line
        assertEquals("eier", ReceiptNameMatcher.searchWords("ZZU_Frei.Eier 10er"))
        assertEquals("milchschn", ReceiptNameMatcher.searchWords("Milchschn. 5x28g"))
    }

    @Test fun aConfirmedPriceIsFoundEverywhere() = runTest {
        repository.setBundesland(Bundesland.WIEN)
        val line = lines().first()
        assertNull(service.suggest(Chain.HOFER, line))
        assertTrue(hoferHits().offers.isEmpty())
        val found = service.find(Chain.HOFER, line, "monster ultra white")
        assertEquals(billaCan.product.key, found.first().key)

        val kept = service.remember(Chain.HOFER, bought, PhotoKind.RECEIPT, line, found.first())
        assertEquals(PriceScope.Seen(bought, onLabel = false), kept.scope)
        assertTrue(PhotoProducts.isOwnKey(kept.product.key))
        val hit = hoferHits().offers.single()
        assertEquals(Cents(169), hit.price)
        assertNull(hit.product.webUrl) // BILLA's page isn't HOFER's
        assertEquals("Kassenbon vom 22.12.2026", availabilityNote(Chain.HOFER, hit.scope, hit.available, today))

        val comparison = PriceCompareService(search).compare(billaCan)
        assertEquals(Chain.HOFER, comparison.cheapest?.chain)
        // next time the same line is known, whatever its name looks like by then
        val again = assertNotNull(service.suggest(Chain.HOFER, line.copy(printedName = "Monster Ultra White")))
        assertTrue(again.confirmed)
        assertEquals(kept.product.key, again.product.key)
    }

    @Test fun anOlderReceiptDoesNotReplaceANewerPrice() = runTest {
        val line = lines().first()
        service.remember(Chain.HOFER, bought, PhotoKind.RECEIPT, line, billaCan.product)
        val counts = service.remember(Chain.HOFER, LocalDate(2026, 11, 2), PhotoKind.RECEIPT, line.copy(price = Cents(149)), billaCan.product)
        assertEquals(Cents(169), counts.price)
        assertEquals(Cents(169), repository.rememberedPrices(Chain.HOFER).single().price)
        service.remember(Chain.HOFER, today, PhotoKind.LABEL, line.copy(price = Cents(179)), billaCan.product)
        assertEquals(Cents(179) to PriceScope.Seen(today, onLabel = true), repository.rememberedPrices(Chain.HOFER).single().let { it.price to it.scope })
        clock.now += 181.days
        assertTrue(repository.rememberedPrices(Chain.HOFER).isEmpty())
    }

    @Test fun whatNoShopListsGetsThePrintedName() = runTest {
        val line = lines()[1]
        val kept = service.remember(Chain.HOFER, bought, PhotoKind.RECEIPT, line, product = null)
        assertEquals(ProductKey(Chain.HOFER, "000000000000106872"), kept.product.key) // HOFER's own number, should it list the milk one day
        assertEquals("1 l", kept.product.quantity?.label())
        assertEquals(1, hoferHits("vollmilch").offers.size)
        val lidlLine = line.copy(articleNumber = null)
        assertTrue(PhotoProducts.isOwnKey(service.remember(Chain.LIDL, bought, PhotoKind.RECEIPT, lidlLine, product = null).product.key))
    }

    @Test fun deletingForgetsPriceAndName() = runTest {
        val line = lines().first()
        val kept = service.remember(Chain.HOFER, bought, PhotoKind.RECEIPT, line, billaCan.product)
        repository.addToBasket(kept)
        assertEquals(1, repository.observeSeenPrices().first().size)
        service.forget(kept.product.key)
        assertTrue(repository.observeSeenPrices().first().isEmpty() && repository.rememberedPrices(Chain.HOFER).isEmpty())
        assertTrue(repository.confirmedNames(Chain.HOFER).entries.isEmpty())
        assertEquals(false, repository.observeBasket().first().single().available)
    }

    @Test fun inTheBasketItStaysUntilTheShopShowsIt() = runTest {
        val refresher = BasketRefresher(repository, sources, clock = clock)
        val kept = service.remember(Chain.LIDL, bought, PhotoKind.RECEIPT, lines().first().copy(articleNumber = null), billaCan.product)
        repository.addToBasket(kept)
        suspend fun row() = repository.observeBasket().first().single()
        repeat(3) {
            clock.now += 1.days
            val report = refresher.refresh()
            assertTrue(report.events.isEmpty() && report.failedChains.isEmpty() && report.checked == 1)
        }
        assertEquals(169L to true, row().priceCents to row().available)

        // Lidl has it on offer, under its own number
        lidl.offers = listOf(offer(Chain.LIDL, "11", "MONSTER Energy Ultra White", "MONSTER", 84).copy(regularPrice = Cents(169)))
        assertEquals(1, refresher.refresh().events.size)
        assertEquals(84L to kept.product.key.asString(), row().priceCents to row().productKey)
        lidl.offers = emptyList()
        repeat(2) { clock.now += 1.days; refresher.refresh() }
        assertEquals(169L to true, row().priceCents to row().available)

        // a newer photo counts at once
        service.remember(Chain.LIDL, LocalDate(2026, 12, 30), PhotoKind.LABEL, lines().first().copy(price = Cents(175)), billaCan.product)
        assertEquals(175L, row().priceCents)
    }

    @Test fun aShopWithoutOnlinePricesAppearsWithThePhotos() = runTest {
        repository.setBundesland(Bundesland.VORARLBERG)
        assertTrue(search.search("monster ultra white").none { it.chain == Chain.SUTTERLUETY })
        service.remember(Chain.SUTTERLUETY, today, PhotoKind.LABEL, lines().first(), billaCan.product)
        val result = search.search("monster ultra white").first { it.chain == Chain.SUTTERLUETY }
        assertEquals(Cents(169) to null, result.offers.single().price to result.error)
    }

    @Test fun theScopeSurvivesTheDatabase() {
        listOf(PriceScope.Seen(bought, onLabel = true), PriceScope.Seen(bought, onLabel = false)).forEach { assertEquals(it, PriceScope.parse(it.asString())) }
        assertEquals(PriceScope.National, PriceScope.parse("receipt:kaputt"))
        assertEquals("Preisschild vom 22.12.2026, kann sich geändert haben", availabilityNote(Chain.HOFER, PriceScope.Seen(bought, true), true, LocalDate(2027, 3, 24)))
    }

    // --- the screen's model ---

    private var changes = 0
    private val asked = mutableListOf<String>()
    private fun TestScope.model() = PhotoPricesModel(
        this,
        today = { today },
        suggest = service::suggest,
        find = { chain, line, query -> asked += query; service.find(chain, line, query) },
        remember = service::remember,
        forget = service::forget,
        onChanged = { changes++ },
    )

    private fun photo(text: PhotoText, takenOn: LocalDate? = null) = Photo(text, picture = null, takenOn)

    @Test fun oneReceiptFromPhotoToPrice() = runTest {
        val model = model()
        model.open()
        model.photoTaken { photo(hofer()) }
        assertTrue(model.isReading)
        runCurrent()
        assertTrue(model.isReady && asked.isEmpty(), "no shop is asked before the user wants to know")
        model.chooseProduct(0)
        runCurrent()
        assertEquals(listOf("monster ultra"), asked) // the cut word is left out
        model.choose(0, model.lines[0].found!!.first())
        runCurrent()
        assertEquals(Cents(169), model.lines[0].remembered?.price)
        assertNull(model.lines[1].remembered)
        model.back() // to the start
        assertTrue(model.isOpen && model.photo == null && changes == 0)
        model.back()
        assertEquals(false to 1, model.isOpen to changes)

        // the same product on the next receipt needs no question
        model.photoTaken { photo(hofer(day = "23.12.2026")) }
        runCurrent()
        assertEquals(PriceScope.Seen(LocalDate(2026, 12, 23), false), model.lines[0].remembered?.scope)
        model.undo(0)
        runCurrent()
        assertNull(model.lines[0].remembered)
        assertTrue(repository.rememberedPrices(Chain.HOFER).isEmpty())
    }

    @Test fun anUnprovenPriceMustBeCompared() = runTest {
        service.remember(Chain.HOFER, LocalDate(2026, 12, 1), PhotoKind.RECEIPT, lines().first(), billaCan.product)
        val model = model()
        model.photoTaken { photo(hofer(total = "9,99")) }
        runCurrent()
        assertNull(model.lines[0].remembered) // known, but the price isn't certain
        assertNotNull(model.lines[0].suggestion)
        model.choose(0, billaCan.product)
        runCurrent()
        assertNull(model.lines[0].remembered)
        model.confirmPrice(0)
        model.choose(0, billaCan.product)
        runCurrent()
        assertEquals(Cents(169), model.lines[0].remembered?.price)
        model.skip(1)
        assertTrue(model.lines[1].skipped)
    }

    @Test fun aReceiptFromAbroadIsRefusedWithAReason() = runTest {
        val model = model()
        val german = hofer().fragments.filter { "HOFER" !in it.text && "ATU" !in it.text } + piece("TSE-Signatur", 50f, 300f, 5000f, 30f)
        model.photoTaken { photo(PhotoText(german)) }
        runCurrent()
        assertNull(model.reading)
        assertTrue(model.lines.isEmpty())
        assertTrue("nicht aus Österreich" in model.message.orEmpty())
        model.choose(Chain.LIDL) // saying the shop doesn't help
        runCurrent()
        assertNull(model.reading)
    }

    @Test fun whatThePhotoDoesNotSayTheUserDoes() = runTest {
        val model = model()
        model.photoTaken { photo(PhotoText(hofer().fragments.filter { "HOFER" !in it.text && "2026" !in it.text })) }
        runCurrent()
        assertFalse(model.isReady)
        model.choose(Chain.HOFER)
        assertFalse(model.isReady)
        model.choose(LocalDate(2027, 1, 1)) // not yet
        assertNull(model.day)
        model.choose(bought)
        runCurrent()
        assertTrue(model.isReady)
        model.choose(LocalDate(2026, 3, 1))
        assertTrue(model.isTooOld && !model.isReady)

        model.photoTaken { null }
        runCurrent()
        assertNotNull(model.message)
        assertFalse(model.isReading)
        model.photoTaken { error("kaputt") }
        runCurrent()
        assertNotNull(model.message)
        model.choose(PhotoKind.LABEL)
        model.photoTaken { photo(hofer(), takenOn = today) }
        runCurrent()
        assertNotNull(model.photo)
    }
}
