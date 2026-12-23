package at.koerb.sales

import at.koerb.alerts.NotificationContent
import at.koerb.data.KoerbRepository
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.ProductKey
import at.koerb.model.RegionContext
import at.koerb.refresh.RefreshPolicy
import at.koerb.sources.ChainSource
import at.koerb.sources.shopErrorText
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/** What one check found out: sales that weren't there before, by brand or store, and those whose shop didn't answer. */
data class SalesReport(val checked: Int, val news: Map<SaleLine, List<Offer>>, val failed: Map<SaleLine, String>)

/**
 * Goes through the products of every followed brand and keeps those on sale. The shops have no list of a brand's
 * sales that Körb knows of, so this reads the hits of a search for the brand, page by page, once a day.
 * A whole store can be followed where the shop lists everything it has on sale ([ChainSource.hasSalesList]).
 */
class SalesChecker(
    private val repository: KoerbRepository,
    private val sources: Map<Chain, ChainSource>,
    private val clock: Clock = Clock.System,
) {
    private val mutex = Mutex()

    suspend fun isDue(): Boolean = dueLines(force = false).isNotEmpty()

    /** [force]: also brands that were checked today already, except in the last [MIN_GAP]. */
    suspend fun check(force: Boolean = false, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): SalesReport = mutex.withLock {
        val region = repository.regionContext()
        val lines = dueLines(force)
        val progress = Mutex()
        var done = 0
        onProgress(0, lines.size)
        val results = coroutineScope {
            lines.groupBy { it.chain }.map { (chain, chainLines) ->
                async {
                    chainLines.map { line ->
                        val result = runCatching { checkLine(line, sources.getValue(chain), region) }
                        (result.exceptionOrNull() as? CancellationException)?.let { throw it }
                        result.exceptionOrNull()?.let { repository.setSalesError(line, shopErrorText(it)) }
                        progress.withLock { onProgress(++done, lines.size) }
                        line to result
                    }
                }
            }.awaitAll().flatten()
        }
        SalesReport(
            checked = results.count { it.second.isSuccess },
            news = results.mapNotNull { (line, result) -> result.getOrNull()?.takeIf { it.isNotEmpty() }?.let { line to it } }.toMap(),
            failed = results.mapNotNull { (line, result) -> result.exceptionOrNull()?.let { line to shopErrorText(it) } }.toMap(),
        )
    }

    private suspend fun dueLines(force: Boolean): List<SaleLine> {
        val now = clock.now()
        val visible = repository.regionContext().visibleChains()
        return repository.followedLines().filter { followed ->
            val last = followed.lastCheckedAt
            val source = sources[followed.line.chain]
            followed.line.chain in visible && source != null && (!followed.line.wholeStore || source.hasSalesList) &&
                // a time in the future: the phone's clock was set back
                (last == null || last > now || if (force) now - last >= MIN_GAP else RefreshPolicy.isRefreshDue(last, now))
        }.map { it.line }
    }

    /** Returns the new sales. */
    private suspend fun checkLine(line: SaleLine, source: ChainSource, region: RegionContext): List<Offer> =
        if (line.wholeStore) checkStore(line, source, region) else checkBrand(line, source, region)

    private suspend fun checkStore(line: SaleLine, source: ChainSource, region: RegionContext): List<Offer> {
        val list = source.readSalesList(region)
        // a store always has something on sale: more likely the list has moved, so the last known sales stay
        check(list.offers.isNotEmpty()) { "die Liste der Aktionen ist leer" }
        repository.setOffersRead(line.chain, list.offers) // so that NormalPriceReader needn't ask for the same list again
        val sales = list.offers.filter { !it.isNormalPrice }
        return repository.storeSales(line, sales, sales.size, list.complete)
    }

    private suspend fun checkBrand(line: SaleLine, source: ChainSource, region: RegionContext): List<Offer> {
        var products = emptyList<Offer>()
        var complete = true
        for (query in line.queries) {
            val found = LinkedHashMap<ProductKey, Offer>()
            val seen = HashSet<ProductKey>()
            var page = 0
            var more = true
            var repeated = false
            while (more && page < MAX_PAGES) {
                val answer = source.searchPage(query, region, page++)
                val fresh = answer.offers.filter { seen.add(it.product.key) }
                val ofLine = fresh.filter { it.product in line }
                ofLine.forEach { found[it.product.key] = it }
                // The best hits come first: after a page without the brand, there's nothing more of it. Only at the
                // start is it worth a second look.
                repeated = answer.hasMore && fresh.isEmpty() && answer.offers.isNotEmpty() // the shop doesn't turn the page
                more = answer.hasMore && fresh.isNotEmpty() && (ofLine.isNotEmpty() || (found.isEmpty() && page < 2))
            }
            products = found.values.toList()
            complete = !more && !repeated
            if (products.isNotEmpty()) break
        }
        return repository.storeSales(line, products.filter { it.isSale }, products.size, complete)
    }

    companion object {
        /** At most 256 (SPAR) to 480 products per brand and day. */
        const val MAX_PAGES = 8

        /** For a whole store and day. SPAR needs the most, about 48: it sends only 32 products per page. */
        const val MAX_LIST_PAGES = 60
        val MIN_GAP = 10.minutes
    }
}

/** Everything a shop has on sale, or as much as it let Körb read ([complete] = all of it). */
internal class SalesList(val offers: List<Offer>, val complete: Boolean)

/** Reads the shop's list of everything on sale, page by page. */
internal suspend fun ChainSource.readSalesList(region: RegionContext): SalesList {
    val found = LinkedHashMap<ProductKey, Offer>()
    var page = 0
    var asked = 0
    var more = true
    var repeated = false
    var before = emptySet<ProductKey>()
    while (more && asked < SalesChecker.MAX_LIST_PAGES) {
        val answer = salesPage(region, page)
        asked++
        page = answer.next ?: (page + 1)
        answer.offers.forEach { found.getOrPut(it.product.key) { it } }
        val keys = answer.offers.mapTo(HashSet()) { it.product.key }
        // The same page again: the shop doesn't turn it. Known products alone say nothing, they can be in several departments.
        repeated = answer.hasMore && keys.isNotEmpty() && keys == before
        before = keys
        more = answer.hasMore && !repeated // a page can be empty when all its offers are over
    }
    return SalesList(found.values.toList(), complete = !more && !repeated)
}

/** One notification for everything that went on sale since the check before. */
object SalesNotification {
    fun compose(news: Map<SaleLine, List<Offer>>): NotificationContent? {
        // a product can belong to a followed brand and to a followed store: it's told once, under the brand
        val told = HashSet<ProductKey>()
        val once = news.entries.sortedBy { it.key.wholeStore }
            .map { (line, offers) -> line to offers.filter { told.add(it.product.key) } }
            .filter { (_, offers) -> offers.isNotEmpty() }
        val count = once.sumOf { it.second.size }
        if (count == 0) return null
        // the biggest reduction of each brand first, so every brand shows up before the list is cut off
        val lines = once.flatMap { (line, offers) ->
            offers.sortedByDescending { it.discountPercent ?: 0 }.mapIndexed { place, offer -> Triple(place, line, offer) }
        }.sortedBy { it.first }.map { (_, line, offer) -> line(line, offer) }
        val brands = once.joinToString(" · ") { (line, offers) -> "${line.label} ${offers.size}" }
        return NotificationContent(if (count == 1) "Neu in Aktion" else "$count Produkte neu in Aktion", lines, brands)
    }

    private fun line(line: SaleLine, offer: Offer): String {
        val percent = offer.discountPercent?.let { " (−$it %)" }.orEmpty()
        val deal = offer.multiBuy
        val price = if (deal != null) "${deal.pricePerItem.format()} je Stück ab ${deal.quantity} Stk." else offer.price.format()
        return "🏷️ ${offer.product.name} · ${line.chain.displayName} $price$percent"
    }
}
