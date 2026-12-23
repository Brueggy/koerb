package at.koerb.compare

import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product

/** Word-level text handling shared by search filtering and product comparison. Pure. */
object Words {
    private val stopWords = setOf(
        "und", "mit", "ohne", "in", "im", "aus", "der", "die", "das", "den", "dem", "fur", "von", "vom", "zum", "zur",
        "od", "oder", "je", "per", "the", "and", "of", "a",
    )

    /**
     * Lowercase, accents and umlauts folded (ä and ae both become a, ß becomes ss), everything that isn't a letter
     * or digit is a word break. Folding the same way on both sides lets "kaese", "käse" and "Käse" meet.
     */
    fun normalize(text: String): String {
        val sb = StringBuilder(text.length)
        for (c in text.lowercase()) {
            sb.append(
                when (c) {
                    'ä', 'á', 'à', 'â' -> "a"
                    'ö', 'ó', 'ò', 'ô' -> "o"
                    'ü', 'ú', 'ù', 'û' -> "u"
                    'é', 'è', 'ê', 'ë' -> "e"
                    'í', 'ì', 'î', 'ï' -> "i"
                    'ß' -> "ss"
                    'ç' -> "c"
                    'ñ' -> "n"
                    else -> if (c.isLetterOrDigit()) c.toString() else " "
                },
            )
        }
        return sb.toString().replace("ae", "a").replace("oe", "o").replace("ue", "u")
    }

    /** Words that describe packaging or the kind of product, not which product it is. */
    val generic = setOf(
        "dose", "dosen", "can", "cans", "pet", "fl", "flasche", "flaschen", "glas", "einweg", "mehrweg", "pfand",
        "tray", "pack", "packung", "pkg", "karton", "limonade", "limonaden", "erfrischungsgetrank", "getrank",
        "drink", "energy", "energydrink", "liter", "ltr", "lt", "ml", "cl", "kg", "dag", "stk", "stuck", "zucker", "sugar",
        "minicans", "er",
    )

    /** All words, in order, duplicates kept. */
    fun all(text: String): List<String> = normalize(text).split(' ').filter { it.isNotEmpty() }

    /** Words that say what a product is: no stop words, no sizes or other numbers, at least 2 letters. */
    fun meaningful(text: String): List<String> =
        all(text).filter { it.length >= 2 && it !in stopWords && it.none(Char::isDigit) }

    /**
     * Does [term] (from the search or from another product) match [word]?
     * Prefix ("cola" ~ "colas"), and for terms of 4+ letters also the end of a compound word ("milch" ~ "vollmilch",
     * "kase" ~ "butterkase"), but never the middle, so "cola" doesn't match "chocolate". Plural queries are
     * cut back ("tomaten" ~ "tomate").
     */
    fun matches(term: String, word: String): Boolean = variants(term).any { v ->
        word.startsWith(v) || (v.length >= 4 && word.endsWith(v))
    }

    fun matchesAny(term: String, words: List<String>): Boolean = words.any { matches(term, it) } ||
        // "cocacola" ~ "coca cola": the term spans two words
        (term.length >= 6 && words.indices.any { i -> (words[i] + words.getOrElse(i + 1) { "" }).startsWith(term) })

    private fun variants(term: String): List<String> = buildList {
        add(term)
        if (term.length >= 5 && term.last() in "nes") add(term.dropLast(1))
        if (term.length >= 6 && (term.endsWith("en") || term.endsWith("er"))) add(term.dropLast(2))
    }
}

/** A search split by how well each hit matches the search words. */
data class RelevanceSplit(
    /** Hits that contain every search word, closest first. */
    val exact: List<Offer>,
    /** Only when [exact] is empty: offers for all kinds of the brand that was searched for ("versch. Sorten"). */
    val allKinds: List<Offer>,
    /** Only when there is nothing else: hits that contain most of the words. */
    val similar: List<Offer>,
)

/**
 * The words of a search, used to drop the unrelated hits the shops' own searches add (Hofer answers
 * "monster ultra white" with TVs, Billa adds picnic baskets to "coca cola zero").
 */
class SearchTerms(query: String) {
    /** Words every hit must contain. */
    val required: List<String> = Words.meaningful(query).distinct()

    /** Numbers and sizes ("1,5", "500ml"): not required, but rank hits that have them higher. */
    private val optional: List<String> = Words.all(query).filter { it.any(Char::isDigit) }.distinct()

    private val similarThreshold: Int? = when (val n = required.size) {
        in 0..2 -> null
        in 3..4 -> n - 1
        else -> (2 * n + 2) / 3
    }

    fun split(offers: List<Offer>): RelevanceSplit {
        if (required.isEmpty()) return RelevanceSplit(offers, emptyList(), emptyList())
        val scored = offers.mapIndexed { index, offer -> score(offer, index) }
        val exact = scored.filter { it.matched == required.size }
            .sortedWith(compareByDescending<Scored> { it.optional }.thenBy { it.extra }.thenBy { it.index })
            .map { it.offer }
        val allKinds = if (exact.isEmpty()) scored.map { it.offer }.filter(::isForAllKinds) else emptyList()
        val threshold = similarThreshold
        val similar = if (exact.isNotEmpty() || allKinds.isNotEmpty() || threshold == null) {
            emptyList()
        } else {
            scored.filter { it.matched >= threshold || mayBeAnyKind(it.offer) }
                .sortedWith(compareByDescending<Scored> { it.matched }.thenBy { it.extra }.thenBy { it.index })
                .take(MAX_SIMILAR)
                .map { it.offer }
        }
        return RelevanceSplit(exact, allKinds, similar)
    }

    /** A broader search for shops whose search needs every word: the brand's whole range, or the query without its last word. */
    fun broader(chain: Chain): String? =
        KnownNames.wholeRange(chain, required) ?: if (required.size >= 3) required.dropLast(1).joinToString(" ") else null

    /** "MONSTER Energy Drink" in Lidl's or PENNY's weekly offers usually means all kinds of the brand that was searched for. */
    private fun mayBeAnyKind(offer: Offer): Boolean {
        if (!offer.product.key.chain.listsOnlyOffers) return false
        val name = ProductName.of(offer.product)
        return name.isOnlyBrand && name.brand.all { word -> required.any { Spelling.same(it, word) } }
    }

    /** "MONSTER Energy Drink versch. Sorten" says so itself, which makes it a hit for "monster ultra white". */
    private fun isForAllKinds(offer: Offer): Boolean = mayBeAnyKind(offer) && ProductName.of(offer.product).severalKinds

    private data class Scored(val offer: Offer, val matched: Int, val optional: Int, val extra: Int, val index: Int)

    private fun score(offer: Offer, index: Int): Scored {
        val words = Words.meaningful(searchText(offer.product))
        val implied = KnownNames.implied(offer.product)
        val allWords = Words.all(searchText(offer.product) + " " + offer.product.quantity?.label().orEmpty())
        return Scored(
            offer = offer,
            matched = required.count { Words.matchesAny(it, words) || it in implied },
            optional = optional.count { o -> allWords.any { it == o } },
            // packaging words don't make a hit less exact ("0,33l Dose" vs "6x0,33l")
            extra = words.count { w -> w !in Words.generic && required.none { Words.matches(it, w) } },
            index = index,
        )
    }

    companion object {
        const val MAX_SIMILAR = 5

        /** Name, plus the brand when the name doesn't already contain it. */
        fun searchText(product: Product): String {
            val brand = product.brand
            return if (brand == null || Words.normalize(product.name).contains(Words.normalize(brand))) {
                product.name
            } else {
                "$brand ${product.name}"
            }
        }
    }
}
