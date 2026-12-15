package at.koerb.scan

import at.koerb.model.Offer
import at.koerb.model.Quantity
import kotlin.math.abs

/** What we know about a scanned product before looking at the chains. */
data class ReferenceProduct(
    val gtin: String,
    val name: String,
    val brand: String? = null,
    val quantity: Quantity? = null,
) {
    /** Short query for the chains' search: brand + name, without sizes, at most 5 words. */
    fun searchQuery(): String {
        val words = (listOfNotNull(brand) + name).joinToString(" ")
            .split(Regex("""\s+"""))
            .filter { it.isNotBlank() && !it.any(Char::isDigit) }
        return words.distinctBy { it.lowercase() }.take(5).joinToString(" ").ifBlank { gtin }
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
 * Score = 0.65 × word overlap of brand+name (Jaccard on normalised words) + bonus for same brand
 * + bonus for same package size (±3 %) − penalty for a different size. Same GTIN short-circuits to 1.0.
 * Weights keep "same words, other size" (e.g. 750 g vs 450 g) clearly below "same words, same size".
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
        if (product.gtin != null && normalizeGtin(product.gtin) == normalizeGtin(reference.gtin)) {
            return Match(offer, 1.0, sameGtin = true, sameSize = sameSize ?: true)
        }

        val refWords = words(listOfNotNull(reference.brand, reference.name).joinToString(" "))
        val candWords = words(listOfNotNull(product.brand, product.name).joinToString(" "))
        var score = NAME_WEIGHT * jaccard(refWords, candWords)

        val refBrand = reference.brand?.let(::words).orEmpty()
        if (refBrand.isNotEmpty() && candWords.containsAll(refBrand)) score += BRAND_BONUS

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

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        return a.intersect(b).size.toDouble() / a.union(b).size
    }
}
