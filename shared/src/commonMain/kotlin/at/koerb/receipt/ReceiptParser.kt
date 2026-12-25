package at.koerb.receipt

import at.koerb.model.Cents
import at.koerb.model.Chain
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/**
 * Reads the receipts of HOFER, Lidl and PENNY. Pure.
 *
 * Layouts seen on public receipt photos (Open Prices by Open Food Facts, 2024 to 2026):
 *  - HOFER: "106885 ZZU_ESL Vollmilch 1,59 A", every piece on its own line. Several at once: "3 x 4,49" *above*
 *    "561996 TK Chicken Nuggets 13,47". Weight below ("(N) 0,486 kg x 1,59 EUR/kg"). "Sofortstorno" above a cancelled
 *    line, "Rabatt 50,0% -1,50" below the item, total "HOFER PREIS". The header may contain dates of holiday openings.
 *  - Lidl: "Wraps Vollkorn 1,49 x 3 4,47 A", weight, "Preisvorteil", "Lidl Plus Rabatt" and "Pfand 0,25€" below, total
 *    "zu zahlen". No article numbers. The app's receipt has the same lines; its date may lack the year.
 *  - PENNY: no example found. It belongs to the same group as BILLA, whose receipts have count and weight above the item,
 *    "PFANDARTIKEL" and "Summe", so those are understood too. That PENNY's look like this is only a guess.
 */
object ReceiptParser {
    private const val AMOUNT = """\d{1,4}\s?[.,]\s?\d{2}"""

    private val hofer = Regex("""\bHOFER\s+(?:KG|PREIS)\b|ATU\s?78172745""")
    private val lidl = Regex("""\bLidl\s+(?:Österreich|Osterreich|Plus)\b|ATU\s?37893801""", RegexOption.IGNORE_CASE)
    private val penny = Regex("""\bPENNY\b""")

    private val columnHeader = Regex("""(?:^|\s)EUR$""")
    /** The first line after the items. One of the later ones helps when the total couldn't be read. */
    private val end = Regex(
        """^\W*(?:zu zah|summe|gesamt|total\b|hofer preis|cardholder|kundenbeleg|bezahlt|\d{1,3}\s+artike|visa\b|mastercard|maestro|debit\b|bankomat|karte$|[A-E]\s+\d{1,2}[.,]\d\s?%)""",
        RegexOption.IGNORE_CASE,
    )
    private val subtotal = Regex("""^\W*zwischensumme""", RegexOption.IGNORE_CASE)
    private val totals = listOf("hofer preis", "zu zah", "summe", "gesamt", "total")

    private val articleNumber = Regex("""^\W*([0-9OoIlSBZ/|]{6,8})\s+(\S.*)$""")
    private val brokenNumber = Regex("""^\d{3,6}[^\d\s]\S{0,4}\s+(\S.*)$""")
    private val inlineCount = Regex("""^(.*\S)\s+($AMOUNT)\s*(?:([x×X])\s*(\S{1,3})?|(\d{1,2}))$""")
    private val countAbove = Regex("""^(\d{1,3})\s*(?:stk\.?)?\s*[x×]\s*($AMOUNT)?(?:\s*EUR\s*/\s*stk)?$""", RegexOption.IGNORE_CASE)
    private val weight = Regex("""(\d{1,3})\s?[.,]\s?(\d{3})\s*kg\s*[x×]?\s*($AMOUNT)\s*EUR\s*/\s*\S?g""", RegexOption.IGNORE_CASE)

    /** A weight line, readable or not: "(B) 0,490 kg - (PT) 0,004 kg", "(N) 1,316 Kg x 1,/9 LUR/Kg". */
    private val weightLine = Regex("""^\W*[BN]\)|\d{3}\s*kg\b|/\s*kg\b""", RegexOption.IGNORE_CASE)
    private val cancelled = Regex("""^\W*(?:sofort)?storno""", RegexOption.IGNORE_CASE)
    private val words = Regex("""\p{L}{3}""")
    private val trailingLetter = Regex("""\s+[A-E]$""")

    private val deposit = Regex("""pfand|leergut|\bpf\.\s?fl""", RegexOption.IGNORE_CASE)
    private val offer = Regex("""preisvorteil|aktion""", RegexOption.IGNORE_CASE)
    private val special = Regex("""rabatt|coupon|gutschein|joker|nachlass|korrektur""", RegexOption.IGNORE_CASE)

    /** [code] is the content of the receipt's QR code if it was read. [shop] when the photo doesn't show it and the user said it. */
    fun parse(fragments: List<TextFragment>, today: LocalDate, code: RksvCode? = null, shop: Chain? = null): Receipt? =
        parseRows(ReceiptLayout.rows(fragments), today, code, shop)

    fun parseRows(rows: List<ReceiptRow>, today: LocalDate, code: RksvCode? = null, shop: Chain? = null): Receipt? {
        val chain = shop ?: chainOf(rows) ?: return null
        val header = rows.indexOfFirst { it.price == null && columnHeader.containsMatchIn(it.text) }
        val first = if (header >= 0 && rows.take(header).none { it.price != null }) header + 1 else 0
        val last = rows.indices.firstOrNull { it >= first && end.containsMatchIn(rows[it].text) } ?: afterLastPrice(rows)

        val reader = Items(chain)
        rows.subList(first, maxOf(first, last)).forEach(reader::read)
        reader.finish()
        return Receipt(chain, code?.date ?: dateOf(rows, first, last, today), reader.items, reader.other, code?.total ?: totalOf(rows.drop(last)))
            .takeIf { it.items.isNotEmpty() }
    }

    /** Without a line that ends the items, but the weight of the last one still belongs to it. */
    private fun afterLastPrice(rows: List<ReceiptRow>): Int {
        val after = rows.indexOfLast { it.price != null } + 1
        return after + rows.drop(after).takeWhile { weightLine.containsMatchIn(it.text) }.size
    }

    fun chainOf(rows: List<ReceiptRow>): Chain? {
        val text = rows.joinToString("\n") { it.text }
        return when {
            hofer.containsMatchIn(text) -> Chain.HOFER
            lidl.containsMatchIn(text) -> Chain.LIDL
            // a product or an advertisement could have the word further down
            rows.take(HEADER_ROWS).any { it.price == null && penny.containsMatchIn(it.text) } -> Chain.PENNY
            else -> null
        }
    }

    private fun totalOf(rows: List<ReceiptRow>): Cents? = totals.firstNotNullOfOrNull { label ->
        rows.firstOrNull { it.price != null && it.text.lowercase().contains(label) }?.price
    }

    /** Collects the items line by line. */
    private class Items(private val chain: Chain) {
        val items = mutableListOf<ReceiptItem>()
        val other = mutableListOf<ReceiptAmount>()
        private var count: Pair<Int, Cents?>? = null
        private var countArea: PhotoArea? = null
        private var weighed: Weighed? = null
        private var cancelling = false

        /** The last item was weighed, but its price per kilo couldn't be read (yet): what it cost is no price for a piece. */
        private var weightMissing = false

        /** The line above lost its name. Pieces of it may have ended up in this one, such as half of its article number. */
        private var afterNameless = false

        fun read(row: ReceiptRow) {
            val price = row.price
            if (price == null) readUnpriced(row.text.trim(), row.area) else readPriced(row, price)
        }

        fun finish() {
            val item = items.lastOrNull()
            if (weightMissing && item != null) items[items.lastIndex] = item.copy(unitPrice = null, unsure = true)
            weightMissing = false
        }

        private fun readUnpriced(text: String, area: PhotoArea?) {
            weight.find(text)?.let { m ->
                val line = Weighed(m.groupValues[1].toLong() * 1000 + m.groupValues[2].toLong(), cents(m.groupValues[3]), area)
                val item = items.lastOrNull()
                if (item != null && line.fits(item.total)) {
                    items[items.lastIndex] = item.weighed(line)
                    weightMissing = false
                } else {
                    // above its item, or misread
                    weighed = line
                    weightMissing = chain != Chain.PENNY
                }
                return
            }
            if (weightLine.containsMatchIn(text)) {
                weightMissing = true
                return
            }
            countAbove.find(text)?.let { m ->
                count = m.groupValues[1].toInt() to m.groupValues[2].takeIf { it.isNotEmpty() }?.let(::cents)
                countArea = area
                return
            }
            cancelling = cancelled.containsMatchIn(text)
            // an item whose price couldn't be read: its count must not go to the next one
            if (!cancelling && words.containsMatchIn(text)) {
                count = null
                countArea = null
                weighed = null
            }
        }

        private fun readPriced(row: ReceiptRow, price: Cents) {
            finish()
            val text = row.text.trim().let { if (row.taxLetter == null) it.replace(trailingLetter, "") else it }
            when {
                subtotal.containsMatchIn(text) -> Unit
                text.isEmpty() -> readNameless(price)
                deposit.containsMatchIn(text) -> readDeposit(text, price)
                offer.containsMatchIn(text) || special.containsMatchIn(text) -> readDiscount(text, price, row.area)
                price.value < 0 -> cancel(text, price)
                else -> items += item(text, price, row.unsure || afterNameless).copy(area = row.area and countArea and weighed?.takeIf { it.fits(price) }?.area)
            }
            afterNameless = text.isEmpty()
            count = null
            countArea = null
            weighed = null
            cancelling = false
        }

        private fun readNameless(price: Cents) {
            other += ReceiptAmount("", price)
            items.lastOrNull()?.let { items[items.lastIndex] = it.copy(unsure = true) }
        }

        private fun readDeposit(text: String, price: Cents) {
            val item = items.lastOrNull()
            if (price.value > 0 && item != null) {
                items[items.lastIndex] = item.copy(deposit = item.deposit + price)
            } else {
                other += ReceiptAmount(text, price)
            }
        }

        /** The minus sign is small and sometimes gets lost, so the word decides. */
        private fun readDiscount(text: String, price: Cents, area: PhotoArea?) {
            val off = if (price.value < 0) Cents(-price.value) else price
            val item = items.lastOrNull()
            if (item == null) {
                other += ReceiptAmount(text, Cents(-off.value))
            } else {
                val kind = if (offer.containsMatchIn(text) && '%' !in text) DiscountKind.OFFER else DiscountKind.SPECIAL
                items[items.lastIndex] = item.copy(discounts = item.discounts + Discount(text, off, kind), area = item.area and area)
            }
        }

        private fun cancel(text: String, price: Cents) {
            val (number, name) = numberAndName(text)
            val at = items.indexOfLast { item ->
                if (number != null) item.articleNumber == number else cancelling && (item.name.startsWith(name) || name.startsWith(item.name))
            }
            val item = items.getOrNull(at)
            val left = item?.let { it.total + price }
            when {
                item == null || left == null || left.value < 0 -> other += ReceiptAmount(text, price)
                left.value == 0L -> items.removeAt(at)
                item.unitPrice != null && item.unitPrice.value > 0 && item.count > 1 && left.value % item.unitPrice.value == 0L ->
                    items[at] = item.copy(count = (left.value / item.unitPrice.value).toInt(), total = left)
                else -> items[at] = item.copy(total = left, unsure = true)
            }
        }

        private fun item(text: String, price: Cents, unsure: Boolean): ReceiptItem {
            val (number, label) = numberAndName(text)
            weighed?.takeIf { it.fits(price) }?.let { return ReceiptItem(label, number, 1, null, price, unsure = unsure).weighed(it) }

            val inline = inlineCount.find(label)?.takeIf { m ->
                // without the "x" only when it adds up, because names may end with numbers too
                m.groupValues[3].isNotEmpty() || cents(m.groupValues[2]).value * m.groupValues[5].toLong() == price.value
            }
            val name = inline?.groupValues?.get(1) ?: label
            val each = inline?.let { cents(it.groupValues[2]) } ?: count?.second
            val stated = inline?.let { it.groupValues[4].ifEmpty { it.groupValues[5] }.toIntOrNull() } ?: count?.first
            // the count is a lone digit in the middle of the line and easily gets lost, so the amounts decide
            val counted = if (each != null && each.value > 0 && price.value % each.value == 0L) (price.value / each.value).toInt() else null
            // "0 x" is a misread digit
            val pieces = (counted ?: stated ?: 1).coerceAtLeast(1)
            val single = when {
                each != null -> each
                price.value % pieces == 0L -> Cents(price.value / pieces)
                else -> null
            }
            val contradiction = stated == 0 || (each != null && (counted == null || (stated != null && stated != counted)))
            return ReceiptItem(name, number, pieces, single, price, unsure = unsure || contradiction || single == null)
        }

        private fun numberAndName(text: String): Pair<String?, String> {
            if (chain != Chain.HOFER) return null to text
            val m = articleNumber.find(text)
            if (m == null || m.groupValues[1].count(Char::isDigit) < 4) return null to (brokenNumber.find(text)?.groupValues?.get(1) ?: text)
            val (raw, name) = m.destructured
            val digits = raw.map { DIGITS[it] ?: it }.joinToString("")
            return digits.takeIf { it.all(Char::isDigit) } to name
        }
    }

    private class Weighed(val grams: Long, val perKilo: Cents, val area: PhotoArea?) {
        /** One cent of tolerance for how the till rounds. */
        fun fits(total: Cents): Boolean = (grams * perKilo.value + 500) / 1000 - total.value in -1L..1L
    }

    private fun ReceiptItem.weighed(by: Weighed) = copy(count = 1, unitPrice = null, pricePerKilo = by.perKilo, area = area and by.area)

    // --- date ---

    /** The phone's text recognition puts in a stray comma now and then ("25.12.,2026"). */
    private val numeric = Regex("""(?<![\d.,])(\d{1,2})[.,]{1,2}(\d{1,2})[.,]{1,2}(\d{4}|\d{2})(?!\d)""")
    private val compact = Regex("""(?<!\d)(20\d{2})(\d{2})(\d{2})\s+\d{6}(?!\d)""")
    private val title = Regex("""^(\d{1,2})\.\s*(\p{L}{3,9})(?:\s+(\d{4}))?$""")
    private val validity = Regex("""\b(?:gültig|bis|von|vom|ab)\b""", RegexOption.IGNORE_CASE)
    private val months = listOf("jän", "feb", "mär", "apr", "mai", "jun", "jul", "aug", "sep", "okt", "nov", "dez")

    /**
     * Only from below the items, from a line that says "Datum", or from the title of the shop's app: HOFER's header may
     * announce "Vom 22.12.2024 - 21.04.2025 haben unsere Filialen …".
     */
    private fun dateOf(rows: List<ReceiptRow>, first: Int, last: Int, today: LocalDate): LocalDate? {
        fun plausible(date: LocalDate?) = date?.takeIf { it <= today && it > today.minus(DatePeriod(years = MAX_AGE_YEARS)) }
        val below = rows.drop(last) + rows.filter { it.text.contains("Datum", ignoreCase = true) }
        below.filterNot { validity.containsMatchIn(it.text) }.forEach { row ->
            numeric.find(row.text)?.destructured?.let { (d, m, y) -> plausible(date(if (y.length == 2) "20$y" else y, m, d))?.let { return it } }
            compact.find(row.text)?.destructured?.let { (y, m, d) -> plausible(date(y, m, d))?.let { return it } }
        }
        val above = if (first > 0) first else rows.indexOfFirst { it.price != null }
        return rows.take(above.coerceIn(0, HEADER_ROWS)).firstNotNullOfOrNull { row ->
            val (day, name, year) = title.find(row.text.trim())?.destructured ?: return@firstNotNullOfOrNull null
            val month = months.indexOfFirst { name.lowercase().startsWith(it) || (it == "jän" && name.lowercase().startsWith("jan")) } + 1
            if (month == 0) return@firstNotNullOfOrNull null
            // Lidl's app leaves the year out while it is the current one
            val years = if (year.isEmpty()) listOf(today.year, today.year - 1) else listOf(year.toInt())
            years.firstNotNullOfOrNull { plausible(date("$it", "$month", day)) }
        }
    }

    private fun date(year: String, month: String, day: String): LocalDate? =
        runCatching { LocalDate(year.toInt(), month.toInt(), day.toInt()) }.getOrNull()

    private fun cents(text: String): Cents = Cents(text.filter(Char::isDigit).toLong())

    private const val HEADER_ROWS = 8
    private const val MAX_AGE_YEARS = 3

    private val DIGITS = mapOf('O' to '0', 'o' to '0', 'I' to '1', 'l' to '1', '|' to '1', 'S' to '5', 'B' to '8', 'Z' to '2')
}
