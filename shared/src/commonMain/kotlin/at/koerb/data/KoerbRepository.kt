package at.koerb.data

import at.koerb.alerts.AlertChoice
import at.koerb.alerts.AlertMode
import at.koerb.alerts.PriceSnapshot
import at.koerb.alerts.WatchedItem
import at.koerb.compare.Words
import at.koerb.history.ArchiveMatch
import at.koerb.history.ArchivePoint
import at.koerb.history.BasketStatistics
import at.koerb.history.BasketStats
import at.koerb.history.HeissePreiseArchive
import at.koerb.history.HistoryMerge
import at.koerb.history.HistoryTarget
import at.koerb.history.MatchKind
import at.koerb.history.PricePoint
import at.koerb.history.PriceStatistics
import at.koerb.history.PriceStats
import at.koerb.model.BaseUnit
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.MultiBuy
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.model.RegionContext
import at.koerb.receipt.ConfirmedName
import at.koerb.receipt.ConfirmedNames
import at.koerb.receipt.SeenPrice
import at.koerb.refresh.RefreshPolicy
import at.koerb.sales.FollowedLine
import at.koerb.sales.SaleLine
import at.koerb.sales.SaleOffer
import at.koerb.scan.ProductMatcher
import at.koerb.sources.ReweProducts
import at.koerb.update.AppUpdate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.datetime.LocalDate
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

data class BasketHistory(
    /** By product key. */
    val items: Map<String, PriceStats>,
    val basket: BasketStats,
    /** Where older history came from, by product key (only products with imported history). */
    val sources: Map<String, HistorySource> = emptyMap(),
    /** [basket] for one chain's items only, by chain name (basket filter). */
    val byChain: Map<String, BasketStats> = emptyMap(),
) {
    companion object {
        val EMPTY = BasketHistory(emptyMap(), BasketStats.EMPTY)
    }
}

/** Chains that didn't answer the last basket check that started at [since], with the reason. */
data class RefreshProblems(val since: Instant, val byChain: Map<String, String>) {
    /** Why [row] still shows its old price, or null if it was checked (or added) since. */
    fun reasonFor(row: BasketRow): String? =
        byChain[row.chain]?.takeIf { (row.lastSeenAtEpochMs ?: 0) < since.toEpochMilliseconds() }
}

val BasketRow.multiBuy: MultiBuy? get() = priceCents?.let { MultiBuy.parse(promoText, Cents(it)) }

/** What the row's quantity costs, with a multi-buy deal as far as that many items reach it. */
val BasketRow.lineTotal: Cents? get() = priceCents?.let { multiBuy?.total(count, Cents(it)) ?: Cents(it * count) }

/** The price alarm's target is met right now, by the single price or by a multi-buy deal's price per item. */
val BasketRow.targetReached: Boolean
    get() {
        val target = targetPriceCents ?: return false
        val price = priceCents ?: return false
        return available != false && (multiBuy?.pricePerItem?.value ?: price) <= target
    }

/** Imported history of one product: how it was matched and which days the archive covers. */
data class HistorySource(val kind: MatchKind, val archiveName: String, val from: LocalDate, val until: LocalDate?)

data class HistoryImportStatus(
    val lastAttempt: Instant?,
    val lastSuccess: Instant?,
    val lastError: String?,
    /** Last day the archive tracked each chain, from the newest import. */
    val coverage: Map<Chain, LocalDate>,
    val basketItems: Int,
    /** Products that the archive could have older prices for and that weren't looked up yet. */
    val waiting: Int,
    val withHistory: Int,
    val checkedWithout: Int,
)

/**
 * One product's observations (ordered by id) as price points. Only rows from the newest row's price area
 * count: after switching from the online price to a store, the old online prices aren't comparable.
 */
fun List<PriceObservationEntity>.toPricePoints(): List<PricePoint> {
    val area = maxByOrNull { it.id }?.priceScope()?.area ?: return emptyList()
    return filter { it.priceScope().area == area }
        .sortedBy { it.id }
        .map { PricePoint(Instant.fromEpochMilliseconds(it.observedAtEpochMs), Cents(it.priceCents), it.available) }
}

/** A basket item with everything the refresher needs. */
data class BasketEntry(
    val item: BasketItemEntity,
    val product: Product,
    val latest: PriceObservationEntity?,
) {
    /** The product at its newest known price, or null before the first observation. */
    fun currentOffer(): Offer? = latest?.let {
        Offer(product, PriceScope.parse(it.scope), Cents(it.priceCents), it.regularPriceCents?.let(::Cents), it.promoText, it.available)
    }

    fun watchedItem() = WatchedItem(
        productKey = item.productKey,
        productName = product.name,
        chain = product.key.chain,
        mode = runCatching { AlertMode.valueOf(item.alertMode) }.getOrDefault(AlertMode.ANY_CHANGE),
        targetPrice = item.targetPriceCents?.let(::Cents),
    )
}

class KoerbRepository(
    private val dao: KoerbDao,
    private val clock: Clock = Clock.System,
    /** Normal prices from before this installation, see [KnownPrices]. */
    private val pricesFromBefore: List<Offer> = emptyList(),
) {
    // --- settings ---

    suspend fun bundesland(): Bundesland? = dao.setting(KEY_BUNDESLAND)?.toBundesland()

    fun observeBundesland(): Flow<Bundesland?> = dao.observeSetting(KEY_BUNDESLAND).map { it?.toBundesland() }

    suspend fun setBundesland(bundesland: Bundesland) = dao.putSetting(SettingEntity(KEY_BUNDESLAND, bundesland.name))

    suspend fun storeId(chain: Chain): String? = dao.setting(storeKey(chain))

    suspend fun setStoreId(chain: Chain, storeId: String?) {
        if (storeId(chain).orEmpty() != storeId.orEmpty().trim()) dao.forgetSales(chain.name)
        if (storeId.isNullOrBlank()) dao.deleteSetting(storeKey(chain)) else dao.putSetting(SettingEntity(storeKey(chain), storeId.trim()))
    }

    suspend fun regionContext(): RegionContext = RegionContext(
        bundesland = bundesland() ?: DEFAULT_BUNDESLAND,
        storeIds = Chain.entries.mapNotNull { chain -> storeId(chain)?.let { chain to it } }.toMap(),
    )

    suspend fun lastSuccessfulRefresh(): Instant? = dao.setting(KEY_LAST_REFRESH)?.toLongOrNull()?.let(Instant::fromEpochMilliseconds)

    fun observeLastSuccessfulRefresh(): Flow<Instant?> =
        dao.observeSetting(KEY_LAST_REFRESH).map { it?.toLongOrNull()?.let(Instant::fromEpochMilliseconds) }

    suspend fun setLastSuccessfulRefresh(at: Instant) = dao.putSetting(SettingEntity(KEY_LAST_REFRESH, at.toEpochMilliseconds().toString()))

    // --- new versions of the app, see UpdateChecker ---

    suspend fun updateCheckEnabled(): Boolean = dao.setting(KEY_UPDATE_CHECK) != OFF

    fun observeUpdateCheckEnabled(): Flow<Boolean> = dao.observeSetting(KEY_UPDATE_CHECK).map { it != OFF }

    /** Switching forgets what was found and when, so that the next check starts afresh. */
    suspend fun setUpdateCheckEnabled(enabled: Boolean) {
        if (enabled) dao.deleteSetting(KEY_UPDATE_CHECK) else dao.putSetting(SettingEntity(KEY_UPDATE_CHECK, OFF))
        listOf(KEY_UPDATE_NEXT, KEY_UPDATE_FOUND, KEY_UPDATE_LATER).forEach { dao.deleteSetting(it) }
    }

    suspend fun nextUpdateCheck(): Instant? = dao.setting(KEY_UPDATE_NEXT)?.toLongOrNull()?.let(Instant::fromEpochMilliseconds)

    suspend fun setNextUpdateCheck(at: Instant) = dao.putSetting(SettingEntity(KEY_UPDATE_NEXT, at.toEpochMilliseconds().toString()))

    /** Stored as lines: the version, then its news. */
    fun observeFoundUpdate(): Flow<AppUpdate?> = dao.observeSetting(KEY_UPDATE_FOUND).map { it?.lines()?.let { lines -> AppUpdate(lines.first(), lines.drop(1)) } }

    suspend fun setFoundUpdate(update: AppUpdate?) {
        if (update == null) dao.deleteSetting(KEY_UPDATE_FOUND) else dao.putSetting(SettingEntity(KEY_UPDATE_FOUND, (listOf(update.version) + update.news).joinToString("\n")))
    }

    /** The version that the user doesn't want to hear about for now, and since when. */
    fun observeUpdatePostponed(): Flow<Pair<String, Instant>?> = dao.observeSetting(KEY_UPDATE_LATER).map { stored ->
        val at = stored?.substringAfter('=')?.toLongOrNull() ?: return@map null
        stored.substringBefore('=') to Instant.fromEpochMilliseconds(at)
    }

    suspend fun postponeUpdate(version: String, at: Instant) = dao.putSetting(SettingEntity(KEY_UPDATE_LATER, "$version=${at.toEpochMilliseconds()}"))

    /** Result of a basket check that started at [startedAt]: replaces the problems of the check before. */
    suspend fun setRefreshProblems(startedAt: Instant, failed: Map<Chain, String>) {
        if (failed.isEmpty()) return dao.deleteSetting(KEY_REFRESH_PROBLEMS)
        val lines = failed.map { (chain, reason) -> "${chain.name}=${reason.replace('\n', ' ')}" }
        dao.putSetting(SettingEntity(KEY_REFRESH_PROBLEMS, (listOf(startedAt.toEpochMilliseconds().toString()) + lines).joinToString("\n")))
    }

    suspend fun refreshProblems(): RefreshProblems? = dao.setting(KEY_REFRESH_PROBLEMS)?.toRefreshProblems()

    fun observeRefreshProblems(): Flow<RefreshProblems?> = dao.observeSetting(KEY_REFRESH_PROBLEMS).map { it?.toRefreshProblems() }

    private fun String.toRefreshProblems(): RefreshProblems? {
        val lines = lines()
        val since = lines.first().toLongOrNull() ?: return null
        return RefreshProblems(Instant.fromEpochMilliseconds(since), lines.drop(1).associate { it.substringBefore('=') to it.substringAfter('=') })
    }

    // --- basket ---

    /** Adds one of the product. If it's in the basket already, its quantity and alarm stay as they are. */
    suspend fun addToBasket(offer: Offer) {
        recordObservation(offer)
        val key = offer.product.key.asString()
        if (dao.basketItem(key) != null) return dao.setBasketMissCount(key, 0)
        dao.upsertBasketItem(
            BasketItemEntity(key, clock.now().toEpochMilliseconds(), AlertMode.ANY_CHANGE.name, targetPriceCents = null, missCount = 0),
        )
    }

    /** Returns what was removed, for [restoreToBasket]; the product's price history stays in the database. */
    suspend fun removeFromBasket(productKey: String): BasketItemEntity? =
        dao.basketItem(productKey)?.also { dao.deleteBasketItem(productKey) }

    /** Undoes [removeFromBasket]: same place, quantity and alarm. Does nothing if the product was added again since. */
    suspend fun restoreToBasket(item: BasketItemEntity) {
        if (dao.basketItem(item.productKey) == null) dao.upsertBasketItem(item)
    }

    suspend fun changeCount(productKey: String, delta: Int) = dao.changeBasketCount(productKey, delta)

    suspend fun setAlert(productKey: String, choice: AlertChoice) = dao.setBasketAlert(productKey, choice.mode.name, choice.target?.value)

    fun observeBasket(): Flow<List<BasketRow>> = dao.observeBasket()

    fun observeHistory(productKey: String): Flow<List<PriceObservationEntity>> = dao.observeHistory(productKey)

    /**
     * Week / month / year comparison and lowest prices, per basket item and for the whole basket. Imported
     * archive history (Heisse Preise) fills in the time before Körb's own first price.
     */
    fun observeBasketHistory(): Flow<BasketHistory> = combine(
        dao.observeBasketHistory(),
        dao.observeImportedBasketPrices(),
        dao.observeHistoryImports(),
        dao.observeBasket(),
    ) { rows, imported, imports, basket ->
        val now = clock.now()
        val counts = basket.associate { it.productKey to it.count }
        val importsByKey = imports.associateBy { it.productKey }
        val importedByKey = imported.groupBy { it.productKey }
        val points = rows.groupBy { it.productKey }.mapValues { (key, itemRows) ->
            mergedPoints(itemRows, importedByKey[key].orEmpty(), importsByKey[key])
        }
        BasketHistory(
            items = points.mapValues { (_, itemPoints) -> PriceStatistics.compute(itemPoints, now) },
            basket = BasketStatistics.compute(points, now, counts),
            sources = importedByKey.mapNotNull { (key, prices) ->
                val entry = importsByKey[key] ?: return@mapNotNull null
                val kind = entry.matchKind?.let { k -> MatchKind.entries.firstOrNull { it.name == k } } ?: return@mapNotNull null
                val from = prices.minOfOrNull { it.epochDay } ?: return@mapNotNull null
                key to HistorySource(kind, entry.archiveName.orEmpty(), LocalDate.fromEpochDays(from), entry.coverageEndEpochDay?.let(LocalDate::fromEpochDays))
            }.toMap(),
            byChain = points.entries.groupBy { it.key.substringBefore(':') }
                .mapValues { (_, entries) -> BasketStatistics.compute(entries.associate { it.key to it.value }, now, counts) },
        )
    }

    suspend fun priceStats(productKey: String): PriceStats = PriceStatistics.compute(
        mergedPoints(dao.history(productKey), dao.importedPrices(productKey), dao.historyImport(productKey)),
        clock.now(),
    )

    private fun mergedPoints(rows: List<PriceObservationEntity>, imported: List<ImportedPriceEntity>, entry: HistoryImportEntity?): List<PricePoint> =
        HistoryMerge.merge(
            archive = imported.map { ArchivePoint(LocalDate.fromEpochDays(it.epochDay), Cents(it.priceCents)) },
            coverageEnd = entry?.coverageEndEpochDay?.let(LocalDate::fromEpochDays),
            own = rows.toPricePoints(),
        )

    // --- imported history (Heisse Preise archive) ---

    /**
     * Basket products still to look up in the archive: never looked up, or looked up without a match more than
     * [RECHECK_UNMATCHED] ago (the archive may have gained the product or chain since).
     */
    suspend fun pendingHistoryTargets(): List<HistoryTarget> {
        val now = clock.now()
        val imports = dao.historyImports().associateBy { it.productKey }
        return basketSnapshot().filter { entry ->
            val done = imports[entry.item.productKey] ?: return@filter true
            done.matchKind == null && now - Instant.fromEpochMilliseconds(done.checkedAtEpochMs) > RECHECK_UNMATCHED
        }.map { entry ->
            HistoryTarget(
                productKey = entry.item.productKey,
                chain = entry.product.key.chain,
                chainProductId = entry.product.key.chainProductId,
                name = entry.product.name,
                brand = entry.product.brand,
                quantity = entry.product.quantity,
                gtin = entry.product.gtin,
                currentPrice = entry.latest?.priceCents?.let(::Cents),
                dealPrice = entry.currentOffer()?.multiBuy?.pricePerItem,
            )
        }
    }

    /** A download is worth it: products of chains the archive covers are waiting, and the last try is long enough ago. */
    suspend fun isHistoryImportDue(force: Boolean = false): Boolean {
        val waiting = pendingHistoryTargets().any { it.chain in HeissePreiseArchive.CHAINS_WITH_HISTORY }
        if (!waiting) return false
        if (force) return true
        val last = dao.setting(KEY_HISTORY_ATTEMPT)?.toLongOrNull()?.let(Instant::fromEpochMilliseconds) ?: return true
        val failed = dao.setting(KEY_HISTORY_ERROR) != null
        // a time in the future: the phone's clock was set back
        return last > clock.now() || clock.now() - last >= if (failed) RETRY_AFTER_ERROR else MIN_IMPORT_INTERVAL
    }

    suspend fun markHistoryAttempt(error: String?) {
        val now = clock.now().toEpochMilliseconds().toString()
        dao.putSetting(SettingEntity(KEY_HISTORY_ATTEMPT, now))
        if (error == null) {
            dao.putSetting(SettingEntity(KEY_HISTORY_SUCCESS, now))
            dao.deleteSetting(KEY_HISTORY_ERROR)
        } else {
            dao.putSetting(SettingEntity(KEY_HISTORY_ERROR, error.take(200)))
        }
    }

    /** Stores the matches and marks every looked-up product as done, matched or not. */
    suspend fun saveHistoryImport(checked: List<HistoryTarget>, matches: Map<String, ArchiveMatch>, coverage: Map<Chain, LocalDate>) {
        val now = clock.now().toEpochMilliseconds()
        checked.forEach { target ->
            val match = matches[target.productKey]
            val (history, until) = HistoryMerge.withoutRunningDeal(match?.history.orEmpty(), coverage[target.chain], target.currentPrice, target.dealPrice)
            dao.replaceImportedHistory(
                HistoryImportEntity(
                    productKey = target.productKey,
                    matchKind = match?.kind?.name,
                    archiveId = match?.archiveId,
                    archiveName = match?.archiveName,
                    coverageEndEpochDay = until?.toEpochDays(),
                    checkedAtEpochMs = now,
                ),
                history.map { ImportedPriceEntity(target.productKey, it.date.toEpochDays(), it.price.value) },
            )
        }
        if (coverage.isNotEmpty()) {
            dao.putSetting(SettingEntity(KEY_HISTORY_COVERAGE, coverage.entries.joinToString(";") { (chain, day) -> "${chain.name}=$day" }))
        }
    }

    fun observeHistoryImportStatus(): Flow<HistoryImportStatus> = combine(
        dao.observeSetting(KEY_HISTORY_ATTEMPT),
        dao.observeSetting(KEY_HISTORY_SUCCESS),
        dao.observeSetting(KEY_HISTORY_ERROR),
        dao.observeSetting(KEY_HISTORY_COVERAGE),
        combine(dao.observeBasket(), dao.observeHistoryImports()) { basket, imports -> basket to imports },
    ) { attempt, success, error, coverage, (basket, imports) ->
        val inBasket = basket.map { it.productKey }.toSet()
        val relevant = imports.filter { it.productKey in inBasket }
        HistoryImportStatus(
            lastAttempt = attempt?.toLongOrNull()?.let(Instant::fromEpochMilliseconds),
            lastSuccess = success?.toLongOrNull()?.let(Instant::fromEpochMilliseconds),
            lastError = error,
            coverage = coverage.orEmpty().split(';').mapNotNull { part ->
                val chain = Chain.entries.firstOrNull { it.name == part.substringBefore('=') } ?: return@mapNotNull null
                val day = runCatching { LocalDate.parse(part.substringAfter('=')) }.getOrNull() ?: return@mapNotNull null
                chain to day
            }.toMap(),
            basketItems = inBasket.size,
            waiting = basket.count { row -> HeissePreiseArchive.CHAINS_WITH_HISTORY.any { it.name == row.chain } && relevant.none { it.productKey == row.productKey } },
            withHistory = relevant.count { it.matchKind != null },
            checkedWithout = relevant.count { it.matchKind == null },
        )
    }

    suspend fun basketSnapshot(): List<BasketEntry> = dao.basketItems().mapNotNull { item ->
        val product = dao.product(item.productKey)?.toProduct() ?: return@mapNotNull null
        BasketEntry(item, product, dao.latestObservation(item.productKey))
    }

    suspend fun setMissCount(productKey: String, missCount: Int) = dao.setBasketMissCount(productKey, missCount)

    // --- sales of followed brands and stores ---

    suspend fun followLine(line: SaleLine) =
        dao.insertSaleLine(SaleLineEntity(line.key, line.chain.name, line.name, clock.now().toEpochMilliseconds()))

    suspend fun unfollowLine(line: SaleLine) = dao.unfollowSaleLine(line.key)

    /** Without the sales themselves. */
    suspend fun followedLines(): List<FollowedLine> = dao.saleLines().map { it.toFollowedLine(emptyList()) }

    fun observeFollowedLines(): Flow<List<FollowedLine>> = combine(dao.observeSaleLines(), dao.observeSaleOffers()) { lines, offers ->
        val byLine = offers.groupBy { it.lineKey }
        lines.map { it.toFollowedLine(byLine[it.lineKey].orEmpty()) }
    }

    /**
     * Stores what a check of [line] found and returns the sales that weren't there at the check before (none on the
     * first check, when everything would be new).
     */
    suspend fun storeSales(line: SaleLine, found: List<Offer>, products: Int, complete: Boolean): List<Offer> {
        val sales = withSinglePrices(found)
        val now = clock.now().toEpochMilliseconds()
        val checkedBefore = dao.saleLines().any { it.lineKey == line.key && it.firstCheckedAtEpochMs != null }
        // an announced offer counts as new again on the day it starts
        val before = dao.saleOffers(line.key).associateBy { it.productKey to it.available }
        fun known(offer: Offer) = before[offer.product.key.asString() to offer.available]
        val stored = dao.replaceSales(line.key, now, products, complete, sales.map { it.toSaleEntity(line, known(it)?.firstSeenAtEpochMs ?: now) })
        return if (stored && checkedBefore) sales.filter { it.available && known(it) == null } else emptyList()
    }

    suspend fun setSalesError(line: SaleLine, error: String) = dao.setSaleLineError(line.key, error)

    // --- normal prices of shops that show nothing but offers ---

    /** Keeps the normal prices that [offers] name, for the time when they are over. Other shops show their normal prices anyway. */
    suspend fun rememberNormalPrices(offers: List<Offer>) {
        val now = clock.now().toEpochMilliseconds()
        val today = PriceScope.NormalPrice(clock.now().toLocalDateTime(RefreshPolicy.ZONE).date)
        val named = offers.filter { it.product.key.chain in NORMAL_PRICE_CHAINS }.mapNotNull { offer ->
            // a normal price from an earlier day was remembered already, and keeps its date
            val price = if (offer.isNormalPrice) offer.price.takeIf { offer.scope == today } else offer.namedNormalPrice
            price?.let { offer.product.toNormalPrice(it, now) }
        }
        if (named.isNotEmpty()) dao.upsertNormalPrices(named)
    }

    /**
     * Every product once at the newest price known from another day, for products that [chain] doesn't show now: the
     * normal price it named last, or one from the user's photos. Newest first.
     */
    suspend fun rememberedPrices(chain: Chain): List<Offer> {
        val seen = HashSet<Any>()
        // a shop can give the same product another number in its next offer
        return allRememberedPrices(chain).filter { (product) ->
            seen.add(listOf(product.gtin?.let(ProductMatcher::normalizeGtin) ?: listOf(product.brand?.let(Words::normalize), product.name), product.quantity))
        }
    }

    /** What [product] costs while its shop doesn't show it, or null if that isn't known. */
    suspend fun rememberedPrice(product: Product): Offer? =
        allRememberedPrices(product.key.chain).firstOrNull { it.product.isSameItemAs(product) }?.copy(product = product.copy(webUrl = null))

    /**
     * The price is new because the shop or Körb now names another size: a kilo instead of 100 g. The prices so far would
     * make that look like a rise.
     */
    suspend fun isForAnotherAmount(offer: Offer): Boolean {
        val key = offer.product.key.asString()
        val size = offer.product.quantity ?: return false
        val price = dao.latestObservation(key)?.priceCents ?: return false
        return ProductMatcher.sameSize(dao.product(key)?.toProduct()?.quantity, size) != true && price != offer.price.value
    }

    /** Adds the single price known from another day to offers that only say what each costs from some number on. */
    suspend fun withSinglePrices(offers: List<Offer>): List<Offer> = offers.map { offer ->
        val known = if (offer.multiBuy?.singlePriceUnknown == true) rememberedPrice(offer.product) else null
        if (known != null && known.price > offer.price) offer.copy(price = known.price) else offer
    }

    private suspend fun allRememberedPrices(chain: Chain): List<Offer> {
        val oldest = clock.now() - FORGET_NORMAL_PRICES
        val seen = dao.seenPrices(chain.name).filter { it.epochDay >= oldest.toLocalDateTime(RefreshPolicy.ZONE).date.toEpochDays() }.mapNotNull { it.toOffer() }
        return (seen + knownNormalPrices(chain, oldest)).sortedByDescending { it.scope.rememberedFrom }
    }

    private suspend fun knownNormalPrices(chain: Chain, oldest: Instant): List<Offer> {
        if (chain !in NORMAL_PRICE_CHAINS) return emptyList()
        val own = dao.normalPrices(chain.name).filter { it.namedAtEpochMs >= oldest.toEpochMilliseconds() }.map { it.toOffer() }
        val before = pricesFromBefore.filter { offer ->
            val scope = offer.scope
            offer.product.key.chain == chain && scope is PriceScope.NormalPrice && scope.named >= oldest.toLocalDateTime(RefreshPolicy.ZONE).date &&
                own.none { it.product.isSameItemAs(offer.product) }
        }
        return own + before
    }

    /** When Körb last read everything that [chain] has on offer. */
    suspend fun offersReadAt(chain: Chain): Instant? = dao.setting(offersReadKey(chain))?.toLongOrNull()?.let(Instant::fromEpochMilliseconds)

    /** When it last tried to, successfully or not. */
    suspend fun offersTriedAt(chain: Chain): Instant? = dao.setting(offersTriedKey(chain))?.toLongOrNull()?.let(Instant::fromEpochMilliseconds)

    suspend fun setOffersTried(chain: Chain) = dao.putSetting(SettingEntity(offersTriedKey(chain), clock.now().toEpochMilliseconds().toString()))

    /** [offers]: everything that [chain] has on offer now. */
    suspend fun setOffersRead(chain: Chain, offers: List<Offer>) {
        if (chain !in NORMAL_PRICE_CHAINS) return
        rememberNormalPrices(offers)
        dao.deleteNormalPricesBefore((clock.now() - FORGET_NORMAL_PRICES).toEpochMilliseconds())
        dao.putSetting(SettingEntity(offersReadKey(chain), clock.now().toEpochMilliseconds().toString()))
    }

    // --- prices from photos of receipts and shelf labels ---

    /**
     * Keeps [price] and which product its printed name stands for. Returns the price that counts now: the one known before
     * if that is newer (an old receipt).
     */
    suspend fun rememberSeenPrice(price: SeenPrice): Offer {
        val now = clock.now().toEpochMilliseconds()
        val key = price.product.key
        val names = confirmedNames(key.chain).confirm(key.chain, price.printedName, price.articleNumber, key)
        dao.upsertProduct(price.product.toEntity(now))
        saveConfirmedNames(key.chain, names)
        dao.seenPrice(key.asString())?.takeIf { it.epochDay > price.day.toEpochDays() }?.toOffer()?.let { return it }
        dao.upsertSeenPrice(SeenPriceEntity(key.asString(), key.chain.name, price.price.value, price.day.toEpochDays(), price.onLabel, now))
        val offer = Offer(price.product, PriceScope.Seen(price.day, price.onLabel), price.price)
        val latest = dao.latestObservation(key.asString())
        val outdated = latest != null && (!latest.available || latest.priceScope().rememberedFrom?.let { it <= price.day } == true)
        if (outdated && dao.basketItem(key.asString()) != null) recordObservation(offer)
        return offer
    }

    /** The user says it was another product or a wrong price. */
    suspend fun forgetSeenPrice(productKey: ProductKey) {
        val key = productKey.asString()
        dao.deleteSeenPrice(key)
        saveConfirmedNames(productKey.chain, ConfirmedNames(confirmedNames(productKey.chain).entries.filter { it.product != productKey }))
        if (dao.basketItem(key) != null && dao.latestObservation(key)?.priceScope() is PriceScope.Seen) recordUnavailable(key)
    }

    /** All prices from photos, the one stored last first. */
    fun observeSeenPrices(): Flow<List<Offer>> = dao.observeSeenPrices().map { prices -> prices.mapNotNull { it.toOffer() } }

    suspend fun confirmedNames(chain: Chain): ConfirmedNames = ConfirmedNames(
        dao.confirmedNames(chain.name).map { ConfirmedName(chain, it.printedName, it.articleNumber, ProductKey.parse(it.productKey)) },
    )

    /** The products that [names] stand for. */
    suspend fun productsOf(names: ConfirmedNames): List<Product> = names.entries.map { it.product.asString() }.distinct().mapNotNull { dao.product(it)?.toProduct() }

    private suspend fun saveConfirmedNames(chain: Chain, names: ConfirmedNames) =
        dao.replaceConfirmedNames(chain.name, names.entries.map { ConfirmedNameEntity(chain.name, it.name, it.articleNumber, it.product.asString()) })

    private suspend fun SeenPriceEntity.toOffer(): Offer? = dao.product(productKey)?.toProduct()?.let {
        Offer(it.copy(webUrl = null), PriceScope.Seen(LocalDate.fromEpochDays(epochDay), onLabel), Cents(priceCents))
    }

    // --- observations ---

    /** Stores the product and, if anything changed since the newest observation, a new history row. */
    suspend fun recordObservation(offer: Offer) {
        val now = clock.now().toEpochMilliseconds()
        if (isForAnotherAmount(offer)) dao.forgetPrices(offer.product.key.asString())
        dao.upsertProduct(offer.product.toEntity(now))
        val key = offer.product.key.asString()
        val latest = dao.latestObservation(key)
        val candidate = PriceObservationEntity(
            productKey = key,
            scope = offer.scope.asString(),
            priceCents = offer.price.value,
            regularPriceCents = offer.regularPrice?.value,
            promoText = offer.promoText,
            available = offer.available,
            observedAtEpochMs = now,
            lastSeenAtEpochMs = now,
            validUntilEpochDay = offer.validUntil?.toEpochDays(),
        )
        if (latest != null && latest.sameValuesAs(candidate)) dao.touchObservation(latest.id, now) else dao.insertObservation(candidate)
    }

    /** Marks a product unavailable while keeping its last price (so "wieder verfügbar" can be detected). */
    suspend fun recordUnavailable(productKey: String) {
        val latest = dao.latestObservation(productKey) ?: return
        if (!latest.available) return
        val now = clock.now().toEpochMilliseconds()
        dao.insertObservation(latest.copy(id = 0, available = false, observedAtEpochMs = now, lastSeenAtEpochMs = now))
    }

    companion object {
        val DEFAULT_BUNDESLAND = Bundesland.WIEN
        private const val KEY_BUNDESLAND = "bundesland"
        private const val KEY_LAST_REFRESH = "last_successful_refresh"
        private const val KEY_REFRESH_PROBLEMS = "last_refresh_problems"
        private const val KEY_UPDATE_CHECK = "update_check"
        private const val KEY_UPDATE_NEXT = "update_next_check"
        private const val KEY_UPDATE_FOUND = "update_found"
        private const val KEY_UPDATE_LATER = "update_later"
        private const val OFF = "off"
        private const val KEY_HISTORY_ATTEMPT = "history_import_attempt"
        private const val KEY_HISTORY_SUCCESS = "history_import_success"
        private const val KEY_HISTORY_ERROR = "history_import_error"
        private const val KEY_HISTORY_COVERAGE = "history_import_coverage"

        /** At most one archive download (17.7 MB) per day. */
        val MIN_IMPORT_INTERVAL = 20.hours

        /** After a failed download or import. */
        val RETRY_AFTER_ERROR = 1.hours

        /** Products the archive didn't have are looked up again after this long, with the next download. */
        val RECHECK_UNMATCHED = 30.days

        /** Shops whose normal prices Körb only learns from their offers. */
        val NORMAL_PRICE_CHAINS = Chain.entries.filterTo(LinkedHashSet()) { it.listsOnlyOffers }

        /** A normal price that wasn't named again for this long may be wrong by now, and so may one from a photo. */
        val FORGET_NORMAL_PRICES = 180.days
        private fun offersReadKey(chain: Chain) = "offers_read_${chain.name}"
        private fun offersTriedKey(chain: Chain) = "offers_tried_${chain.name}"
        private fun storeKey(chain: Chain) = "store_id_${chain.name}"
        private fun String.toBundesland(): Bundesland? = runCatching { Bundesland.valueOf(this) }.getOrNull()
    }
}

private fun PriceObservationEntity.sameValuesAs(other: PriceObservationEntity) =
    scope == other.scope && priceCents == other.priceCents && regularPriceCents == other.regularPriceCents &&
        promoText == other.promoText && available == other.available && validUntilEpochDay == other.validUntilEpochDay

fun PriceObservationEntity.toSnapshot() = PriceSnapshot(
    price = Cents(priceCents),
    regularPrice = regularPriceCents?.let(::Cents),
    promoText = promoText,
    available = available,
)

fun Offer.toSnapshot() = PriceSnapshot(price, regularPrice, promoText, available)

fun PriceObservationEntity.priceScope(): PriceScope = PriceScope.parse(scope)

private fun Product.toEntity(now: Long) = ProductEntity(
    productKey = key.asString(),
    chain = key.chain.name,
    chainProductId = key.chainProductId,
    name = name,
    brand = brand,
    quantityAmount = quantity?.amount,
    quantityUnit = quantity?.unit?.name,
    gtin = gtin,
    imageUrl = imageUrl,
    webUrl = webUrl,
    updatedAtEpochMs = now,
)

fun ProductEntity.toProduct() = Product(
    key = ProductKey(Chain.valueOf(chain), chainProductId),
    name = name,
    brand = brand,
    quantity = quantityOf(quantityAmount, quantityUnit),
    gtin = gtin,
    imageUrl = imageUrl,
    webUrl = webUrl,
)

private fun quantityOf(amount: Double?, unit: String?): Quantity? {
    val baseUnit = BaseUnit.entries.firstOrNull { it.name == unit } ?: return null
    return amount?.let { Quantity(it, baseUnit).tidy() } // older versions stored 600.0000000000001
}

/** The same thing in the same shop, also when the shop has given it another number since. Lidl uses one number for bottles of 1,5 l and 2 l. */
fun Product.isSameItemAs(other: Product): Boolean = key.chain == other.key.chain && when {
    key == other.key && key.chain != Chain.LIDL -> true
    ProductMatcher.sameSize(quantity, other.quantity) == false -> false
    key == other.key -> true
    gtin != null && other.gtin != null -> ProductMatcher.normalizeGtin(gtin) == ProductMatcher.normalizeGtin(other.gtin)
    else -> name == other.name && quantity == other.quantity && brand?.let(Words::normalize) == other.brand?.let(Words::normalize)
}

private fun Product.toNormalPrice(price: Cents, namedAt: Long) = NormalPriceEntity(
    productKey = key.asString(),
    chain = key.chain.name,
    chainProductId = key.chainProductId,
    name = name,
    brand = brand,
    quantityAmount = quantity?.amount,
    quantityUnit = quantity?.unit?.name,
    gtin = gtin,
    imageUrl = imageUrl,
    priceCents = price.value,
    namedAtEpochMs = namedAt,
)

/** Without the shop's page, which is gone when the offer is over. Older versions stored PENNY's names without the brand. */
private fun NormalPriceEntity.toOffer() = Offer(
    Product(ProductKey(Chain.valueOf(chain), chainProductId), if (chain == Chain.PENNY.name) ReweProducts.withBrand(name, brand) else name, brand, quantityOf(quantityAmount, quantityUnit), gtin, imageUrl),
    PriceScope.NormalPrice(Instant.fromEpochMilliseconds(namedAtEpochMs).toLocalDateTime(RefreshPolicy.ZONE).date),
    Cents(priceCents),
)

private fun Offer.toSaleEntity(line: SaleLine, firstSeenAt: Long) = SaleOfferEntity(
    lineKey = line.key,
    productKey = product.key.asString(),
    chain = product.key.chain.name,
    chainProductId = product.key.chainProductId,
    name = product.name,
    brand = product.brand,
    quantityAmount = product.quantity?.amount,
    quantityUnit = product.quantity?.unit?.name,
    gtin = product.gtin,
    imageUrl = product.imageUrl,
    webUrl = product.webUrl,
    scope = scope.asString(),
    priceCents = price.value,
    regularPriceCents = regularPrice?.value,
    promoText = promoText,
    available = available,
    firstSeenAtEpochMs = firstSeenAt,
)

private fun SaleOfferEntity.toSaleOffer() = SaleOffer(
    Offer(
        Product(ProductKey(Chain.valueOf(chain), chainProductId), name, brand, quantityOf(quantityAmount, quantityUnit), gtin, imageUrl, webUrl),
        PriceScope.parse(scope), Cents(priceCents), regularPriceCents?.let(::Cents), promoText, available,
    ),
    Instant.fromEpochMilliseconds(firstSeenAtEpochMs),
)

private fun SaleLineEntity.toFollowedLine(offers: List<SaleOfferEntity>) = FollowedLine(
    line = SaleLine.stored(lineKey, Chain.valueOf(chain), name),
    firstCheckedAt = firstCheckedAtEpochMs?.let(Instant::fromEpochMilliseconds),
    lastCheckedAt = lastCheckedAtEpochMs?.let(Instant::fromEpochMilliseconds),
    products = products,
    complete = complete,
    error = lastError,
    sales = offers.map { it.toSaleOffer() },
)
