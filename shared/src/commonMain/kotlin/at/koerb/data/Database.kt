package at.koerb.data

import androidx.room.AutoMigration
import androidx.room.ColumnInfo
import androidx.room.ConstructedBy
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow

const val DATABASE_NAME = "koerb.db"

@Entity(tableName = "products")
data class ProductEntity(
    @PrimaryKey val productKey: String,
    val chain: String,
    val chainProductId: String,
    val name: String,
    val brand: String?,
    val quantityAmount: Double?,
    /** [at.koerb.model.BaseUnit] name. */
    val quantityUnit: String?,
    val gtin: String?,
    val imageUrl: String?,
    val webUrl: String?,
    val updatedAtEpochMs: Long,
)

/** Append-only price history: a row is added only when something changed, otherwise [lastSeenAtEpochMs] moves. */
@Entity(tableName = "price_observations", indices = [Index("productKey")])
data class PriceObservationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val productKey: String,
    /** [at.koerb.model.PriceScope.asString]. */
    val scope: String,
    val priceCents: Long,
    val regularPriceCents: Long?,
    val promoText: String?,
    val available: Boolean,
    val observedAtEpochMs: Long,
    val lastSeenAtEpochMs: Long,
    /** The last day of the offer (epoch day), where the shop says so. */
    val validUntilEpochDay: Long? = null,
)

@Entity(tableName = "basket_items")
data class BasketItemEntity(
    @PrimaryKey val productKey: String,
    val addedAtEpochMs: Long,
    /** [at.koerb.alerts.AlertMode] name. */
    val alertMode: String,
    val targetPriceCents: Long?,
    /** Refreshes in a row in which the shop didn't return the product. */
    val missCount: Int,
    /** How many of it the user wants to buy (1–99). */
    @ColumnInfo(defaultValue = "1") val count: Int = 1,
)

/** Older prices from the Heisse Preise archive; one row per price change (date = day the archive saw it). */
@Entity(tableName = "imported_prices", primaryKeys = ["productKey", "epochDay"])
data class ImportedPriceEntity(
    val productKey: String,
    val epochDay: Long,
    val priceCents: Long,
)

/** One row per basket product the archive was searched for, matched or not (so it isn't downloaded again for it). */
@Entity(tableName = "history_imports")
data class HistoryImportEntity(
    @PrimaryKey val productKey: String,
    /** MatchKind name, or null if the archive had nothing. */
    val matchKind: String?,
    val archiveId: String?,
    val archiveName: String?,
    /** Last day the archive still tracked the chain (epoch day), at import time. */
    val coverageEndEpochDay: Long?,
    val checkedAtEpochMs: Long,
)

/** A brand or a whole store whose sales the user follows, with the state of its last check. */
@Entity(tableName = "sale_lines")
data class SaleLineEntity(
    /** [at.koerb.sales.SaleLine.key]. */
    @PrimaryKey val lineKey: String,
    val chain: String,
    val name: String,
    val followedAtEpochMs: Long,
    val firstCheckedAtEpochMs: Long? = null,
    val lastCheckedAtEpochMs: Long? = null,
    val products: Int = 0,
    val complete: Boolean = true,
    val lastError: String? = null,
)

/** What the last check of a followed brand or store found on sale. */
@Entity(tableName = "sale_offers", primaryKeys = ["lineKey", "productKey"])
data class SaleOfferEntity(
    val lineKey: String,
    val productKey: String,
    val chain: String,
    val chainProductId: String,
    val name: String,
    val brand: String?,
    val quantityAmount: Double?,
    val quantityUnit: String?,
    val gtin: String?,
    val imageUrl: String?,
    val webUrl: String?,
    val scope: String,
    val priceCents: Long,
    val regularPriceCents: Long?,
    val promoText: String?,
    val available: Boolean,
    val firstSeenAtEpochMs: Long,
)

/** What a product costs when it isn't on offer, as named in its last offer, for shops that show nothing but offers. */
@Entity(tableName = "normal_prices")
data class NormalPriceEntity(
    @PrimaryKey val productKey: String,
    val chain: String,
    val chainProductId: String,
    val name: String,
    val brand: String?,
    val quantityAmount: Double?,
    val quantityUnit: String?,
    val gtin: String?,
    val imageUrl: String?,
    val priceCents: Long,
    /** When the shop last named it. */
    val namedAtEpochMs: Long,
)

/**
 * What a product costs according to the user's photo of a receipt or a shelf label, newest only. The product itself is in
 * [ProductEntity], also when the shop doesn't list it.
 */
@Entity(tableName = "seen_prices")
data class SeenPriceEntity(
    @PrimaryKey val productKey: String,
    val chain: String,
    val priceCents: Long,
    /** The receipt's date, or when the label was photographed. */
    val epochDay: Long,
    val onLabel: Boolean,
    val storedAtEpochMs: Long,
)

/** Which product a shop means by a name on its receipts or labels, as the user said, see [at.koerb.receipt.ConfirmedNames]. */
@Entity(tableName = "confirmed_names", primaryKeys = ["chain", "printedName", "productKey"])
data class ConfirmedNameEntity(
    val chain: String,
    val printedName: String,
    val articleNumber: String?,
    val productKey: String,
)

@Entity(tableName = "settings")
data class SettingEntity(
    @PrimaryKey val name: String,
    val value: String,
)

/** Basket item joined with its product and newest observation, for the UI. */
data class BasketRow(
    val productKey: String,
    val name: String,
    val chain: String,
    val quantityAmount: Double?,
    val quantityUnit: String?,
    val alertMode: String,
    val targetPriceCents: Long?,
    val priceCents: Long?,
    val regularPriceCents: Long?,
    val promoText: String?,
    val available: Boolean?,
    val scope: String?,
    val lastSeenAtEpochMs: Long?,
    val count: Int = 1,
    val imageUrl: String? = null,
    val webUrl: String? = null,
)

@Dao
interface KoerbDao {
    @Upsert
    suspend fun upsertProduct(product: ProductEntity)

    @Query("SELECT * FROM products WHERE productKey = :productKey")
    suspend fun product(productKey: String): ProductEntity?

    @Query("SELECT * FROM price_observations WHERE productKey = :productKey ORDER BY id DESC LIMIT 1")
    suspend fun latestObservation(productKey: String): PriceObservationEntity?

    @Insert
    suspend fun insertObservation(observation: PriceObservationEntity): Long

    @Query("UPDATE price_observations SET lastSeenAtEpochMs = :lastSeenAtEpochMs WHERE id = :id")
    suspend fun touchObservation(id: Long, lastSeenAtEpochMs: Long)

    @Query("SELECT * FROM price_observations WHERE productKey = :productKey ORDER BY id ASC")
    fun observeHistory(productKey: String): Flow<List<PriceObservationEntity>>

    @Query("SELECT * FROM price_observations WHERE productKey = :productKey ORDER BY id ASC")
    suspend fun history(productKey: String): List<PriceObservationEntity>

    /** Full price history of every basket item (tiny: one row per change). */
    @Query(
        """
        SELECT o.* FROM price_observations o
        JOIN basket_items b ON b.productKey = o.productKey
        ORDER BY o.id ASC
        """,
    )
    fun observeBasketHistory(): Flow<List<PriceObservationEntity>>

    @Upsert
    suspend fun upsertBasketItem(item: BasketItemEntity)

    @Query("SELECT * FROM basket_items WHERE productKey = :productKey")
    suspend fun basketItem(productKey: String): BasketItemEntity?

    @Query("DELETE FROM basket_items WHERE productKey = :productKey")
    suspend fun deleteBasketItem(productKey: String)

    // Single-column updates, so a running price check and the user's changes don't overwrite each other,
    // and nothing brings back an item that was removed in the meantime.

    @Query("UPDATE basket_items SET count = MIN(99, MAX(1, count + :delta)) WHERE productKey = :productKey")
    suspend fun changeBasketCount(productKey: String, delta: Int)

    @Query("UPDATE basket_items SET alertMode = :alertMode, targetPriceCents = :targetPriceCents WHERE productKey = :productKey")
    suspend fun setBasketAlert(productKey: String, alertMode: String, targetPriceCents: Long?)

    @Query("UPDATE basket_items SET missCount = :missCount WHERE productKey = :productKey")
    suspend fun setBasketMissCount(productKey: String, missCount: Int)

    @Query("SELECT * FROM basket_items ORDER BY addedAtEpochMs DESC")
    suspend fun basketItems(): List<BasketItemEntity>

    @Query(
        """
        SELECT b.productKey AS productKey, p.name AS name, p.chain AS chain,
               p.quantityAmount AS quantityAmount, p.quantityUnit AS quantityUnit,
               b.alertMode AS alertMode, b.targetPriceCents AS targetPriceCents,
               o.priceCents AS priceCents, o.regularPriceCents AS regularPriceCents, o.promoText AS promoText,
               o.available AS available, o.scope AS scope, o.lastSeenAtEpochMs AS lastSeenAtEpochMs,
               b.count AS count, p.imageUrl AS imageUrl, p.webUrl AS webUrl
        FROM basket_items b
        JOIN products p ON p.productKey = b.productKey
        LEFT JOIN price_observations o
               ON o.id = (SELECT MAX(id) FROM price_observations WHERE productKey = b.productKey)
        ORDER BY b.addedAtEpochMs DESC
        """,
    )
    fun observeBasket(): Flow<List<BasketRow>>

    @Query(
        """
        SELECT i.* FROM imported_prices i
        JOIN basket_items b ON b.productKey = i.productKey
        ORDER BY i.productKey, i.epochDay
        """,
    )
    fun observeImportedBasketPrices(): Flow<List<ImportedPriceEntity>>

    @Query("SELECT * FROM imported_prices WHERE productKey = :productKey ORDER BY epochDay")
    suspend fun importedPrices(productKey: String): List<ImportedPriceEntity>

    @Query("SELECT * FROM history_imports")
    fun observeHistoryImports(): Flow<List<HistoryImportEntity>>

    @Query("SELECT * FROM history_imports WHERE productKey = :productKey")
    suspend fun historyImport(productKey: String): HistoryImportEntity?

    @Query("SELECT * FROM history_imports")
    suspend fun historyImports(): List<HistoryImportEntity>

    @Query("DELETE FROM imported_prices WHERE productKey = :productKey")
    suspend fun deleteImportedPrices(productKey: String)

    @Query("DELETE FROM history_imports WHERE productKey = :productKey")
    suspend fun deleteHistoryImport(productKey: String)

    @Query("DELETE FROM price_observations WHERE productKey = :productKey")
    suspend fun deleteObservations(productKey: String)

    @Transaction
    suspend fun forgetPrices(productKey: String) {
        deleteObservations(productKey)
        deleteImportedPrices(productKey)
        deleteHistoryImport(productKey)
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertImportedPrices(prices: List<ImportedPriceEntity>)

    @Upsert
    suspend fun upsertHistoryImport(entry: HistoryImportEntity)

    /** Replaces a product's imported history in one transaction. */
    @Transaction
    suspend fun replaceImportedHistory(entry: HistoryImportEntity, prices: List<ImportedPriceEntity>) {
        deleteImportedPrices(entry.productKey)
        if (prices.isNotEmpty()) insertImportedPrices(prices)
        upsertHistoryImport(entry)
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSaleLine(line: SaleLineEntity)

    @Query("SELECT * FROM sale_lines ORDER BY followedAtEpochMs, lineKey")
    suspend fun saleLines(): List<SaleLineEntity>

    @Query("SELECT * FROM sale_lines ORDER BY followedAtEpochMs, lineKey")
    fun observeSaleLines(): Flow<List<SaleLineEntity>>

    @Query("SELECT * FROM sale_offers WHERE lineKey = :lineKey")
    suspend fun saleOffers(lineKey: String): List<SaleOfferEntity>

    @Query("SELECT * FROM sale_offers")
    fun observeSaleOffers(): Flow<List<SaleOfferEntity>>

    @Query("DELETE FROM sale_lines WHERE lineKey = :lineKey")
    suspend fun deleteSaleLine(lineKey: String)

    @Query("DELETE FROM sale_offers WHERE lineKey = :lineKey")
    suspend fun deleteSaleOffers(lineKey: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSaleOffers(offers: List<SaleOfferEntity>)

    /** Returns 0 if the brand isn't followed any more. */
    @Query(
        """
        UPDATE sale_lines SET firstCheckedAtEpochMs = COALESCE(firstCheckedAtEpochMs, :at), lastCheckedAtEpochMs = :at,
               products = :products, complete = :complete, lastError = NULL
        WHERE lineKey = :lineKey
        """,
    )
    suspend fun setSaleLineChecked(lineKey: String, at: Long, products: Int, complete: Boolean): Int

    @Query("UPDATE sale_lines SET lastError = :error WHERE lineKey = :lineKey")
    suspend fun setSaleLineError(lineKey: String, error: String?)

    @Query("UPDATE sale_lines SET firstCheckedAtEpochMs = NULL, lastCheckedAtEpochMs = NULL, products = 0, complete = 1, lastError = NULL WHERE chain = :chain")
    suspend fun forgetSaleChecks(chain: String)

    @Query("DELETE FROM sale_offers WHERE chain = :chain")
    suspend fun deleteSaleOffersOf(chain: String)

    /** Stores a check in one transaction; false if the brand was unfollowed while it ran. */
    @Transaction
    suspend fun replaceSales(lineKey: String, at: Long, products: Int, complete: Boolean, offers: List<SaleOfferEntity>): Boolean {
        if (setSaleLineChecked(lineKey, at, products, complete) == 0) return false
        deleteSaleOffers(lineKey)
        if (offers.isNotEmpty()) insertSaleOffers(offers)
        return true
    }

    @Transaction
    suspend fun unfollowSaleLine(lineKey: String) {
        deleteSaleLine(lineKey)
        deleteSaleOffers(lineKey)
    }

    /** Prices from another store don't count any more: the chain's brands start over. */
    @Transaction
    suspend fun forgetSales(chain: String) {
        forgetSaleChecks(chain)
        deleteSaleOffersOf(chain)
    }

    @Upsert
    suspend fun upsertNormalPrices(prices: List<NormalPriceEntity>)

    /** Newest first. */
    @Query("SELECT * FROM normal_prices WHERE chain = :chain ORDER BY namedAtEpochMs DESC, productKey")
    suspend fun normalPrices(chain: String): List<NormalPriceEntity>

    @Query("DELETE FROM normal_prices WHERE namedAtEpochMs < :before")
    suspend fun deleteNormalPricesBefore(before: Long)

    @Upsert
    suspend fun upsertSeenPrice(price: SeenPriceEntity)

    @Query("SELECT * FROM seen_prices WHERE productKey = :productKey")
    suspend fun seenPrice(productKey: String): SeenPriceEntity?

    @Query("SELECT * FROM seen_prices WHERE chain = :chain ORDER BY epochDay DESC, storedAtEpochMs DESC, productKey")
    suspend fun seenPrices(chain: String): List<SeenPriceEntity>

    @Query("SELECT * FROM seen_prices ORDER BY storedAtEpochMs DESC, productKey")
    fun observeSeenPrices(): Flow<List<SeenPriceEntity>>

    @Query("DELETE FROM seen_prices WHERE productKey = :productKey")
    suspend fun deleteSeenPrice(productKey: String)

    @Query("SELECT * FROM confirmed_names WHERE chain = :chain ORDER BY printedName, productKey")
    suspend fun confirmedNames(chain: String): List<ConfirmedNameEntity>

    @Query("DELETE FROM confirmed_names WHERE chain = :chain")
    suspend fun deleteConfirmedNames(chain: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertConfirmedNames(names: List<ConfirmedNameEntity>)

    @Transaction
    suspend fun replaceConfirmedNames(chain: String, names: List<ConfirmedNameEntity>) {
        deleteConfirmedNames(chain)
        if (names.isNotEmpty()) insertConfirmedNames(names)
    }

    @Query("SELECT value FROM settings WHERE name = :name")
    suspend fun setting(name: String): String?

    @Query("SELECT value FROM settings WHERE name = :name")
    fun observeSetting(name: String): Flow<String?>

    @Upsert
    suspend fun putSetting(setting: SettingEntity)

    @Query("DELETE FROM settings WHERE name = :name")
    suspend fun deleteSetting(name: String)
}

@Database(
    entities = [
        ProductEntity::class, PriceObservationEntity::class, BasketItemEntity::class, SettingEntity::class,
        ImportedPriceEntity::class, HistoryImportEntity::class, SaleLineEntity::class, SaleOfferEntity::class,
        NormalPriceEntity::class, SeenPriceEntity::class, ConfirmedNameEntity::class,
    ],
    version = 6,
    autoMigrations = [
        AutoMigration(from = 1, to = 2), // imported_prices, history_imports
        AutoMigration(from = 2, to = 3), // basket_items.count
        AutoMigration(from = 3, to = 4), // sale_lines, sale_offers
        AutoMigration(from = 4, to = 5), // normal_prices
        AutoMigration(from = 5, to = 6), // seen_prices, confirmed_names, price_observations.validUntilEpochDay
    ],
)
@ConstructedBy(KoerbDatabaseConstructor::class)
abstract class KoerbDatabase : RoomDatabase() {
    abstract fun dao(): KoerbDao
}

// Room's KSP processor generates the actual implementations per platform.
@Suppress("KotlinNoActualForExpect", "NO_ACTUAL_FOR_EXPECT")
expect object KoerbDatabaseConstructor : RoomDatabaseConstructor<KoerbDatabase> {
    override fun initialize(): KoerbDatabase
}

fun buildKoerbDatabase(builder: RoomDatabase.Builder<KoerbDatabase>): KoerbDatabase =
    builder
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
