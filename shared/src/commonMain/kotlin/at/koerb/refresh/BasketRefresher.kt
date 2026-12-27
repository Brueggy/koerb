package at.koerb.refresh

import at.koerb.alerts.PriceChangeDetector
import at.koerb.alerts.PriceEvent
import at.koerb.compare.SameProduct
import at.koerb.compare.announcing
import at.koerb.data.BasketEntry
import at.koerb.data.KoerbRepository
import at.koerb.data.priceScope
import at.koerb.data.toSnapshot
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.RegionContext
import at.koerb.receipt.PhotoProducts
import at.koerb.sources.ChainSource
import at.koerb.sources.RefreshResult
import at.koerb.sources.shopErrorText
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.toLocalDateTime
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
    /** Some shops didn't answer: worth another try, with only those ([BasketRefresher.refresh] with `onlyFailed`). */
    val shouldRetry: Boolean get() = failedChains.isNotEmpty()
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
    private val running = MutableStateFlow(false)

    /** A check is under way, whoever started it. */
    val isRunning: StateFlow<Boolean> = running.asStateFlow()

    /** Products that the last check got no answer for; null if this process hasn't checked yet. */
    private var unanswered: Set<String>? = null

    /** [onlyFailed]: only what the shops didn't answer for in the last check. */
    suspend fun refresh(onlyFailed: Boolean = false): RefreshReport = mutex.withLock {
        running.value = true
        try {
            check(onlyFailed)
        } finally {
            running.value = false
        }
    }

    private suspend fun check(onlyFailed: Boolean): RefreshReport {
        val startedAt = clock.now()
        val region = repository.regionContext()
        val entries = repository.basketSnapshot().let { all ->
            if (!onlyFailed) return@let all
            val keys = unanswered
            val failedBefore = repository.refreshProblems()?.byChain.orEmpty()
            all.filter { if (keys != null) it.item.productKey in keys else it.product.key.chain.name in failedBefore }
        }
        val events = mutableListOf<PriceEvent>()
        val failed = mutableMapOf<Chain, String>()
        val unsupported = mutableSetOf<Chain>()
        val noAnswer = mutableSetOf<String>()
        var checked = 0

        // the shops answer side by side, each at its own pace; what they said is then gone through one by one
        val byChain = entries.groupBy { it.product.key.chain }
        val answers = coroutineScope {
            byChain.mapNotNull { (chain, chainEntries) -> sources[chain]?.let { chain to async { ask(it, chainEntries.map { entry -> entry.product }, region) } } }
                .map { (chain, answer) -> chain to answer.await() }.toMap()
        }
        for ((chain, chainEntries) in byChain) {
            val answer = answers[chain]
            if (answer == null) {
                unsupported += chain
                continue
            }
            val results = answer.getOrElse { e ->
                failed[chain] = shopErrorText(e)
                noAnswer += chainEntries.map { it.item.productKey }
                continue
            }

            for (entry in chainEntries) {
                val key = entry.item.productKey
                val watched = entry.watchedItem()
                when (val result = results[entry.product.key] ?: RefreshResult.Failed("keine Antwort")) {
                    is RefreshResult.Found -> {
                        checked++
                        repository.setMissCount(key, 0)
                        repository.rememberNormalPrices(listOf(result.offer))
                        if (result.offer.isNormalPrice) {
                            events += backToRemembered(entry, result.offer)
                            continue
                        }
                        val before = if (result.offer.available) null else repository.rememberedPrice(entry.product)
                        if (before != null) {
                            // an offer that starts later: until then the normal price counts
                            events += backToRemembered(entry, before.announcing(result.offer))
                            continue
                        }
                        val offer = repository.withSinglePrices(listOf(result.offer)).single()
                        val previous = if (repository.isForAnotherAmount(offer)) null else entry.latest?.toSnapshot()
                        val detected = detector.detect(watched, previous, offer.toSnapshot())
                        repository.recordObservation(offer)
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
                        val ended = entry.latest?.validUntilEpochDay?.let { it < startedAt.toLocalDateTime(RefreshPolicy.ZONE).date.toEpochDays() } == true
                        val over = misses >= missesBeforeUnavailable || entry.hasRememberedPrice || ended
                        val before = if (over) repository.rememberedPrice(entry.product) else null
                        if (before != null) {
                            events += backToRemembered(entry, before)
                        } else {
                            val counted = if (ended) missesBeforeUnavailable else misses
                            events += detector.detect(watched, entry.latest?.toSnapshot(), current = null, consecutiveMisses = counted)
                            if (counted == missesBeforeUnavailable) repository.recordUnavailable(key)
                        }
                    }
                    is RefreshResult.Failed -> {
                        failed[chain] = result.reason
                        noAnswer += key
                    }
                }
            }
        }

        if (checked > 0 || failed.isEmpty()) repository.setLastSuccessfulRefresh(clock.now())
        repository.setRefreshProblems(startedAt, failed)
        unanswered = noAnswer
        return RefreshReport(events, checked, failed, unsupported)
    }

    private suspend fun ask(source: ChainSource, products: List<Product>, region: RegionContext): Result<Map<ProductKey, RefreshResult>> = try {
        val (own, listed) = products.partition { PhotoProducts.isOwnKey(it.key) }
        Result.success((if (listed.isEmpty()) emptyMap() else source.refresh(listed, region)) + own.associate { it.key to findOnline(source, it, region) })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private val BasketEntry.hasRememberedPrice: Boolean get() = latest?.priceScope()?.rememberedFrom != null

    /**
     * For a product that the user knows from a photo, the shop has no id. Should it list the product one day, maybe on
     * offer, it is recognised like in a comparison.
     */
    private suspend fun findOnline(source: ChainSource, product: Product, region: RegionContext): RefreshResult {
        val match = try {
            SameProduct.find(product, source.search(SameProduct.searchQuery(product), region))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return RefreshResult.Failed(shopErrorText(e))
        }
        val same = match?.takeIf { it.certain && it.sameSize != false } ?: return RefreshResult.NotFound
        return RefreshResult.Found(same.offer.copy(product = same.offer.product.copy(key = product.key)))
    }

    /** The shop doesn't show the product (any more), but [known] is its normal price or one from a photo: that counts now. */
    private suspend fun backToRemembered(entry: BasketEntry, known: Offer): List<PriceEvent> {
        val previous = entry.latest?.toSnapshot()
        val events = when (previous?.available) {
            // Körb has only learnt the price of something that was missing: it isn't back
            false -> emptyList()
            else -> detector.detect(entry.watchedItem(), previous, known.toSnapshot())
        }
        repository.recordObservation(known)
        return events.map { if (it is PriceEvent.Rose) it.copy(offerOver = known.isNormalPrice && !entry.hasRememberedPrice) else it }
    }
}
