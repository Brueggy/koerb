package at.koerb.data

import at.koerb.alerts.AlertMode
import at.koerb.alerts.PriceSnapshot
import at.koerb.alerts.WatchedItem
import at.koerb.history.BasketStatistics
import at.koerb.history.BasketStats
import at.koerb.history.PricePoint
import at.koerb.history.PriceStatistics
import at.koerb.history.PriceStats
import at.koerb.model.BaseUnit
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.model.RegionContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.time.Clock
import kotlin.time.Instant

data class BasketHistory(
    /** By product key. */
    val items: Map<String, PriceStats>,
    val basket: BasketStats,
) {
    companion object {
        val EMPTY = BasketHistory(emptyMap(), BasketStats.EMPTY)
    }
}

/**
 * One product's observations (ordered by id) as price points. Only rows with the newest row's price scope
 * count: after switching from the online price to a store, the old online prices aren't comparable.
 */
fun List<PriceObservationEntity>.toPricePoints(): List<PricePoint> {
    val scope = maxByOrNull { it.id }?.scope ?: return emptyList()
    return filter { it.scope == scope }
        .sortedBy { it.id }
        .map { PricePoint(Instant.fromEpochMilliseconds(it.observedAtEpochMs), Cents(it.priceCents), it.available) }
}

/** A basket item with everything the refresher needs. */
data class BasketEntry(
    val item: BasketItemEntity,
    val product: Product,
    val latest: PriceObservationEntity?,
) {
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
) {
    // --- settings ---

    suspend fun bundesland(): Bundesland? = dao.setting(KEY_BUNDESLAND)?.toBundesland()

    fun observeBundesland(): Flow<Bundesland?> = dao.observeSetting(KEY_BUNDESLAND).map { it?.toBundesland() }

    suspend fun setBundesland(bundesland: Bundesland) = dao.putSetting(SettingEntity(KEY_BUNDESLAND, bundesland.name))

    suspend fun storeId(chain: Chain): String? = dao.setting(storeKey(chain))

    suspend fun setStoreId(chain: Chain, storeId: String?) {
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

    // --- basket ---

    suspend fun addToBasket(offer: Offer, mode: AlertMode = AlertMode.ANY_CHANGE, targetPrice: Cents? = null) {
        recordObservation(offer)
        val key = offer.product.key.asString()
        val existing = dao.basketItem(key)
        dao.upsertBasketItem(
            BasketItemEntity(
                productKey = key,
                addedAtEpochMs = existing?.addedAtEpochMs ?: clock.now().toEpochMilliseconds(),
                alertMode = mode.name,
                targetPriceCents = targetPrice?.value,
                missCount = 0,
            ),
        )
    }

    suspend fun removeFromBasket(productKey: String) = dao.deleteBasketItem(productKey)

    fun observeBasket(): Flow<List<BasketRow>> = dao.observeBasket()

    fun observeHistory(productKey: String): Flow<List<PriceObservationEntity>> = dao.observeHistory(productKey)

    /** Week / month / year comparison and lowest prices, per basket item and for the whole basket. */
    fun observeBasketHistory(): Flow<BasketHistory> = dao.observeBasketHistory().map { rows ->
        val now = clock.now()
        val points = rows.groupBy { it.productKey }.mapValues { (_, itemRows) -> itemRows.toPricePoints() }
        BasketHistory(
            items = points.mapValues { (_, itemPoints) -> PriceStatistics.compute(itemPoints, now) },
            basket = BasketStatistics.compute(points, now),
        )
    }

    suspend fun priceStats(productKey: String): PriceStats =
        PriceStatistics.compute(dao.history(productKey).toPricePoints(), clock.now())

    suspend fun basketSnapshot(): List<BasketEntry> = dao.basketItems().mapNotNull { item ->
        val product = dao.product(item.productKey)?.toProduct() ?: return@mapNotNull null
        BasketEntry(item, product, dao.latestObservation(item.productKey))
    }

    suspend fun setMissCount(productKey: String, missCount: Int) {
        val item = dao.basketItem(productKey) ?: return
        if (item.missCount != missCount) dao.upsertBasketItem(item.copy(missCount = missCount))
    }

    // --- observations ---

    /** Stores the product and, if anything changed since the newest observation, a new history row. */
    suspend fun recordObservation(offer: Offer) {
        val now = clock.now().toEpochMilliseconds()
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
        private fun storeKey(chain: Chain) = "store_id_${chain.name}"
        private fun String.toBundesland(): Bundesland? = runCatching { Bundesland.valueOf(this) }.getOrNull()
    }
}

private fun PriceObservationEntity.sameValuesAs(other: PriceObservationEntity) =
    scope == other.scope && priceCents == other.priceCents && regularPriceCents == other.regularPriceCents &&
        promoText == other.promoText && available == other.available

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
    quantity = run {
        val amount = quantityAmount ?: return@run null
        val unit = quantityUnit?.let { u -> BaseUnit.entries.firstOrNull { it.name == u } } ?: return@run null
        Quantity(amount, unit)
    },
    gtin = gtin,
    imageUrl = imageUrl,
    webUrl = webUrl,
)
