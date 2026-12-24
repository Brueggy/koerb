package at.koerb.receipt

import at.koerb.compare.ProductName
import at.koerb.compare.Spelling
import at.koerb.compare.Words
import at.koerb.model.BaseUnit
import at.koerb.model.Chain
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.model.QuantityParser
import at.koerb.scan.ProductMatcher

enum class Confidence {
    /** Same article number, or confirmed by the user before. The price can be stored without asking. */
    CERTAIN,

    /** One product fits clearly better than all others. Suggest it, but let the user confirm. */
    LIKELY,

    /** Could be this one: let the user choose. */
    POSSIBLE,
}

data class NameMatch(val product: Product, /** 0..1 */ val score: Double, val confidence: Confidence)

/**
 * Finds out which product a shortened receipt name means ("ZZU_Frei.Eier 10er", "Milchschn. 5x28g"). The products may
 * come from any shop, because the reason for reading receipts is that this one doesn't list the product. Pure.
 */
object ReceiptNameMatcher {
    const val MIN_SCORE = 0.45
    private const val LIKELY_SCORE = 0.75

    /** How much better than the next product the best one must be. */
    private const val LIKELY_LEAD = 0.12

    fun rank(chain: Chain, name: String, articleNumber: String?, products: List<Product>, confirmed: ConfirmedNames = ConfirmedNames()): List<NameMatch> {
        val known = confirmed.find(chain, name, articleNumber)
        val line = Line(name)
        val scored = products.map { product ->
            val score = score(line, product)
            val sameNumber = articleNumber != null && product.key.chain == chain && ArticleNumbers.of(product.key) == articleNumber
            // a misread digit can turn one number into another, so the name has to agree a little
            val certain = product.key in known || (sameNumber && line.resembles(product))
            Triple(product, if (certain) 1.0 else if (sameNumber) maxOf(score, MIN_SCORE) else score, certain)
        }.sortedByDescending { it.second }

        val lead = (scored.getOrNull(0)?.second ?: 0.0) - (scored.getOrNull(1)?.second ?: 0.0)
        return scored.filter { it.second >= MIN_SCORE }.mapIndexed { i, (product, score, certain) ->
            val likely = i == 0 && score >= LIKELY_SCORE && lead >= LIKELY_LEAD && line.names(product.brand)
            NameMatch(product, score, if (certain) Confidence.CERTAIN else if (likely) Confidence.LIKELY else Confidence.POSSIBLE)
        }
    }

    private fun score(line: Line, product: Product): Double {
        if (line.words.isEmpty()) return 0.0
        val target = targetWords(product)
        val fits = line.words.map { word -> word to target.maxOfOrNull { similarity(word, it) }.orZero().coerceAtLeast(joined(word, target)) }
        val weight = line.words.sumOf { it.weight }
        val explained = fits.sumOf { (word, fit) -> word.weight * fit } / weight

        // what the product's name has and the receipt lacks. The brand doesn't count: HOFER never prints its own ones.
        val brand = Words.meaningful(product.brand.orEmpty())
        val rest = target.filter { word -> word !in ProductName.NEUTRAL && brand.none { Spelling.same(it, word) } }
        val covered = if (rest.isEmpty()) 1.0 else rest.count { t -> line.words.any { similarity(it, t) >= 0.5 } || line.joined.contains(t) }.toDouble() / rest.size

        var score = 0.75 * explained + 0.25 * covered
        when (line.sameSize(product.quantity)) {
            true -> score += 0.1
            false -> score *= 0.5
            null -> Unit
        }
        val own = ProductName.of(product)
        val printed = ProductName.of(Product(product.key, line.name))
        if (own.diet != printed.diet) score *= 0.6
        if (own.contradicts(printed)) score *= 0.5
        if (line.printedBrand != null && brand.isNotEmpty() && brand.none { it in line.printedBrand }) score *= 0.6
        return score.coerceIn(0.0, 0.99)
    }

    private fun Double?.orZero(): Double = this ?: 0.0

    private fun targetWords(product: Product): List<String> =
        Words.all("${product.brand.orEmpty()} ${product.name}").filter { it.length >= 2 && it.none(Char::isDigit) }.distinct()

    /** How well a word on the receipt stands for a word of the product's name. */
    private fun similarity(word: Word, target: String): Double {
        val text = word.text
        return when {
            text == target || Spelling.same(text, target) -> 1.0
            word.cut && text.length >= 2 && target.startsWith(text) -> if (text.length >= 4) 0.95 else 0.8
            text.length >= 5 && oneLetterOff(text, target) -> 0.85
            Spelling.related(text, target) -> 0.6
            else -> 0.0
        }
    }

    /** "Teebutter" for "Tee Butter". */
    private fun joined(word: Word, target: List<String>): Double =
        if (target.zipWithNext().any { (a, b) -> a + b == word.text || (word.cut && word.text.length >= 5 && (a + b).startsWith(word.text)) }) 1.0 else 0.0

    /** A misread letter: "Toskanabroi". */
    private fun oneLetterOff(a: String, b: String): Boolean = a.length == b.length && a.indices.count { a[it] != b[it] } == 1

    /** [cut]: shortened with a dot, or at the end of a line that was too long. */
    private class Word(val text: String, val cut: Boolean) {
        val weight: Double get() = text.length.coerceAtMost(8).toDouble()
    }

    private class Line(printed: String) {
        /** HOFER prints its brand "Zurück zum Ursprung" as "ZZU". */
        val printedBrand: List<String>? = Words.meaningful(OWN_BRAND).takeIf { ZZU.containsMatchIn(printed) }

        /** Without codes that only say how something is kept: TK is frozen, ESL the milk that stays fresh longer. */
        val name = printed.replace(ZZU, "$OWN_BRAND ").replace(CODES, " ")
        private val sizes = sizes(name)
        val words: List<Word> = run {
            val pieces = PIECE.findAll(name.replace(SIZE, " ")).map { it.value }.toList()
            pieces.mapIndexedNotNull { i, piece ->
                val text = Words.meaningful(piece).joinToString("")
                Word(text, cut = piece.endsWith('.') || (i == pieces.lastIndex && printed.length >= FULL_LINE)).takeIf { text.length >= 2 }
            }
        }
        val joined = words.joinToString("") { it.text }

        fun resembles(product: Product): Boolean = targetWords(product).let { target -> words.any { w -> target.any { similarity(w, it) >= 0.6 } || joined(w, target) > 0 } }

        /** Without a printed brand, a receipt name says "Vollmilch" for a dozen products. */
        fun names(brand: String?): Boolean {
            val brandWords = Words.meaningful(brand.orEmpty())
            return brandWords.isEmpty() || brandWords.any { b -> words.any { similarity(it, b) >= 0.8 } }
        }

        fun sameSize(quantity: Quantity?): Boolean? {
            if (quantity == null) return null
            val comparable = sizes.filter { it.unit == quantity.unit }
            return if (comparable.isEmpty()) null else comparable.any { ProductMatcher.sameSize(it, quantity) == true }
        }
    }

    /** From this length on, the last word may be cut off ("JOGHURT NACH GRIEC"). HOFER has room for 18 characters. */
    private const val FULL_LINE = 17

    private const val OWN_BRAND = "Zurück zum Ursprung"
    private val ZZU = Regex("""\bZZU[_\s-]*""")
    private val CODES = Regex("""\b(?:ESL|TK|FT)\b""", RegexOption.IGNORE_CASE)
    private val PIECE = Regex("""\p{L}+\.?""")

    private const val NUMBER = """\d+(?:[.,]\d+)?"""
    private val SIZE = Regex("""(?:(\d+)\s*x\s*)?($NUMBER)(?:/($NUMBER))?\s*(kg|g|ml|cl|l|er|stk)\b""", RegexOption.IGNORE_CASE)

    /** "0,71" and "1.51": the l of the litre read as a digit. */
    private val MISREAD_LITRE = Regex("""(?<![\d.,])(\d[.,]\d)1(?![\d.,%])""")

    /** Every size the name may mean: "5x28g" is 140 g or 28 g, "250/200g" one of two. */
    private fun sizes(name: String): List<Quantity> {
        val found = SIZE.findAll(name).flatMap { m ->
            val (times, first, second, unit) = m.destructured
            val rawUnit = if (unit.equals("er", ignoreCase = true)) "stk" else unit
            listOf(first, second).filter { it.isNotEmpty() }.flatMap { number ->
                val each = QuantityParser.of(number.replace(',', '.').toDouble(), rawUnit)
                listOfNotNull(each, each?.let { q -> times.toIntOrNull()?.let { q.copy(amount = q.amount * it) } })
            }
        }.toList()
        return found.ifEmpty {
            MISREAD_LITRE.findAll(name).map { Quantity(it.groupValues[1].replace(',', '.').toDouble() * 1000, BaseUnit.MILLILITER) }.toList()
        }
    }

    /**
     * What to search for at the shops: the printed name without sizes, codes and words that were cut short. [mayBeCut]: a
     * long name on a receipt may end in the middle of a word.
     */
    fun searchWords(name: String, mayBeCut: Boolean = true): String {
        val text = name.replace(ZZU, " ").replace(CODES, " ").replace(SIZE, " ").replace(MISREAD_LITRE, " ")
        val pieces = PIECE.findAll(text).map { it.value }.filter { Words.meaningful(it).any { word -> word.length >= 3 } }.toList()
        val whole = pieces.filterIndexed { i, piece -> !piece.endsWith('.') && !(mayBeCut && i == pieces.lastIndex && i > 0 && name.length >= FULL_LINE && name.trimEnd().endsWith(piece)) }
        return whole.ifEmpty { pieces }.joinToString(" ") { it.trimEnd('.') }.lowercase()
    }

    /** The size in a printed name, if there is just one: "MILCH 1L". */
    fun sizeIn(name: String): Quantity? = sizes(name.replace(CODES, " ")).distinct().singleOrNull()

    internal fun resemble(a: String, b: String): Boolean {
        val other = Words.meaningful(Line(b).name)
        return Line(a).words.any { w -> other.any { similarity(w, it) >= 0.6 } } || Words.normalize(a) == Words.normalize(b)
    }
}

/**
 * Which products a shop's receipt names stand for, as the user confirmed them. By article number where the shop prints
 * one, because names change ("Gouda Scheiben" became "Gouda Sch.250/200g") and the number stays; otherwise by the name.
 * Immutable; to be stored as its [entries].
 */
class ConfirmedNames(val entries: List<ConfirmedName> = emptyList()) {
    fun find(chain: Chain, name: String, articleNumber: String?): Set<ProductKey> = entries
        .filter { it.chain == chain && it.fits(name, articleNumber) }
        .mapTo(LinkedHashSet()) { it.product }

    /** One number can stand for several kinds at one price, so this adds to what was confirmed before. */
    fun confirm(chain: Chain, name: String, articleNumber: String?, product: ProductKey): ConfirmedNames =
        ConfirmedNames(entries.filterNot { it.product == product && it.chain == chain && it.fits(name, articleNumber) } + ConfirmedName(chain, name, articleNumber, product))

    /** The user says that this isn't the product after all. */
    fun forget(chain: Chain, name: String, articleNumber: String?, product: ProductKey): ConfirmedNames =
        ConfirmedNames(entries.filterNot { it.product == product && it.chain == chain && it.fits(name, articleNumber) })

    private fun ConfirmedName.fits(otherName: String, otherNumber: String?): Boolean = when {
        // the name must agree a little, in case a digit was misread
        articleNumber != null && otherNumber != null -> articleNumber == otherNumber && ReceiptNameMatcher.resemble(name, otherName)
        else -> Words.normalize(name).filterNot { it == ' ' } == Words.normalize(otherName).filterNot { it == ' ' }
    }
}

data class ConfirmedName(val chain: Chain, val name: String, val articleNumber: String?, val product: ProductKey)
