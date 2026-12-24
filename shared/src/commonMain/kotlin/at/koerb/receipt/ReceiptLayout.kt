package at.koerb.receipt

import at.koerb.model.Cents
import kotlin.math.abs
import kotlin.math.sqrt

data class TextPoint(val x: Float, val y: Float)

/** A part of the photo, in its pixels: shown to the user next to what was read there. */
data class PhotoArea(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    operator fun plus(other: PhotoArea?): PhotoArea = if (other == null) this else
        PhotoArea(minOf(left, other.left), minOf(top, other.top), maxOf(right, other.right), maxOf(bottom, other.bottom))
}

/** The smallest part of the photo that shows both. */
internal infix fun PhotoArea?.and(other: PhotoArea?): PhotoArea? = this?.plus(other) ?: other

/**
 * A piece of text as an on-device recogniser returns it (ML Kit: `Text.Line` with its `cornerPoints`). [start] and
 * [end] are the middles of its left and right edge, in pixels. Recognisers cut a receipt line at wide gaps, so a name
 * and its price usually arrive as two pieces.
 */
data class TextFragment(val text: String, val start: TextPoint, val end: TextPoint, val height: Float) {
    /** Where it is in the photo, also when the text is turned later to be read. */
    var area: PhotoArea = areaOf(start, end, height)
        private set

    /** The same piece of the photo with other text or at another place in the turned picture. */
    internal fun changed(text: String = this.text, start: TextPoint = this.start, end: TextPoint = this.end) =
        TextFragment(text, start, end, height).also { it.area = area }

    companion object {
        private fun areaOf(start: TextPoint, end: TextPoint, height: Float): PhotoArea {
            val length = distance(start, end).coerceAtLeast(1f)
            // half the height, at a right angle to the text
            val x = (end.y - start.y) / length * height / 2
            val y = (end.x - start.x) / length * height / 2
            val xs = listOf(start.x - x, start.x + x, end.x - x, end.x + x)
            val ys = listOf(start.y - y, start.y + y, end.y - y, end.y + y)
            return PhotoArea(xs.min(), ys.min(), xs.max(), ys.max())
        }

        fun ofCorners(text: String, topLeft: TextPoint, topRight: TextPoint, bottomRight: TextPoint, bottomLeft: TextPoint) = TextFragment(
            text,
            TextPoint((topLeft.x + bottomLeft.x) / 2, (topLeft.y + bottomLeft.y) / 2),
            TextPoint((topRight.x + bottomRight.x) / 2, (topRight.y + bottomRight.y) / 2),
            distance(topLeft, bottomLeft),
        )

        private fun distance(a: TextPoint, b: TextPoint): Float = sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y))
    }
}

/** One printed line: the text on the left, and the amount in the price column if there is one. */
data class ReceiptRow(
    val text: String,
    val price: Cents? = null,
    /** The letter next to the price. Shops use the same letter for different tax rates, so it says nothing on its own. */
    val taxLetter: Char? = null,
    /** The price may belong to the line above or below. */
    val unsure: Boolean = false,
    val area: PhotoArea? = null,
)

/**
 * Puts the pieces of a photographed receipt back into lines. Pure.
 *
 * Paper curls: on a real HOFER receipt the price column sat almost a whole line too high at the top and too low at the
 * bottom, while the names were level. The nearest price is then the wrong one, and the receipt's sum can't tell. So the
 * two columns are matched in their order, with an offset that may only change little from line to line.
 */
object ReceiptLayout {
    /** Faint print turns "1,49" into "1:49" and a minus into a plus. */
    private const val AMOUNT = """[-–−+]?\s?\d{1,4}\s?[.,:]\s?\d{2}"""

    /** The tax letter is often garbled ("0,99 Ąął"), but it is short and no "x", "%" or part of a date. */
    private const val TAIL = """(?:\s*([^\d\s.,/:%xX×€-]\S{0,5}))?"""
    private val onlyPrice = Regex("""^(?:([A-E])\s+)?($AMOUNT)$TAIL$""")
    private val endsWithPrice = Regex("""^(.*\S)\s+($AMOUNT)$TAIL$""")

    /** Lines that never have an amount in the price column: weights, counts, "Sofortstorno". */
    private val neverPriced = Regex("""^\(?[BN]\)|\d\s*kg\s*[x×]|^\d+\s*(?:stk\s*)?[x×]|^\W*sofortstorno""", RegexOption.IGNORE_CASE)
    private val articleLine = Regex("""^\W*\d{6,8}\s+\S""")

    /** How far a price may end left of the price column, as a share of the text's width. */
    private const val COLUMN_TOLERANCE = 0.17f
    private const val MAX_OFFSET = 1.6f
    private const val MAX_SKIP = 7

    fun rows(fragments: List<TextFragment>): List<ReceiptRow> {
        val upright = upright(fragments.filter { it.text.isNotBlank() })
        if (upright.isEmpty()) return emptyList()
        val left = upright.minOf { it.start.x }
        val width = (upright.maxOf { it.end.x } - left).coerceAtLeast(1f)
        val column = priceColumn(upright, left, width)
        val columnStart = (column ?: Float.MAX_VALUE) - COLUMN_TOLERANCE * width

        val prices = mutableListOf<Price>()
        val letters = mutableListOf<TextFragment>()
        val texts = mutableListOf<TextFragment>()
        for (fragment in upright) {
            val text = fragment.text.trim()
            val inColumn = fragment.end.x >= columnStart
            val price = if (inColumn) onlyPrice.find(text) else null
            val merged = if (inColumn && price == null) endsWithPrice.find(text) else null
            when {
                price != null -> prices += Price(fragment, amount(price.groupValues[2]), letter(price.groupValues[1]) ?: letter(price.groupValues[3]))
                merged != null -> {
                    val (name, amount, tail) = merged.destructured
                    val (before, after) = cut(fragment, name, amount)
                    texts += before
                    prices += Price(after, amount(amount), letter(tail))
                }
                inColumn && text.length <= 2 && text.none(Char::isDigit) && fragment.start.x >= columnStart -> letters += fragment
                else -> texts += fragment
            }
        }
        for (single in letters) {
            val nearest = prices.minByOrNull { abs(it.y - single.start.y) } ?: continue
            if (nearest.letter == null && abs(nearest.y - single.start.y) < single.height) nearest.letter = letter(single.text)
        }
        return match(lines(texts), prices.sortedBy { it.y })
    }

    /** Turns the picture so that most of the text runs from left to right, also when it was taken sideways. */
    private fun upright(fragments: List<TextFragment>): List<TextFragment> {
        var dx = 0f
        var dy = 0f
        fragments.forEach { dx += it.end.x - it.start.x; dy += it.end.y - it.start.y }
        val length = sqrt(dx * dx + dy * dy)
        if (length <= 0f) return fragments
        val ux = dx / length
        val uy = dy / length
        fun turn(p: TextPoint) = TextPoint(p.x * ux + p.y * uy, p.y * ux - p.x * uy)
        return fragments.map { it.changed(start = turn(it.start), end = turn(it.end)) }
    }

    /** Where most amounts end. */
    private fun priceColumn(fragments: List<TextFragment>, left: Float, width: Float): Float? = fragments
        .filter { it.end.x > left + 0.6f * width && (onlyPrice.matches(it.text.trim()) || endsWithPrice.matches(it.text.trim())) }
        .map { it.end.x }.sorted().let { it.getOrNull(it.size / 2) }

    private fun cut(fragment: TextFragment, name: String, amount: String): Pair<TextFragment, TextFragment> {
        val length = fragment.text.trim().length.toFloat()
        fun at(share: Float) = TextPoint(
            fragment.start.x + (fragment.end.x - fragment.start.x) * share,
            fragment.start.y + (fragment.end.y - fragment.start.y) * share,
        )
        val nameEnd = at(name.length / length)
        return fragment.changed(text = name, end = nameEnd) to fragment.changed(text = amount, start = at((name.length + 1) / length))
    }

    /** Joins the pieces left of the price column, e.g. "Wraps Vollkorn" and "1,49 x 3". */
    private fun lines(texts: List<TextFragment>): List<Line> {
        val lines = mutableListOf<Line>()
        for (fragment in texts.sortedBy { it.start.x }) {
            val line = lines
                .filter { it.last.end.x <= fragment.start.x + fragment.height / 2 && it.distance(fragment) < 0.7f * maxOf(it.last.height, fragment.height) }
                .minByOrNull { it.distance(fragment) }
            if (line == null) lines += Line(mutableListOf(fragment)) else line.pieces += fragment
        }
        return lines.sortedBy { it.y }
    }

    /**
     * The cheapest way to give every price a line, both in their order. It costs something to leave out a price or a line
     * that starts with an article number, and to change the vertical offset between the columns.
     */
    private fun match(lines: List<Line>, prices: List<Price>): List<ReceiptRow> {
        val pitch = lines.zipWithNext { a, b -> b.y - a.y }.filter { it > 0 }.sorted().let { it.getOrNull(it.size / 2) }
            ?: lines.maxOfOrNull { it.last.height } ?: return prices.map { ReceiptRow("", it.amount, it.letter, area = it.area) }
        val skipped = FloatArray(lines.size + 1)
        lines.forEachIndexed { i, line -> skipped[i + 1] = skipped[i] + skipCost(line.text) }

        // the shop's address stands above "EUR"
        val header = lines.indexOfFirst { it.text == "EUR" }
        fun priceless(l: Int) = l <= header || neverPriced.containsMatchIn(lines[l].text)

        val best = Array(prices.size) { FloatArray(lines.size) { Float.MAX_VALUE } }
        val from = Array(prices.size) { Array<Pair<Int, Int>?>(lines.size) { null } }
        for (p in prices.indices) for (l in lines.indices) {
            val offset = (prices[p].y - lines[l].y) / pitch
            if (abs(offset) > MAX_OFFSET) continue
            val own = 0.2f * abs(offset) + if (priceless(l)) 3f else 0f
            var cost = own + p * SKIPPED_PRICE + articlesBefore(lines, l)
            for (p0 in maxOf(0, p - MAX_SKIP) until p) for (l0 in maxOf(0, l - MAX_SKIP) until l) {
                if (best[p0][l0] == Float.MAX_VALUE) continue
                val before = (prices[p0].y - lines[l0].y) / pitch
                val total = best[p0][l0] + own + abs(offset - before) + (p - p0 - 1) * SKIPPED_PRICE + (skipped[l] - skipped[l0 + 1])
                if (total < cost) {
                    cost = total
                    from[p][l] = p0 to l0
                }
            }
            best[p][l] = cost
        }

        var end: Pair<Int, Int>? = null
        var lowest = Float.MAX_VALUE
        for (p in prices.indices) for (l in lines.indices) {
            if (best[p][l] == Float.MAX_VALUE) continue
            val total = best[p][l] + (prices.size - 1 - p) * SKIPPED_PRICE + articlesAfter(lines, l)
            if (total < lowest) { lowest = total; end = p to l }
        }
        val pairs = generateSequence(end) { (p, l) -> from[p][l] }.toList().reversed()
        return rows(lines, prices, pairs, pitch)
    }

    private fun rows(lines: List<Line>, prices: List<Price>, pairs: List<Pair<Int, Int>>, pitch: Float): List<ReceiptRow> {
        val offsets = pairs.map { (p, l) -> (prices[p].y - lines[l].y) / pitch }
        val unsure = pairs.indices.filterTo(HashSet()) { i ->
            val near = (maxOf(0, i - 2)..minOf(pairs.lastIndex, i + 2)).filter { it != i }.map { offsets[it] }
            near.isNotEmpty() && abs(offsets[i] - near.sum() / near.size) > 0.45f
        }
        val byLine = pairs.withIndex().associate { (i, pair) -> pair.second to (prices[pair.first] to (i in unsure)) }
        val used = pairs.mapTo(HashSet()) { it.first }
        val withText = lines.mapIndexed { l, line ->
            val (price, isUnsure) = byLine[l] ?: (null to false)
            line.y to ReceiptRow(line.text, price?.amount, price?.letter, isUnsure, line.area and price?.area)
        }
        // an amount whose name couldn't be read still counts for the sum
        val alone = prices.filterIndexed { p, _ -> p !in used }.map { it.y to ReceiptRow("", it.amount, it.letter, unsure = true, area = it.area) }
        return (withText + alone).sortedBy { it.first }.map { it.second }
    }

    private const val SKIPPED_PRICE = 1.5f

    private fun skipCost(text: String): Float = when {
        neverPriced.containsMatchIn(text) -> 0f
        articleLine.containsMatchIn(text) -> 1f
        else -> 0.3f
    }

    private fun articlesBefore(lines: List<Line>, l: Int): Float = lines.take(l).count { articleLine.containsMatchIn(it.text) }.toFloat()
    private fun articlesAfter(lines: List<Line>, l: Int): Float = lines.drop(l + 1).count { articleLine.containsMatchIn(it.text) }.toFloat()

    private fun amount(text: String): Cents {
        val digits = text.filter(Char::isDigit).toLong()
        return Cents(if (text.trim().first() in "-–−") -digits else digits)
    }

    /** Also when a Cyrillic or accented letter was read. */
    private fun letter(text: String): Char? = when (text.trim().firstOrNull()?.uppercaseChar()) {
        'A', 'А', 'Ą', 'Â', 'Á', 'Ä' -> 'A'
        'B', 'В', '฿' -> 'B'
        'C', 'С' -> 'C'
        'D' -> 'D'
        'E', 'Е' -> 'E'
        else -> null
    }

    private class Price(fragment: TextFragment, val amount: Cents, var letter: Char?) {
        val y = fragment.start.y
        val area = fragment.area
    }

    private class Line(val pieces: MutableList<TextFragment>) {
        val last: TextFragment get() = pieces.last()
        val y: Float get() = pieces.first().let { (it.start.y + it.end.y) / 2 }
        val text: String get() = pieces.joinToString(" ") { it.text.trim() }
        val area: PhotoArea get() = pieces.map { it.area }.reduce { a, b -> a + b }
        fun distance(next: TextFragment): Float = abs(next.start.y - last.end.y)
    }
}
