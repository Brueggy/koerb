package at.koerb.sales

import at.koerb.data.KoerbRepository
import at.koerb.model.Chain
import at.koerb.refresh.RefreshPolicy
import at.koerb.sources.ChainSource
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

/**
 * Lidl's and PENNY's websites show little more than what is on offer, but many offers name the normal price ("statt
 * € 1,69"). This reads both lists once a day, in one to three requests each, so that Körb still knows those prices when
 * the offers are over.
 */
class NormalPriceReader(
    private val repository: KoerbRepository,
    private val sources: Map<Chain, ChainSource>,
    private val clock: Clock = Clock.System,
) {
    suspend fun isDue(): Boolean = dueSources().isNotEmpty()

    /** Reads what is due. A shop that doesn't answer is left alone for [RETRY_AFTER]; nobody is told, nothing gets lost. */
    suspend fun readIfDue() {
        for (source in dueSources()) {
            repository.setOffersTried(source.chain)
            try {
                val list = source.readSalesList(repository.regionContext())
                if (list.offers.isNotEmpty()) repository.setOffersRead(source.chain, list.offers)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // the next try is due soon enough
            }
        }
    }

    private suspend fun dueSources(): List<ChainSource> {
        val now = clock.now()
        val visible = repository.regionContext().visibleChains()
        return KoerbRepository.NORMAL_PRICE_CHAINS.filter { it in visible }.mapNotNull { sources[it] }.filter { source ->
            val read = repository.offersReadAt(source.chain)
            val tried = repository.offersTriedAt(source.chain)
            // a time in the future: the phone's clock was set back
            source.hasSalesList && (read == null || read > now || RefreshPolicy.isRefreshDue(read, now)) &&
                (tried == null || tried > now || now - tried >= RETRY_AFTER)
        }
    }

    companion object {
        val RETRY_AFTER = 1.hours
    }
}
