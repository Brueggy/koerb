package at.koerb.scan

import at.koerb.model.Offer
import at.koerb.model.Quantity
import kotlin.math.abs

/**
 * What we know about a scanned product before looking at the chains: from the barcode (Open Food Facts)
 * or, without a barcode, from the text on a photo of the package ([PhotoQuery]).
 */
data class ReferenceProduct(
    /** null when the product was recognised from a photo. */
    val gtin: String?,
    val name: String,
    val brand: String? = null,
    val quantity: Quantity? = null,
) {
    /** Short query for the chains' search: brand + name, without sizes, at most 5 words. */
    fun searchQuery(): String {
        val words = (listOfNotNull(brand) + name).joinToString(" ")
            .split(Regex("""\s+"""))
            .filter { it.isNotBlank() && !it.any(Char::isDigit) }
        return words.distinctBy { it.lowercase() }.take(5).joinToString(" ").ifBlank { gtin.orEmpty() }
    }
}

data class Match(
    val offer: Offer,
    /** 0..1; 1 = same GTIN. */
    val score: Double,
    val sameGtin: Boolean,
    val sameSize: Boolean,
)

/**
 * Ranks a chain's search hits against a scanned product. Pure and deterministic.
 *
 * Score = 0.65 × word overlap of brand+name + bonus for same brand
 * + bonus for same package size (±3 %) − penalty for a different size. Same GTIN short-circuits to 1.0.
 * Weights keep "same words, other size" (e.g. 750 g vs 450 g) clearly below "same words, same size".
 * Word overlap = average of Jaccard (shared / all words) and the share of the reference's words the candidate
 * has, so "Monster Energy Ultra Violet" beats "Monster Energy Drink" for a can that says "Monster Energy Ultra".
 * Words of 5+ letters also count as the same with one letter different, because text read from a photo
 * has the odd misread letter ("MONSTEP").
 */
object ProductMatcher {
    const val MIN_SCORE = 0.35
    private const val NAME_WEIGHT = 0.65
    private const val BRAND_BONUS = 0.15
    private const val SIZE_BONUS = 0.2
    private const val SIZE_MISMATCH_PENALTY = 0.15

    private val stopWords = setOf(
        "und", "mit", "ohne", "in", "aus", "der", "die", "das", "fuer", "von", "zum", "zur", "bio", "neu",
        "g", "kg", "dag", "ml", "l", "cl", "stk", "stueck", "packung", "pkg", "x",
    )

    fun rank(reference: ReferenceProduct, candidates: List<Offer>): List<Match> =
        candidates.map { match(reference, it) }.sortedByDescending { it.score }

    fun best(reference: ReferenceProduct, candidates: List<Offer>): Match? =
        rank(reference, candidates).firstOrNull { it.score >= MIN_SCORE }

    fun match(reference: ReferenceProduct, offer: Offer): Match {
        val product = offer.product
        val sameSize = sameSize(reference.quantity, product.quantity)
        if (product.gtin != null && reference.gtin != null && normalizeGtin(product.gtin) == normalizeGtin(reference.gtin)) {
            return Match(offer, 1.0, sameGtin = true, sameSize = sameSize ?: true)
        }

        val refWords = words(listOfNotNull(reference.brand, reference.name).joinToString(" "))
        val candWords = words(listOfNotNull(product.brand, product.name).joinToString(" "))
        var score = NAME_WEIGHT * overlap(refWords, candWords)

        val refBrand = reference.brand?.let(::words).orEmpty()
        if (refBrand.isNotEmpty() && refBrand.all { word -> candWords.any { similarWords(word, it) } }) score += BRAND_BONUS

        when (sameSize) {
            true -> score += SIZE_BONUS
            false -> score -= SIZE_MISMATCH_PENALTY
            null -> Unit
        }
        return Match(offer, score.coerceIn(0.0, 0.99), sameGtin = false, sameSize = sameSize == true)
    }

    /** null = unknown on one side. */
    fun sameSize(a: Quantity?, b: Quantity?): Boolean? {
        if (a == null || b == null) return null
        if (a.unit != b.unit) return false
        val larger = maxOf(a.amount, b.amount)
        return larger > 0 && abs(a.amount - b.amount) / larger <= 0.03
    }

    fun words(text: String): Set<String> =
        normalize(text).split(' ').filter { it.length > 1 && it !in stopWords && !it.any(Char::isDigit) }.toSet()

    fun normalize(text: String): String = text.lowercase()
        .replace("ä", "ae").replace("ö", "oe").replace("ü", "ue").replace("ß", "ss")
        .replace(Regex("""[^a-z0-9 ]"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

    /** EAN-13 vs. UPC-A/GTIN-14 with leading zeros compare equal. */
    fun normalizeGtin(gtin: String): String = gtin.filter(Char::isDigit).trimStart('0')

    /**
     * 0..1: average of Jaccard and the share of [reference]'s words found in [candidate].
     * Near-identical words (see [similarWords]) count as shared.
     */
    private fun overlap(reference: Set<String>, candidate: Set<String>): Double {
        if (reference.isEmpty() || candidate.isEmpty()) return 0.0
        val unmatched = candidate.toMutableSet()
        var shared = 0
        for (word in reference) {
            val partner = unmatched.firstOrNull { it == word } ?: unmatched.firstOrNull { similarWords(word, it) }
            if (partner != null) {
                unmatched.remove(partner)
                shared++
            }
        }
        val jaccard = shared.toDouble() / (reference.size + candidate.size - shared)
        val recall = shared.toDouble() / reference.size
        return (jaccard + recall) / 2
    }

    /** Equal, or both at least 5 letters long and one letter apart (substituted, added or dropped). */
    fun similarWords(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.length < 5 || b.length < 5 || abs(a.length - b.length) > 1) return false
        var i = 0
        var j = 0
        var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) {
                i++
                j++
                continue
            }
            if (++edits > 1) return false
            when {
                a.length > b.length -> i++
                a.length < b.length -> j++
                else -> { i++; j++ }
            }
        }
        return edits + (a.length - i) + (b.length - j) <= 1
    }
}
