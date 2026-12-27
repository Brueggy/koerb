package at.koerb.sources

import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.RegionContext
import at.koerb.refresh.RefreshPolicy
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.toLocalDateTime
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Asks the shop less often:
 *  - A search is answered from memory for [keepFor], so going back, searching again or comparing the basket twice
 *    costs no new requests. [refresh] (the daily check, "Jetzt prüfen") always asks the shop.
 *  - After a refusal (401, 403, 429) the shop isn't asked at all for a while, by searches or by checks.
 */
class CachedSource(
    private val inner: ChainSource,
    private val clock: Clock = Clock.System,
    private val keepFor: Duration = 10.minutes,
) : ChainSource {
    override val chain: Chain get() = inner.chain

    private data class Key(val query: String, val region: RegionContext, val limit: Int)
    private class Answer(val at: Instant, val offers: List<Offer>)
    private class Pause(val until: Instant, val reason: String)

    private val mutex = Mutex()
    private val answers = LinkedHashMap<Key, Answer>()
    private var pause: Pause? = null

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> = mutex.withLock {
        val key = Key(query.trim().lowercase().replace(Regex("""\s+"""), " "), region, limit)
        val now = clock.now()
        // "in" also drops answers from the future, after the phone's clock was set back
        answers[key]?.takeIf { now - it.at in Duration.ZERO..keepFor }?.let { return@withLock it.offers }
        val offers = askShop { inner.search(query, region, limit) }
        answers.remove(key) // so that it goes to the end
        answers[key] = Answer(clock.now(), offers)
        while (answers.size > MAX_ANSWERS) answers.remove(answers.keys.first())
        offers
    }

    /** Not kept in memory: a brand is gone through once a day, and its pages would push out the searches. */
    override suspend fun searchPage(query: String, region: RegionContext, page: Int): SearchPage =
        mutex.withLock { askShop { inner.searchPage(query, region, page) } }

    override val hasSalesList: Boolean get() = inner.hasSalesList

    override suspend fun salesPage(region: RegionContext, page: Int): SearchPage = mutex.withLock { askShop { inner.salesPage(region, page) } }

    /** A check of many products takes a while: searches go in between, at the shop's pace (PoliteGate), instead of waiting for its end. */
    override suspend fun refresh(products: List<Product>, region: RegionContext): Map<ProductKey, RefreshResult> {
        mutex.withLock { checkPause() }
        val results = inner.refresh(products, region)
        results.values.filterIsInstance<RefreshResult.Failed>().firstOrNull { it.pause != null }?.let { mutex.withLock { startPause(it.pause!!, it.reason) } }
        return results
    }

    private fun checkPause() {
        pause?.let { p ->
            // longer than any pause: the phone's clock was set back
            if (clock.now() < p.until && p.until - clock.now() <= MAX_PAUSE) throw ShopPausedException("${p.reason.substringBefore(',')}, Körb fragt erst ab ${timeOfDay(p.until)} wieder")
            pause = null
        }
    }

    private suspend fun <T> askShop(block: suspend () -> T): T {
        checkPause()
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            shopPause(e)?.let { startPause(it, shopErrorText(e)) }
            throw e
        }
    }

    private fun startPause(duration: Duration, reason: String) {
        pause = Pause(clock.now() + duration, reason)
    }

    private fun timeOfDay(instant: Instant): String {
        val t = (instant + 1.minutes).toLocalDateTime(RefreshPolicy.ZONE) // the next full minute
        return "${t.hour.toString().padStart(2, '0')}:${t.minute.toString().padStart(2, '0')}"
    }

    private companion object {
        const val MAX_ANSWERS = 60
    }
}

/** The shop refused a request a moment ago, so it isn't asked now. */
class ShopPausedException(message: String) : Exception(message)
