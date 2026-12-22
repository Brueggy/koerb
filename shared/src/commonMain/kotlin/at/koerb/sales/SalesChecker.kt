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

/** What one check found out: sales that weren't there before, by brand, and brands whose shop didn't answer. */
data class SalesReport(val checked: Int, val news: Map<SaleLine, List<Offer>>, val failed: Map<SaleLine, String>)

/**
 * Goes through the products of every followed brand and keeps those on sale. The shops have no list of a brand's
 * sales that Körb knows of, so this reads the hits of a search for the brand, page by page, once a day.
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
            followed.line.chain in visible && followed.line.chain in sources &&
                // a time in the future: the phone's clock was set back
                (last == null || last > now || if (force) now - last >= MIN_GAP else RefreshPolicy.isRefreshDue(last, now))
        }.map { it.line }
    }

    /** Returns the new sales. */
    private suspend fun checkLine(line: SaleLine, source: ChainSource, region: RegionContext): List<Offer> {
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
        /** At most 400 to 480 products per brand and day. */
        const val MAX_PAGES = 8
        val MIN_GAP = 10.minutes
    }
}

/** One notification for everything that went on sale since the check before. */
object SalesNotification {
    fun compose(news: Map<SaleLine, List<Offer>>): NotificationContent? {
        val count = news.values.sumOf { it.size }
        if (count == 0) return null
        // the biggest reduction of each brand first, so every brand shows up before the list is cut off
        val lines = news.flatMap { (line, offers) ->
            offers.sortedByDescending { it.discountPercent ?: 0 }.mapIndexed { place, offer -> Triple(place, line, offer) }
        }.sortedBy { it.first }.map { (_, line, offer) -> line(line, offer) }
        val brands = news.entries.filter { it.value.isNotEmpty() }.joinToString(" · ") { "${it.key.name} ${it.value.size}" }
        return NotificationContent(if (count == 1) "Neu in Aktion" else "$count Produkte neu in Aktion", lines, brands)
    }

    private fun line(line: SaleLine, offer: Offer): String {
        val percent = offer.discountPercent?.let { " (−$it %)" }.orEmpty()
        val deal = offer.multiBuy
        val price = if (deal != null) "${deal.pricePerItem.format()} je Stück ab ${deal.quantity} Stk." else offer.price.format()
        return "🏷️ ${offer.product.name} · ${line.chain.displayName} $price$percent"
    }
}
