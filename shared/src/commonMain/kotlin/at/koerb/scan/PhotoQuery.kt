package at.koerb.scan

import at.koerb.model.Quantity
import at.koerb.model.QuantityParser

/**
 * One line of text read from a photo of a package (on the phone, Android: ML Kit text recognition).
 * [height] is the line's height in pixels: the bigger the print, the more likely it is brand or product name.
 */
data class TextLine(val text: String, val height: Float)

/**
 * Turns the text on a photographed package into a [ReferenceProduct]: the most prominent words become the
 * search, and a package size ("500 ml", "6 x 1,5 l") is used for matching. Pure, so it can be unit-tested.
 *
 * Fine print, ingredient lists, nutrition tables, addresses and prices are left out.
 */
object PhotoQuery {
    /** Words in the first search. Shops like Spar only return products that contain every word. */
    const val MAX_WORDS = 4

    /** Words in the retry for chains where the first search found nothing close. */
    const val SHORT_WORDS = 2

    /** Lines smaller than this share of the biggest line are fine print. */
    private const val FINE_PRINT = 0.3f
    private const val MAX_LINE_LENGTH = 40
    private const val MAX_LINE_WORDS = 6

    private val noiseLine = Regex(
        """zutaten|ingredients|n[äa]hrwert|kcal|\bkj\b|mindestens haltbar|\bmhd\b|hergestellt|vertrieb|""" +
            """www\.|https?:|@|\btel\b|e-?mail|recycl|\bgtin\b|\bean\b|aufbewahr|verbrauchen bis|€|\beur\b""",
        RegexOption.IGNORE_CASE,
    )

    /** Words that say nothing about which product it is. Compared after [ProductMatcher.normalize]. */
    private val stopWords = setOf(
        "und", "mit", "ohne", "in", "aus", "der", "die", "das", "den", "dem", "fuer", "von", "zum", "zur", "am", "im",
        "the", "and", "of", "with", "for", "new", "neu", "jetzt", "nur", "mehr", "gratis", "aktion", "ca", "inhalt",
        "liter", "gramm", "stueck", "stk", "pack", "packung", "dose", "flasche", "einweg", "mehrweg", "pfand", "x",
        "kg", "dag", "ml", "cl", "je", "per",
    )

    private const val NUMBER = """\d+(?:[.,]\d+)?"""
    private const val UNIT = """kg|g|ml|cl|l|liter"""

    // "℮" (estimated sign) after the unit is often read as "e".
    private val multipack = Regex("""(\d+)\s*[x×]\s*($NUMBER)\s*($UNIT)(?:\s*[e℮])?(?![a-zäöü])""", RegexOption.IGNORE_CASE)
    private val single = Regex("""($NUMBER)\s*($UNIT)(?:\s*[e℮])?(?![a-zäöü])""", RegexOption.IGNORE_CASE)

    /** "pro 100 g", "je 100 ml", "/100 g": nutrition or unit-price statements, not the package size. */
    private val perPrefix = Regex("""(?:pro|je|per|/|in)\s*$""", RegexOption.IGNORE_CASE)

    fun reference(lines: List<TextLine>): ReferenceProduct? {
        val words = keyWords(lines)
        if (words.isEmpty()) return null
        return ReferenceProduct(gtin = null, name = words.take(MAX_WORDS).joinToString(" "), quantity = quantity(lines))
    }

    /** The retry query with fewer words, or null if the first query was already that short. */
    fun shorterQuery(reference: ReferenceProduct): String? {
        val words = reference.name.split(' ').filter { it.isNotBlank() }
        return if (words.size > SHORT_WORDS) words.take(SHORT_WORDS).joinToString(" ") else null
    }

    /** Distinct words, most prominent line first; all-caps words in title case ("MONSTER" -> "Monster"). */
    fun keyWords(lines: List<TextLine>): List<String> {
        val candidates = lines.filter { usable(it.text) }
        if (candidates.isEmpty()) return emptyList()
        val biggest = candidates.maxOf { it.height }
        val prominent = candidates.filter { it.height >= biggest * FINE_PRINT }
        val words = wordsOf(prominent)
        // A photo of the back may have only small print: then use every usable line.
        return if (words.size >= SHORT_WORDS) words else wordsOf(candidates)
    }

    fun quantity(lines: List<TextLine>): Quantity? = lines
        .filter { !noiseLine.containsMatchIn(it.text) }
        .sortedByDescending { it.height }
        .firstNotNullOfOrNull { quantityIn(it.text) }

    internal fun quantityIn(text: String): Quantity? {
        multipack.find(text)?.let { m ->
            if (!perPrefix.containsMatchIn(text.substring(0, m.range.first))) {
                val count = m.groupValues[1].toDoubleOrNull() ?: return@let
                val each = m.groupValues[2].replace(',', '.').toDoubleOrNull() ?: return@let
                return QuantityParser.of(count * each, m.groupValues[3])
            }
        }
        for (m in single.findAll(text)) {
            if (perPrefix.containsMatchIn(text.substring(0, m.range.first))) continue
            val amount = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: continue
            if (amount <= 0.0) continue
            return QuantityParser.of(amount, m.groupValues[2])
        }
        return null
    }

    private fun usable(text: String): Boolean {
        val line = text.trim()
        if (line.length < 2 || line.length > MAX_LINE_LENGTH) return false
        if (line.split(Regex("""\s+""")).size > MAX_LINE_WORDS) return false
        return !noiseLine.containsMatchIn(line)
    }

    private fun wordsOf(lines: List<TextLine>): List<String> {
        val seen = HashSet<String>()
        return lines
            .withIndex()
            .sortedWith(compareByDescending<IndexedValue<TextLine>> { it.value.height }.thenBy { it.index })
            .flatMap { tokens(it.value.text) }
            .filter { word ->
                val key = ProductMatcher.normalize(word)
                key.length >= 2 && key !in stopWords && seen.add(key)
            }
    }

    /** Letter-only tokens (umlauts and inner hyphens kept), so sizes, prices and percentages drop out. */
    private fun tokens(text: String): List<String> = text
        .split(Regex("""[^\p{L}\-']+"""))
        .map { it.trim('-', '\'') }
        .filter { it.length >= 2 && it.none(Char::isDigit) }
        .map { word -> if (word.length > 1 && word == word.uppercase()) word.lowercase().replaceFirstChar(Char::uppercaseChar) else word }
}
