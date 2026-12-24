package at.koerb.compare

import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product
import at.koerb.model.Quantity
import at.koerb.model.QuantityParser
import at.koerb.scan.ProductMatcher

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
        for (c in text.lowercase().replace(MM, "mundms")) {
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
        return sb.toString().replace("ae", "a").replace("oe", "o").replace("ue", "u").replace(YOGHURT, "joghurt")
    }

    /** "M&M's" would fall apart into letters and then fit every fish with the "MSC" seal. */
    private val MM = Regex("""\bm\s?&\s?m(?:['’`´]?s)?\b""")

    /** SPAR writes both "Joghurt" and "Jogurt". */
    private val YOGHURT = Regex("""yogh?o?urt|jogurt""")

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
     * cut back ("tomaten" ~ "tomate"), and so are compounds in the plural ("nudel" ~ "fadennudeln").
     */
    fun matches(term: String, word: String): Boolean = variants(term).any { v ->
        word.startsWith(v) || (v.length >= 4 && word.endsWith(v) && FALSE_ENDINGS[v]?.let(word::endsWith) != true)
    } || (term == "tee" && word.endsWith(term)) ||
        // not "-en": "salz" is no "gesalzen"
        (term.length >= 4 && word.length >= 6 && word.last() in "ne" && word.dropLast(1).let { it.endsWith(term) && FALSE_ENDINGS[term]?.let(it::endsWith) != true })

    /** Compounds that aren't any: pork is no wine, and the brand "GENUSS" sells ham. */
    private val FALSE_ENDINGS = mapOf("wein" to "schwein", "nuss" to "genuss")

    /** Does [term] name what the thing is: the word itself or the end of a compound, one or many ("milch" ~ "vollmilch", not "milchreis")? */
    fun isHead(term: String, word: String): Boolean {
        if (Spelling.same(term, word)) return true
        if (term == "ei") return word.endsWith("eier")
        if (term.length < 3 || FALSE_ENDINGS[term]?.let(word::contains) == true) return false
        val stems = if (term.length >= 5 && term.last() in "ne") listOf(term, term.dropLast(1)) else listOf(term)
        return stems.any { stem -> HEAD_ENDINGS.any { word.endsWith(stem + it) } }
    }

    private val HEAD_ENDINGS = listOf("", "n", "e", "en", "s")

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
    /** "1 kg" in "mehl 1 kg": the names lack it, so it only decides the order. */
    private val size: Quantity? = SIZE.findAll(query.lowercase()).lastOrNull()?.let { QuantityParser.parse(it.value) }

    /** Words every hit must contain. */
    val required: List<String> = Words.meaningful(if (size == null) query else query.lowercase().replace(SIZE, " ")).distinct()
        .ifEmpty { Words.meaningful(query).distinct() }

    /** The search without its size and in the other word for the same thing ("toilettenpapier"); null when it has neither. */
    val plain: String? = required.joinToString(" ") { OTHER_WORDS[it]?.first()?.joinToString(" ") ?: it }
        .takeIf { required.isNotEmpty() && (size != null || required.any { it in OTHER_WORDS }) }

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
            .sortedWith(compareByDescending<Scored> { it.named }.thenByDescending { it.optional }.thenBy { it.extra }.thenBy { it.index })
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

    /** A broader search for shops whose search needs every word: the brand's whole range, [plain], or the query without its last word. */
    fun broader(chain: Chain): String? =
        KnownNames.wholeRange(chain, required) ?: plain ?: if (required.size >= 3) required.dropLast(1).joinToString(" ") else null

    /** "MONSTER Energy Drink" in Lidl's or PENNY's weekly offers usually means all kinds of the brand that was searched for. */
    private fun mayBeAnyKind(offer: Offer): Boolean {
        if (!offer.product.key.chain.listsOnlyOffers) return false
        val name = ProductName.of(offer.product)
        return name.isOnlyBrand && name.brand.all { word -> required.any { Spelling.same(it, word) } }
    }

    /** "MONSTER Energy Drink versch. Sorten" says so itself, which makes it a hit for "monster ultra white". */
    private fun isForAllKinds(offer: Offer): Boolean = mayBeAnyKind(offer) && ProductName.of(offer.product).severalKinds

    private data class Scored(
        val offer: Offer,
        val matched: Int,
        /** So many search words say what it is; the others are only part of its name ("Tirol Milch Teebutter" for "milch"). */
        val named: Int,
        val optional: Int,
        val extra: Int,
        val index: Int,
    )

    private fun score(offer: Offer, index: Int): Scored {
        val words = Words.meaningful(searchText(offer.product))
        val implied = KnownNames.implied(offer.product)
        val keywords = Words.meaningful(offer.product.keywords.orEmpty())
        val allWords = Words.all(searchText(offer.product) + " " + offer.product.quantity?.label().orEmpty())
        val brand = Words.meaningful(offer.product.brand.orEmpty()).filter { it !in Words.generic }
        val wholeBrand = brand.isNotEmpty() && brand.all { word -> required.any { Spelling.same(it, word) } }
        val own = if (wholeBrand) words else words.toMutableList().also { left -> brand.forEach(left::remove) }
        return Scored(
            offer = offer,
            matched = required.count { term ->
                Words.matchesAny(term, words) || term in implied || isOil(term, offer.product) || Words.matchesAny(term, keywords) ||
                    OTHER_WORDS[term].orEmpty().any { other -> other.all { Words.matchesAny(it, words) } }
            },
            named = required.count { term ->
                own.any { Words.isHead(term, it) } || term in implied || isOil(term, offer.product) ||
                    (term.length >= 6 && own.zipWithNext().any { (a, b) -> a + b == term }) ||
                    OTHER_WORDS[term].orEmpty().any { other -> other.all { word -> own.any { Words.isHead(word, it) || (word.length >= 6 && it.startsWith(word)) } } }
            },
            optional = optional.count { o -> allWords.any { it == o } } + if (size != null && ProductMatcher.sameSize(size, offer.product.quantity) == true) SAME_SIZE else 0,
            // packaging words don't make a hit less exact ("0,33l Dose" vs "6x0,33l")
            extra = words.count { w -> w !in Words.generic && required.none { Words.matches(it, w) } },
            index = index,
        )
    }

    /** "öl" is the end of "Sonnenblumenöl", but folded to "ol" it would also be the end of "Tirol" and "Aperol". */
    private fun isOil(term: String, product: Product): Boolean = term == "ol" && OIL.containsMatchIn(product.name.lowercase())

    companion object {
        const val MAX_SIMILAR = 5
        private const val SAME_SIZE = 3
        private val OIL = Regex("""öle?(?!\p{L})""")
        private val SIZE = Regex(
            """(?<![\p{L}\d])\d+(?:[.,]\d+)?\s*(?:[x×]\s*\d+(?:[.,]\d+)?\s*)?(?:kg|dag|gr?|ml|cl|liter|lt?|stk|stück|stueck|rollen)(?![\p{L}\d])\.?""",
        )

        /**
         * Everyday words and what the shops write instead, all already normalised. Each entry of a list is one way to say
         * it; the first one is also used to ask a shop again. For searching only: a product comparison takes no synonyms
         * from here.
         */
        private val OTHER_WORDS: Map<String, List<List<String>>> = buildMap {
            fun say(word: String, vararg others: String) = put(word, others.map { it.split(' ') })
            say("klopapier", "toilettenpapier", "toilettepapier")
            say("hackfleisch", "faschiertes", "faschiert")
            say("weintrauben", "trauben")
            say("hafermilch", "haferdrink", "hafer drink")
            say("sojamilch", "sojadrink", "soja drink")
            say("mandelmilch", "mandeldrink", "mandel drink")
            say("haltbarmilch", "haltbare milch", "haltbare vollmilch")
            say("kaffeebohnen", "ganze bohne")
            say("kaffee", "caffe", "espresso")
            say("tiefkuhlpizza", "pizza")
            say("marmelade", "konfiture", "fruchtaufstrich")
            say("marillenmarmelade", "marille marmelade", "marille konfiture", "marille fruchtaufstrich")
            listOf("erdapfel" to "kartoffel", "kartoffel" to "erdapfel", "kartoffeln" to "erdapfel").forEach { (word, other) -> say(word, other) }
            say("paradeiser", "tomaten")
            say("quark", "topfen")
            say("wodka", "vodka")
            say("nudeln", "teigwaren", "pasta", "spaghetti", "linguine", "fettuccine")
        }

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
