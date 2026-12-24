package at.koerb.history

import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Quantity
import at.koerb.scan.ProductMatcher

/** A basket product that still needs older history. */
data class HistoryTarget(
    val productKey: String,
    val chain: Chain,
    val chainProductId: String,
    val name: String,
    val brand: String? = null,
    val quantity: Quantity? = null,
    val gtin: String? = null,
    /** Newest price Körb has seen; used to reject matches whose prices are on another scale (per kg vs. per pack). */
    val currentPrice: Cents? = null,
    /** The price each of the multi-buy deal that runs now, see [HistoryMerge.withoutRunningDeal]. */
    val dealPrice: Cents? = null,
)

/** How an archive product was tied to a basket product, best first. */
enum class MatchKind(val label: String) {
    ID("Artikelnummer"),
    GTIN("Barcode"),
    NAME("Name und Größe"),
}

data class ArchiveMatch(
    val productKey: String,
    val kind: MatchKind,
    val archiveId: String,
    val archiveName: String,
    /** 1.0 for id and barcode; word overlap for name matches. */
    val score: Double,
    val history: List<ArchivePoint>,
)

/**
 * Ties archive products to basket products, item by item while the archive streams past. Pure.
 *
 * Every chain is covered, each the best way its data allows:
 * - BILLA, SPAR: the archive uses Körb's own product ids, so only the exact id counts.
 * - any chain, when Körb knows a barcode: archive ids that are GTINs (dm) match exactly.
 * - other chains (HOFER, MPREIS, and LIDL / PENNY should the archive ever carry them): same chain, nearly the same
 *   name and the same pack size. Different sizes never match; without a known size the names must be almost equal.
 * A match is dropped if its newest price is less than half or more than double Körb's current price.
 */
class ArchiveMatcher(targets: List<HistoryTarget>) {
    private val byId: Map<Pair<Chain, String>, List<HistoryTarget>> = targets.groupBy { it.chain to it.chainProductId }
    private val byGtin: Map<Pair<Chain, String>, List<HistoryTarget>> = targets
        .filter { !it.gtin.isNullOrBlank() }
        .groupBy { it.chain to ProductMatcher.normalizeGtin(it.gtin!!) }
    private val byName: Map<Chain, List<Pair<HistoryTarget, Set<String>>>> = targets
        .filter { it.chain !in HeissePreiseArchive.ID_CHAINS }
        .map { it to ProductMatcher.words(listOfNotNull(it.brand, it.name).joinToString(" ")) }
        .filter { (_, words) -> words.isNotEmpty() }
        .groupBy { (target, _) -> target.chain }
    private val best = mutableMapOf<String, ArchiveMatch>()

    /** Cheap pre-check before an item's history is parsed. */
    fun accepts(chain: Chain, id: String, name: String): Boolean {
        if ((chain to id) in byId) return true
        if (id.all(Char::isDigit) && (chain to ProductMatcher.normalizeGtin(id)) in byGtin) return true
        val named = byName[chain] ?: return false
        val words = ProductMatcher.words(name)
        return named.any { (_, targetWords) -> targetWords.any(words::contains) }
    }

    fun offer(item: ArchiveItem) {
        byId[item.chain to item.id]?.forEach { consider(it, item, MatchKind.ID, 1.0) }
        if (item.id.all(Char::isDigit)) {
            byGtin[item.chain to ProductMatcher.normalizeGtin(item.id)]?.forEach { consider(it, item, MatchKind.GTIN, 1.0) }
        }
        val itemWords = ProductMatcher.words(item.name)
        byName[item.chain]?.forEach { (target, targetWords) ->
            val score = nameScore(targetWords, target.quantity, itemWords, item.quantity) ?: return@forEach
            consider(target, item, MatchKind.NAME, score)
        }
    }

    /** By product key. */
    fun results(): Map<String, ArchiveMatch> = best.toMap()

    private fun consider(target: HistoryTarget, item: ArchiveItem, kind: MatchKind, score: Double) {
        val archived = item.history.last().price
        // the archive has the price each of a running deal: 1+1 gratis is just under half
        if (!plausible(target.currentPrice, archived) && !(target.dealPrice != null && plausible(target.dealPrice, archived))) return
        val candidate = ArchiveMatch(target.productKey, kind, item.id, item.name, score, item.history)
        val current = best[target.productKey]
        if (current == null || candidate.isBetterThan(current)) best[target.productKey] = candidate
    }

    private fun ArchiveMatch.isBetterThan(other: ArchiveMatch): Boolean = when {
        kind != other.kind -> kind.ordinal < other.kind.ordinal
        score != other.score -> score > other.score
        else -> history.last().date > other.history.last().date
    }

    companion object {
        /** Word overlap needed when both pack sizes are known and equal. */
        const val MIN_NAME_SCORE = 0.6

        /** Word overlap needed when a pack size is unknown. */
        const val MIN_NAME_SCORE_WITHOUT_SIZE = 0.85

        fun nameScore(targetWords: Set<String>, targetQuantity: Quantity?, itemWords: Set<String>, itemQuantity: Quantity?): Double? {
            if (targetWords.isEmpty() || itemWords.isEmpty()) return null
            val overlap = targetWords.intersect(itemWords).size.toDouble() / targetWords.union(itemWords).size
            return when (ProductMatcher.sameSize(targetQuantity, itemQuantity)) {
                true -> overlap.takeIf { it >= MIN_NAME_SCORE }
                false -> null
                null -> overlap.takeIf { it >= MIN_NAME_SCORE_WITHOUT_SIZE }
            }
        }

        fun plausible(current: Cents?, archived: Cents): Boolean {
            if (current == null || current.value <= 0 || archived.value <= 0) return true
            val ratio = archived.value.toDouble() / current.value
            return ratio in 0.5..2.0
        }
    }
}
