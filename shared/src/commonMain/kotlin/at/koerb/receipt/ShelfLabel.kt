package at.koerb.receipt

import at.koerb.model.Cents
import at.koerb.model.Quantity
import at.koerb.model.QuantityParser
import kotlin.math.abs

/** What a price label on the shelf says. */
data class ShelfLabel(
    val price: Cents,
    /** The crossed-out price next to an offer. */
    val regularPrice: Cents?,
    /** Brand, name and size as printed, for choosing the product. */
    val lines: List<String>,
    val size: Quantity?,
    /** Six digits at HOFER and PENNY, seven at Lidl. HOFER's is the one on the receipt, see [ArticleNumbers]. */
    val articleNumber: String?,
    /** The price fits size and unit price on the same label, so no digit was misread. */
    val verified: Boolean,
    val area: PhotoArea? = null,
)

/**
 * Reads a photographed shelf label. Pure. Seen on public photos (Open Prices by Open Food Facts):
 *  - HOFER (electronic, two layouts): price on top, then brand, name and size, "5,96/kg" and the article number at the
 *    bottom; or brand, name and size, the price at the right with "15,12/kg" below it, the article number at the bottom.
 *  - Lidl (electronic): brand, name and size, the price at the bottom right, "1 KG = 5.16" below it.
 *  - PENNY (paper, one photo of 2024): name, size, "statt 2.39€ 1 kg = 5.31€" above the price, "1 kg = 5.09 €" below.
 * The packages around the label are full of text too, so everything is looked for near the price.
 */
object ShelfLabelParser {
    private const val AMOUNT = """\d{1,3}[.,]\d{2}"""
    private val onlyPrice = Regex("""^($AMOUNT)\s?€?$""")
    /** A price of which not every digit could be read, such as "+,99". */
    private val brokenPrice = Regex("""^\S{1,3}[.,]\S{2}\s?€?$""")
    private val instead = Regex("""\bstatt\s+($AMOUNT)""", RegexOption.IGNORE_CASE)
    private val perUnit = Regex("""($AMOUNT)\s?€?/\s*(?:$AMOUNT\s*/\s*)?(100\s*)?(kg|g|ml|l)\b""", RegexOption.IGNORE_CASE)
    private val unitEquals = Regex("""\b(1|100)\s*(kg|g|l|ml)\s*=\s*($AMOUNT)""", RegexOption.IGNORE_CASE)
    private val size = Regex("""(?:\d+\s*x\s*)?\d+(?:[.,]\d+)?\s*(?:kg|g|ml|cl|l|stk|stück)\b""", RegexOption.IGNORE_CASE)
    private val number = Regex("""(?<![\d.,])\d{6,7}(?![\d.,])""")
    private val letters = Regex("""\p{L}{3,}""")
    private val lowest = Regex("""niedrigster|tage-preis""", RegexOption.IGNORE_CASE)

    /** null when no price can be read: take another photo. The label doesn't name the shop. */
    fun parse(fragments: List<TextFragment>): ShelfLabel? {
        // the biggest amount that stands alone is the price
        val main = fragments.filter { onlyPrice.matches(it.text.trim()) }.maxByOrNull { it.height } ?: return null
        // otherwise the crossed-out price above it would be taken for the current one
        if (fragments.any { it.height > main.height && brokenPrice.matches(it.text.trim()) }) return null
        val price = amountOf(main)
        val area = Area.around(main, fragments)
        val near = fragments.filter { it !== main && it.height < main.height && area.contains(it) }

        val sizes = near.filterNot { perUnit.containsMatchIn(it.text) || unitEquals.containsMatchIn(it.text) }
            .flatMap { f -> size.findAll(f.text).mapNotNull { QuantityParser.parse(it.value) } }.distinct()
        val unitPrices = near.flatMap { f -> unitPrices(f.text) }
        val fitting = sizes.firstOrNull { s -> unitPrices.any { it.fits(s, price) } }

        val other = near.firstNotNullOfOrNull { f -> instead.find(f.text)?.groupValues?.get(1)?.let(::cents) }
            ?: near.filter { onlyPrice.matches(it.text.trim()) && it.height > main.height / 5 }.map(::amountOf).firstOrNull { it > price }
        val lines = near
            .filter { letters.containsMatchIn(it.text) && listOf(perUnit, unitEquals, instead, lowest).none { r -> r.containsMatchIn(it.text) } }
            .filter { area.nameBelow || it.start.y < main.start.y }
            .sortedBy { it.start.y }.map { it.text.trim() }
        return ShelfLabel(
            price = price,
            regularPrice = other?.takeIf { it > price },
            lines = lines,
            size = fitting ?: sizes.singleOrNull(),
            articleNumber = near.sortedByDescending { it.start.y }.firstNotNullOfOrNull { number.find(it.text)?.value },
            verified = fitting != null,
            area = near.fold(main.area) { all, f -> all + f.area },
        )
    }

    /**
     * Where the rest of the label is, in heights of the price. HOFER prints everything below the price and starts it at the
     * same edge. On other labels the name is above the price, which stands at the right.
     */
    private class Area(val left: Float, val right: Float, val top: Float, val bottom: Float, val nameBelow: Boolean) {
        fun contains(f: TextFragment): Boolean = f.start.x in left..right && f.start.y in top..bottom

        companion object {
            fun around(price: TextFragment, all: List<TextFragment>): Area {
                val h = price.height
                val x = price.start.x
                val y = price.start.y
                val below = all.any { perUnit.containsMatchIn(it.text) && abs(it.start.x - x) < 0.6f * h && it.start.y - y in h..2.8f * h }
                return if (below) {
                    Area(x - 0.5f * h, price.end.x + 3f * h, y - 0.4f * h, y + 2.8f * h, nameBelow = true)
                } else {
                    Area(x - 5.2f * h, price.end.x + 0.3f * h, y - 3.8f * h, y + 1.35f * h, nameBelow = false)
                }
            }
        }
    }

    private class PerUnit(val cents: Cents, val per: Quantity) {
        /** Both are rounded to a cent, so they may differ by what that makes out for this size. */
        fun fits(size: Quantity, price: Cents): Boolean {
            val exact = per.unitPrice(cents) ?: return false
            val expected = size.unitPrice(price) ?: return false
            val tolerance = 0.5 * exact.price.value / cents.value.coerceAtLeast(1) + 0.5 * size.unit.basisAmount / size.amount
            return exact.basis == expected.basis && abs(exact.price.value - expected.price.value) <= tolerance + 1
        }
    }

    private fun unitPrices(text: String): List<PerUnit> =
        perUnit.findAll(text).flatMap { m ->
            val per = QuantityParser.parse("${if (m.groupValues[2].isEmpty()) 1 else 100} ${m.groupValues[3]}") ?: return@flatMap emptyList()
            // "0.80/1.00/100 g" and "10,98/kg/9,15/kg": one price per kind
            Regex(AMOUNT).findAll(m.value).map { PerUnit(cents(it.value), per) }.toList()
        }.toList() + unitEquals.findAll(text).mapNotNull { m ->
            QuantityParser.parse("${m.groupValues[1]} ${m.groupValues[2]}")?.let { PerUnit(cents(m.groupValues[3]), it) }
        }

    private fun amountOf(fragment: TextFragment): Cents = cents(onlyPrice.find(fragment.text.trim())!!.groupValues[1])

    private fun cents(text: String): Cents = Cents(text.filter(Char::isDigit).toLong())
}
