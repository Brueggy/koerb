package at.koerb

import at.koerb.model.BaseUnit
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.model.QuantityParser
import at.koerb.receipt.ArticleNumbers
import at.koerb.receipt.Confidence
import at.koerb.receipt.ConfirmedNames
import at.koerb.receipt.DiscountKind
import at.koerb.receipt.Receipt
import at.koerb.receipt.ReceiptLayout
import at.koerb.receipt.ReceiptNameMatcher
import at.koerb.receipt.ReceiptParser
import at.koerb.receipt.RksvCode
import at.koerb.receipt.ShelfLabelParser
import at.koerb.receipt.TextFragment
import at.koerb.receipt.TextPoint
import kotlinx.datetime.LocalDate
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * All receipts and labels here are made up. Their layout and the recognition mistakes in them are modelled on real public
 * photos of HOFER and Lidl receipts and labels (Open Prices by Open Food Facts); goods, amounts, dates and codes are not
 * taken from any single one. No PENNY receipt was at hand, so its layout is an assumption, see [pennyLayoutIsAssumed].
 */
class ReceiptTest {
    private val today = LocalDate(2026, 12, 23)

    /**
     * One printed line per text line, "name | price". Like the recogniser, this makes two pieces of it. [curl] moves the
     * price column against the names: by that many lines at the top, by the opposite at the bottom.
     */
    private fun photo(text: String, curl: Float = 0f): List<TextFragment> {
        val lines = text.trimIndent().lines()
        return lines.flatMapIndexed { i, line ->
            val (name, price) = line.split("|").map { it.trim() }.let { it[0] to it.getOrNull(1).orEmpty() }
            val y = 100f + i * LINE
            val shift = if (lines.size < 2) 0f else curl * LINE * (2f * i / (lines.size - 1) - 1)
            listOfNotNull(
                piece(name, 50f, 50f + name.length * 20f, y).takeIf { name.isNotEmpty() },
                piece(price, 800f, 950f, y + shift).takeIf { price.isNotEmpty() },
            )
        }
    }

    private fun piece(text: String, x: Float, end: Float, y: Float, height: Float = 30f) = TextFragment(text, TextPoint(x, y), TextPoint(end, y), height)

    private fun read(text: String, curl: Float = 0f, code: RksvCode? = null, shop: Chain? = null): Receipt? =
        ReceiptParser.parse(photo(text, curl), today, code, shop)

    private val hofer = """
        HOFER KG
        ATU78172745
        | EUR
        106872 Vollmilch 1L | 1,29 A
        3 x 0,69 |
        166741 Gurke | 2,07 A
        166924 Apfel rot lose | 0,97 A
        (B) 0,490 kg - (PT) 0,004 kg
        (N) 0,486 kg x 1,99 EUR/kg
        110597 Teebutter 250g | 2,39 A
        HOFER PREIS | 6,72
        6 Artikel
        Visa | 6,72
        A 10,0% Netto 6,11 MwSt | 0,61
        20.12.2026/
    """

    @Test fun hoferReceipt() {
        val receipt = assertNotNull(read(hofer))
        assertEquals(Chain.HOFER, receipt.chain)
        assertEquals(LocalDate(2026, 12, 20), receipt.date)
        assertEquals(listOf("106872", "166741", "166924", "110597"), receipt.items.map { it.articleNumber })
        assertEquals(listOf("Vollmilch 1L", "Gurke", "Apfel rot lose", "Teebutter 250g"), receipt.items.map { it.name })
        assertEquals(Cents(672), receipt.total)
        assertEquals(true, receipt.addsUp)

        val (milk, cucumber, apple) = receipt.items
        assertEquals(Cents(129), milk.unitPrice)
        assertEquals(3 to Cents(69), cucumber.count to cucumber.unitPrice)
        assertNull(apple.unitPrice)
        assertEquals(Cents(199), apple.pricePerKilo)
        assertTrue(receipt.prices().all { it.verified })
        assertEquals(listOf(false, false, true, false), receipt.prices().map { it.perKilo })
    }

    @Test fun curledPaperKeepsEveryPriceWithItsName() {
        val lines = (1..14).joinToString("\n") { "1000${it + 10} Ware ${"abcdefghijklmn"[it - 1]}xy | 1,${it + 10} A" }
        val text = "HOFER KG\n$lines"
        for (curl in listOf(-0.9f, -0.5f, 0.5f, 0.9f)) {
            val items = assertNotNull(ReceiptParser.parse(photo(text, curl), today)).items
            assertEquals((11..24).map { Cents(100L + it) }, items.map { it.total }, "curl $curl")
        }
    }

    @Test fun aPhotoTakenSidewaysIsTurned() {
        for (degrees in listOf(90, 180, -90, 7)) {
            val a = degrees * 3.14159265 / 180
            fun turn(p: TextPoint) = TextPoint((p.x * cos(a) - p.y * sin(a)).toFloat(), (p.x * sin(a) + p.y * cos(a)).toFloat())
            val receipt = ReceiptParser.parse(photo(hofer).map { it.copy(start = turn(it.start), end = turn(it.end)) }, today)
            assertEquals(true, receipt?.addsUp, "$degrees degrees")
        }
    }

    @Test fun nameAndPriceReadAsOnePiece() {
        val rows = ReceiptLayout.rows(
            listOf(
                piece("110597 Teebutter 250g 2,39 A", 50f, 950f, 100f),
                piece("106872 Vollmilch 1L", 50f, 400f, 140f), piece("1:29", 800f, 910f, 140f), piece("A", 930f, 950f, 142f),
            ),
        )
        assertEquals(listOf("110597 Teebutter 250g" to Cents(239), "106872 Vollmilch 1L" to Cents(129)), rows.map { it.text to it.price })
        assertEquals(listOf<Char?>('A', 'A'), rows.map { it.taxLetter })
    }

    @Test fun misreadDigitIsNeverVerified() {
        val receipt = assertNotNull(read(hofer.replace("| 1,29 A", "| 1,23 A")))
        assertEquals(false, receipt.addsUp)
        assertTrue(receipt.prices().none { it.verified })
    }

    @Test fun withoutATotalNothingIsVerified() {
        val receipt = assertNotNull(read(hofer.substringBefore("HOFER PREIS").trimEnd()))
        assertNull(receipt.addsUp)
        assertEquals(4, receipt.items.size)
        assertTrue(receipt.prices().none { it.verified })
    }

    @Test fun codeGivesDateAndTotalWhenTheyCannotBeRead() {
        val code = assertNotNull(RksvCode.parse("_R1-AT3_KASSE-1_77_2026-12-19T10:11:12_0,00_6,72_0,00_0,00_0,00_abc=_1a2b_def=_ghi="))
        assertEquals(LocalDate(2026, 12, 19) to Cents(672), code.date to code.total)
        val receipt = assertNotNull(read(hofer.substringBefore("HOFER PREIS").trimEnd(), code = code))
        assertEquals(LocalDate(2026, 12, 19), receipt.date)
        assertEquals(true, receipt.addsUp)
    }

    @Test fun otherCodesAreNoReceiptCodes() {
        assertNull(RksvCode.parse("https://example.org/_R1-AT3_x"))
        assertNull(RksvCode.parse("_R1-AT3_KASSE-1_77_2026-12-19T10:11:12_0,00_6,72"))
        assertNull(RksvCode.parse(""))
    }

    @Test fun weightThatCannotBeReadLeavesNoPiecePrice() {
        val receipt = assertNotNull(read(hofer.replace("(N) 0,486 kg x 1,99 EUR/kg", "(N) 0,486 Kg x 1,/9 LUR/Kg")))
        val apple = receipt.items.single { it.articleNumber == "166924" }
        assertNull(apple.unitPrice)
        assertTrue(apple.unsure)
        // the sum is still right, but 0,97 is no price of an apple
        assertEquals(true, receipt.addsUp)
        assertTrue(receipt.prices().none { it.articleNumber == "166924" })
    }

    @Test fun weightOfTheLastItemOnACutPhoto() {
        val items = assertNotNull(
            read(
                """
                110655 Pizzateig 600g | 1,99 A
                166633 Rispentomaten | 0,69 A
                (B) 0,234 kg - (PT) 0,004 kg
                (N) 0,230 kg x 2,99 EUR/kg
                """,
                shop = Chain.HOFER,
            ),
        ).items
        assertEquals(Cents(299), items.last().pricePerKilo)
        assertNull(items.last().unitPrice)
    }

    @Test fun cancelledAndReducedGoods() {
        val receipt = assertNotNull(
            read(
                """
                HOFER KG
                | EUR
                740129 Tortilla Wraps | 1,69 A
                Sofortstorno
                - 740129 Tortilla Wraps | -1,69 A
                564880 Vegane Laibchen | 3,00 A
                Rabatt 50,0% | -1,50 A
                HOFER PREIS | 1,50
                """,
            ),
        )
        val item = receipt.items.single()
        assertEquals(listOf(DiscountKind.SPECIAL), item.discounts.map { it.kind })
        assertEquals(true, receipt.addsUp)
        // half price because it expires soon: the shop's price is still the full one
        assertEquals(Cents(300), receipt.prices().single().price)
        assertNull(receipt.prices().single().regularPrice)
    }

    @Test fun depositIsNoPartOfThePrice() {
        val receipt = assertNotNull(
            read(
                """
                HOFER KG
                | EUR
                Pfandrückg Bon EW | -0,50 C
                648678 Coca Cola 1,5l | 2,39 B
                80000472 Einweg Pfand | 0,25 C
                HOFER PREIS | 2,14
                """,
            ),
        )
        val cola = receipt.items.single()
        assertEquals(Cents(239) to Cents(25), cola.unitPrice to cola.deposit)
        assertEquals(Cents(-50), receipt.other.single().amount)
        assertEquals(true, receipt.addsUp)
    }

    @Test fun aLostNameMakesItsNeighboursUnsure() {
        val receipt = assertNotNull(
            read(
                """
                HOFER KG
                | EUR
                110655 Pizzateig 600g | 1,99 A
                | 1,29 A
                106885 Vollmilch | 1,59 A
                166741 Gurke | 0,99 A
                HOFER PREIS | 5,86
                """,
            ),
        )
        assertEquals(true, receipt.addsUp)
        assertEquals(Cents(129), receipt.other.single().amount)
        assertEquals(mapOf<String?, Boolean>("110655" to false, "106885" to false, "166741" to true), receipt.prices().associate { it.articleNumber to it.verified })
    }

    @Test fun countOfAnItemWithoutPriceDoesNotReachTheNext() {
        val items = assertNotNull(
            read(
                """
                HOFER KG
                | EUR
                2 x 0,99
                100930 Topfengolatsche |
                108057 Eier 10er | 2,99 A
                166741 Gurke | 0,99 A
                """,
            ),
        ).items
        assertEquals(listOf(1, 1), items.map { it.count })
        assertEquals(Cents(299), items.first().unitPrice)
    }

    @Test fun misreadCountsOfZero() {
        val items = assertNotNull(
            read(
                """
                HOFER KG
                | EUR
                0 x
                166741 Gurke | 2,07 A
                3 x 0,00
                110597 Teebutter | 0,05 A
                - 110597 Teebutter | -0,01 A
                """,
            ),
        ).items
        assertEquals(listOf("166741", "110597"), items.map { it.articleNumber })
        assertTrue(items.all { it.unsure })
    }

    @Test fun garbledArticleNumbers() {
        val items = assertNotNull(
            read(
                """
                HOFER KG
                I0O956 Kornspitz | 0,79 A
                62642šęŚ Rispentomaten | 2,99 A
                166741 Gurke | 0,99 A
                """,
            ),
        ).items
        assertEquals(listOf("100956", null, "166741"), items.map { it.articleNumber })
        assertEquals(listOf("Kornspitz", "Rispentomaten", "Gurke"), items.map { it.name })
    }

    private val lidl = """
        Lidl Österreich GmbH
        | EUR
        Wraps Vollkorn 1,49 x 3 | 4,47 A
        Tortellini 500g | 3,29 A
        Preisvorteil | -0,50
        Eisbergsalat | 1,19 A
        Lidl Plus Rabatt | -0,12
        Wasser prickelnd 1,5l | 0,35 B
        Pfand 0,25€ | 0,25 E
        Bananen | 1,42 A
        0,952 kg x 1,49 EUR/kg
        zu zahlen | 10,35
        Karte | 10,35
        Datum: 18.12.26 Zeit: 17:05
    """

    @Test fun lidlReceipt() {
        val receipt = assertNotNull(read(lidl))
        assertEquals(Chain.LIDL, receipt.chain)
        assertEquals(LocalDate(2026, 12, 18), receipt.date)
        assertEquals(true, receipt.addsUp)
        val prices = receipt.prices().associateBy { it.receiptName }
        assertEquals(Cents(149), prices.getValue("Wraps Vollkorn").price)
        assertEquals(Cents(279) to Cents(329), prices.getValue("Tortellini 500g").let { it.price to it.regularPrice })
        // only with the app, so not what the shop charges everybody
        assertEquals(Cents(119) to null, prices.getValue("Eisbergsalat").let { it.price to it.regularPrice })
        assertEquals(Cents(35), prices.getValue("Wasser prickelnd 1,5l").price)
        assertTrue(prices.getValue("Bananen").perKilo)
        assertTrue(prices.values.all { it.verified && it.articleNumber == null })
    }

    @Test fun lidlCountWithoutItsX() {
        val receipt = assertNotNull(read(lidl.replace("1,49 x 3", "1,49 3")))
        assertEquals("Wraps Vollkorn" to 3, receipt.items.first().let { it.name to it.count })
        // "1,5l" and other numbers in names are no counts
        assertEquals(1, receipt.items.single { it.name.startsWith("Wasser") }.count)
    }

    @Test fun lidlAppLeavesTheYearOut() {
        fun date(title: String) = read("$title\nLidl Plus\nEisbergsalat | 1,19 A\nZitronen | 0,39 A")?.date
        assertEquals(LocalDate(2026, 7, 16), date("16. Juli"))
        assertEquals(LocalDate(2025, 12, 28), date("28. Dezember"))
        assertEquals(LocalDate(2025, 1, 3), date("3. Jänner 2025"))
    }

    /** "25.12.,2026" is what the phone read from a clean receipt. */
    @Test fun strayCommasInTheDate() {
        listOf("20.12.,2026", "20,12.2026", "20.12,26").forEach { read ->
            assertEquals(LocalDate(2026, 12, 20), read(hofer.replace("20.12.2026/", read))?.date, read)
        }
        assertNull(read(hofer.replace("20.12.2026/", "A 10,00 1,08 26"))?.date)
    }

    @Test fun openingHoursInTheHeaderAreNoDate() {
        val receipt = assertNotNull(read("Vom 22.12.2026 - 02.01.2027 haben wir länger offen\n" + hofer.trimIndent().replace("20.12.2026/", "")))
        assertNull(receipt.date)
    }

    /** Assumed from BILLA, which belongs to the same group. To be replaced as soon as there is a real PENNY receipt. */
    @Test fun pennyLayoutIsAssumed() {
        val receipt = assertNotNull(
            read(
                """
                PENNY Markt
                | EUR
                2 x 0,99
                Penne Rigate | 1,98 A
                0,500 kg x 1,98 EUR/kg
                Bananen | 0,99 A
                Eistee 1,5l | 1,29 B
                PFANDARTIKEL | 0,25 D
                Summe | 4,51
                """,
            ),
        )
        assertEquals(Chain.PENNY, receipt.chain)
        assertEquals(listOf("Penne Rigate" to Cents(99), "Bananen" to null, "Eistee 1,5l" to Cents(129)), receipt.items.map { it.name to it.unitPrice })
        assertEquals(Cents(198), receipt.items[1].pricePerKilo)
        assertEquals(true, receipt.addsUp)
    }

    @Test fun otherShopsAreLeftAlone() {
        assertNull(read("BILLA AG\nVollmilch | 1,59 A\nSumme | 1,59"))
        assertNull(read("SPAR\nPENNY LANE CD | 9,99 B\nSumme | 9,99"))
        assertNull(ReceiptParser.parse(emptyList(), today))
    }

    // --- which product a line means ---

    private fun product(chain: Chain, id: String, name: String, brand: String?, size: String?) =
        Product(ProductKey(chain, id), name, brand, size?.let(QuantityParser::parse))

    private val products = listOf(
        product(Chain.BILLA, "1", "Coca-Cola", "Coca-Cola", "1.5 l"),
        product(Chain.BILLA, "2", "Coca-Cola Zero", "Coca-Cola", "1.5 l"),
        product(Chain.BILLA, "3", "Spaghetti N°5", "Barilla", "500 g"),
        product(Chain.SPAR, "4", "Teebutter", "S-Budget", "250 g"),
        product(Chain.HOFER, "000000000000110597", "Österreichische Teebutter", "Milsani", "250 g"),
        product(Chain.HOFER, "000000000000106885", "Bergbauern Vollmilch", "Zurück zum Ursprung", "1 l"),
    )

    @Test fun articleNumberOnTheReceiptIsTheOneOfTheSite() {
        val best = ReceiptNameMatcher.rank(Chain.HOFER, "Teebutter 250g", "110597", products).first()
        assertEquals("Milsani" to Confidence.CERTAIN, best.product.brand to best.confidence)
        // a misread digit can lead to another article: the name must agree
        assertTrue(ReceiptNameMatcher.rank(Chain.HOFER, "Gurke", "110597", products).none { it.confidence == Confidence.CERTAIN })
        // Lidl's receipts have no such numbers, and another shop's id is no article number of HOFER
        assertNull(ArticleNumbers.of(ProductKey(Chain.BILLA, "000000000000110597")))
        assertEquals("110597", ArticleNumbers.of(ArticleNumbers.hoferKey("110597")))
    }

    @Test fun shortenedNames() {
        fun best(name: String) = ReceiptNameMatcher.rank(Chain.LIDL, name, null, products).firstOrNull()
        assertEquals("3" to Confidence.LIKELY, best("Barilla Spaghetti")?.let { it.product.key.chainProductId to it.confidence })
        assertEquals("1", best("Coca Cola 1,5l")?.product?.key?.chainProductId)
        assertEquals("2", best("Coca Cola Zero 1,5l")?.product?.key?.chainProductId)
        assertEquals("Zurück zum Ursprung", best("ZZU_ESL Vollmilch")?.product?.brand)
        assertNull(best("Pfirsich"))
        // no brand on the receipt: a dozen products could be meant, so the user has to choose
        assertEquals(Confidence.POSSIBLE, best("Teebutter 250g")?.confidence)
    }

    @Test fun confirmedNamesAreRemembered() {
        val butter = products[3].key
        val names = ConfirmedNames().confirm(Chain.LIDL, "Teebutter 250g", null, butter)
        assertEquals(butter to Confidence.CERTAIN, ReceiptNameMatcher.rank(Chain.LIDL, "TEEBUTTER 250G", null, products, names).first().let { it.product.key to it.confidence })
        assertTrue(names.find(Chain.HOFER, "Teebutter 250g", null).isEmpty())
        assertEquals(1, names.confirm(Chain.LIDL, "Teebutter 250g", null, butter).entries.size)
        assertTrue(names.forget(Chain.LIDL, "Teebutter 250g", null, butter).entries.isEmpty())

        // HOFER changes names and keeps the number
        val gouda = ProductKey(Chain.BILLA, "9")
        val byNumber = ConfirmedNames().confirm(Chain.HOFER, "Gouda Scheiben", "483272", gouda)
        assertEquals(setOf(gouda), byNumber.find(Chain.HOFER, "Gouda Sch.250/200g", "483272"))
        assertTrue(byNumber.find(Chain.HOFER, "Vollmilch", "483272").isEmpty())
    }

    // --- shelf labels ---

    private val hoferLabel = listOf(
        piece("1,49", 400f, 840f, 440f, 190f), piece("MILSANI", 400f, 570f, 540f, 35f), piece("Österreichische Teebutter", 390f, 1230f, 600f, 55f),
        piece("250 g", 385f, 500f, 700f, 38f), piece("5,96/kg L/ö 110597", 380f, 1280f, 850f, 100f),
    )

    @Test fun hoferLabels() {
        val label = assertNotNull(ShelfLabelParser.parse(hoferLabel))
        assertEquals(Cents(149) to null, label.price to label.regularPrice)
        assertEquals(listOf("MILSANI", "Österreichische Teebutter"), label.lines)
        assertEquals(Quantity(250.0, BaseUnit.GRAM) to "110597", label.size to label.articleNumber)
        assertTrue(label.verified)

        // the second layout has the name above the price
        val other = assertNotNull(
            ShelfLabelParser.parse(
                listOf(
                    piece("HAPPY HARVEST", 60f, 750f, 160f, 60f), piece("Maroni", 60f, 580f, 360f, 110f), piece("125 g", 60f, 350f, 480f, 55f),
                    piece("1,89", 1050f, 1700f, 640f, 250f), piece("154370", 480f, 720f, 890f, 50f), piece("15,12/kg", 1310f, 1710f, 870f, 90f),
                ),
            ),
        )
        assertEquals(listOf("HAPPY HARVEST", "Maroni"), other.lines)
        assertEquals("154370" to true, other.articleNumber to other.verified)
    }

    @Test fun misreadLabelIsNotVerified() {
        val label = assertNotNull(ShelfLabelParser.parse(hoferLabel.map { if (it.text == "1,49") it.copy(text = "1,19") else it }))
        assertEquals(Cents(119), label.price)
        assertFalse(label.verified)
    }

    private val lidlLabel = listOf(
        piece("Vemondo", 630f, 1080f, 1670f, 87f), piece("Vegane Butter", 610f, 1440f, 1830f, 120f), piece("250 g", 630f, 880f, 2210f, 95f),
        piece("-13%", 2180f, 2790f, 2430f, 260f), piece("1.49", 1920f, 2190f, 2640f, 115f), piece("1.29", 2030f, 2780f, 2910f, 365f),
        piece("1 KG = 5.16", 2440f, 3010f, 3220f, 115f), piece("7162037", 480f, 840f, 3365f, 87f),
    )

    @Test fun lidlLabelWithOffer() {
        val label = assertNotNull(ShelfLabelParser.parse(lidlLabel))
        assertEquals(Cents(129) to Cents(149), label.price to label.regularPrice)
        assertEquals("7162037", label.articleNumber)
        assertTrue(label.verified)
    }

    @Test fun crossedOutPriceIsNotTakenForAnUnreadableOne() {
        assertNull(ShelfLabelParser.parse(lidlLabel.map { if (it.text == "1.29") it.copy(text = "+.29") else it }))
        assertNull(ShelfLabelParser.parse(emptyList()))
    }

    private companion object {
        const val LINE = 40f
    }
}
