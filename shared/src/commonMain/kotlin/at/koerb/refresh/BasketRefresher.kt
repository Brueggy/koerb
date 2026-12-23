package at.koerb.refresh

import at.koerb.alerts.PriceChangeDetector
import at.koerb.alerts.PriceEvent
import at.koerb.compare.announcing
import at.koerb.data.BasketEntry
import at.koerb.data.KoerbRepository
import at.koerb.data.priceScope
import at.koerb.data.toSnapshot
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.sources.ChainSource
import at.koerb.sources.RefreshResult
import at.koerb.sources.shopErrorText
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

data class RefreshReport(
    val events: List<PriceEvent>,
    /** Basket items the shops answered for (found or not found). */
    val checked: Int,
    val failedChains: Map<Chain, String>,
    /** Chains in the basket that have no adapter (yet). */
    val unsupportedChains: Set<Chain>,
) {
    /** Nothing could be checked although there was something to check: worth a retry. */
    val shouldRetry: Boolean get() = checked == 0 && failedChains.isNotEmpty()
}

/** Checks every basket item against its chain and turns changes into [PriceEvent]s. Platform-independent. */
class BasketRefresher(
    private val repository: KoerbRepository,
    private val sources: Map<Chain, ChainSource>,
    private val detector: PriceChangeDetector = PriceChangeDetector(),
    private val clock: Clock = Clock.System,
    private val missesBeforeUnavailable: Int = 2,
) {
    private val mutex = Mutex()

    suspend fun refresh(): RefreshReport = mutex.withLock {
        val startedAt = clock.now()
        val region = repository.regionContext()
        val entries = repository.basketSnapshot()
        val events = mutableListOf<PriceEvent>()
        val failed = mutableMapOf<Chain, String>()
        val unsupported = mutableSetOf<Chain>()
        var checked = 0

        for ((chain, chainEntries) in entries.groupBy { it.product.key.chain }) {
            val source = sources[chain]
            if (source == null) {
                unsupported += chain
                continue
            }
            val results = try {
                source.refresh(chainEntries.map { it.product }, region)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed[chain] = shopErrorText(e)
                continue
            }

            for (entry in chainEntries) {
                val key = entry.item.productKey
                val watched = entry.watchedItem()
                val previous = entry.latest?.toSnapshot()
                when (val result = results[entry.product.key] ?: RefreshResult.Failed("keine Antwort")) {
                    is RefreshResult.Found -> {
                        checked++
                        repository.setMissCount(key, 0)
                        repository.rememberNormalPrices(listOf(result.offer))
                        val normal = if (result.offer.available) null else repository.normalPrice(entry.product)
                        if (normal != null) {
                            // an offer that starts later: until then the normal price counts
                            events += becameNormal(entry, normal.announcing(result.offer))
                            continue
                        }
                        val detected = detector.detect(watched, previous, result.offer.toSnapshot())
                        repository.recordObservation(result.offer)
                        events += if (detected.any { it is PriceEvent.Dropped }) {
                            // only now is the new price part of the history
                            val newLow = repository.priceStats(key).newLow
                            detected.map { if (it is PriceEvent.Dropped) it.copy(newLow = newLow) else it }
                        } else {
                            detected
                        }
                    }
                    RefreshResult.NotFound -> {
                        checked++
                        val misses = entry.item.missCount + 1
                        repository.setMissCount(key, misses)
                        val over = misses >= missesBeforeUnavailable || entry.hasNormalPrice
                        val normal = if (over) repository.normalPrice(entry.product) else null
                        if (normal != null) {
                            events += becameNormal(entry, normal)
                        } else {
                            events += detector.detect(watched, previous, current = null, consecutiveMisses = misses)
                            if (misses == missesBeforeUnavailable) repository.recordUnavailable(key)
                        }
                    }
                    is RefreshResult.Failed -> failed[chain] = result.reason
                }
            }
        }

        if (checked > 0 || entries.isEmpty()) repository.setLastSuccessfulRefresh(clock.now())
        repository.setRefreshProblems(startedAt, failed)
        RefreshReport(events, checked, failed, unsupported)
    }

    private val BasketEntry.hasNormalPrice: Boolean get() = latest?.priceScope() is PriceScope.NormalPrice

    /** The product isn't on offer (any more), and its shop has named the [normal] price: that's what it costs now. */
    private suspend fun becameNormal(entry: BasketEntry, normal: Offer): List<PriceEvent> {
        val previous = entry.latest?.toSnapshot()
        val events = when (previous?.available) {
            // Körb has only learnt the price of something that was missing: it isn't back
            false -> emptyList()
            else -> detector.detect(entry.watchedItem(), previous, normal.toSnapshot())
        }
        repository.recordObservation(normal)
        return events.map { if (it is PriceEvent.Rose) it.copy(offerOver = !entry.hasNormalPrice) else it }
    }
}
