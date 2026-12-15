package at.koerb.data

import androidx.room.ConstructedBy
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor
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

    @Query("SELECT * FROM basket_items ORDER BY addedAtEpochMs DESC")
    suspend fun basketItems(): List<BasketItemEntity>

    @Query(
        """
        SELECT b.productKey AS productKey, p.name AS name, p.chain AS chain,
               p.quantityAmount AS quantityAmount, p.quantityUnit AS quantityUnit,
               b.alertMode AS alertMode, b.targetPriceCents AS targetPriceCents,
               o.priceCents AS priceCents, o.regularPriceCents AS regularPriceCents, o.promoText AS promoText,
               o.available AS available, o.scope AS scope, o.lastSeenAtEpochMs AS lastSeenAtEpochMs
        FROM basket_items b
        JOIN products p ON p.productKey = b.productKey
        LEFT JOIN price_observations o
               ON o.id = (SELECT MAX(id) FROM price_observations WHERE productKey = b.productKey)
        ORDER BY b.addedAtEpochMs DESC
        """,
    )
    fun observeBasket(): Flow<List<BasketRow>>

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
    entities = [ProductEntity::class, PriceObservationEntity::class, BasketItemEntity::class, SettingEntity::class],
    version = 1,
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
