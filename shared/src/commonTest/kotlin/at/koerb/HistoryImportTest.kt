package at.koerb

import at.koerb.data.BasketItemEntity
import at.koerb.data.BasketRow
import at.koerb.data.ConfirmedNameEntity
import at.koerb.data.SeenPriceEntity
import at.koerb.data.HistoryImportEntity
import at.koerb.data.ImportedPriceEntity
import at.koerb.data.KoerbDao
import at.koerb.data.KoerbRepository
import at.koerb.data.NormalPriceEntity
import at.koerb.data.PriceObservationEntity
import at.koerb.data.ProductEntity
import at.koerb.data.SaleLineEntity
import at.koerb.data.SaleOfferEntity
import at.koerb.data.SettingEntity
import at.koerb.history.ArchiveItem
import at.koerb.history.ArchiveMatcher
import at.koerb.history.ArchivePoint
import at.koerb.history.BasketStatistics
import at.koerb.history.HeissePreiseArchive
import at.koerb.history.HistoryImporter
import at.koerb.history.HistoryMerge
import at.koerb.history.HistoryTarget
import at.koerb.history.MatchKind
import at.koerb.history.Period
import at.koerb.history.PricePoint
import at.koerb.history.PriceStatistics
import at.koerb.model.BaseUnit
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Quantity
import at.koerb.refresh.RefreshPolicy
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.atStartOfDayIn
import okio.Buffer
import okio.GzipSink
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

private val NOW = Instant.parse("2026-12-15T06:15:00Z")
private val ZONE = RefreshPolicy.ZONE
private fun day(text: String) = LocalDate.parse(text)
private fun at(text: String) = day(text).atStartOfDayIn(ZONE)

/**
 * Captured from the real archive (latest-canonical.json of 14.12.2026), histories cut to 5 points,
 * descriptions dropped; plus a foreign shop (dmDe, skipped) and two broken entries that must not stop the import.
 */
private val ARCHIVE_JSON = """
[
 {"store":"billa","id":"00-10722","name":"Bresso Knoblauch","price":2.59,"priceHistory":[{"date":"2026-09-24","price":2.59},{"date":"2026-09-10","price":1.79},{"date":"2026-07-16","price":2.59},{"date":"2026-07-01","price":1.99},{"date":"2026-05-21","price":2.69}],"isWeighted":false,"unit":"g","quantity":150,"bio":false},
 {"store":"dm","id":"4260560833647","name":"#be routine Activate Hyaluron Augenpads (1 Paar), 2 St","price":2.45,"priceHistory":[{"date":"2023-08-17","price":2.45},{"date":"2023-06-06","price":3.95}],"unit":"stk","quantity":2,"unavailable":true},
 {"store":"dmDe","id":"4260560837447","name":"#be routine Badebombe Deine Auszeit, 300 g","price":4.95,"priceHistory":[{"date":"2024-04-06","price":4.95}],"unit":"g","quantity":300,"unavailable":true},
 {"store":"hofer","id":547270,"name":" HOFER MARKTPLATZ Knoblauch 400g","price":2.29,"priceHistory":[{"date":"2025-09-30","price":2.29},{"date":"2025-08-25","price":1.99},{"date":"2025-01-22","price":2.49},{"date":"2024-12-18","price":2.29},{"date":"2024-10-31","price":2.49}],"isWeighted":false,"unit":"g","quantity":400,"unavailable":true},
 {"store":"mpreis","id":"503302","name":"\"Jazz\" Premium Äpfel","isWeighted":true,"price":2.871,"priceHistory":[{"date":"2024-02-11","price":3.19},{"date":"2023-09-13","price":2.99},{"date":"2023-08-28","price":1.99},{"date":"2023-05-26","price":2.99}],"unit":"g","quantity":900,"bio":false,"unavailable":true},
 {"store":"spar","id":"2020003820694","name":"135 East Hyogo Dry Gin","price":36.9,"priceHistory":[{"date":"2026-08-06","price":36.9},{"date":"2026-07-07","price":29.9},{"date":"2025-07-17","price":36.9},{"date":"2025-07-01","price":29.9},{"date":"2024-07-11","price":36.9}],"unit":"ml","quantity":700,"isWeighted":false,"bio":false,"unavailable":true},
 {"store":"billa","id":null,"name":"kaputt","priceHistory":"nein"},
 42
]
""".trimIndent()

/** A .tar.gz like the GitHub release: a pax header entry first, then the JSON file. */
private fun archiveTarGz(json: String = ARCHIVE_JSON): Buffer {
    fun header(name: String, size: Int, type: Char): ByteArray {
        val h = ByteArray(512)
        fun put(offset: Int, text: String) = text.encodeToByteArray().copyInto(h, offset)
        put(0, name)
        put(100, "0000644")
        put(124, size.toString(8).padStart(11, '0'))
        put(148, "        ")
        h[156] = type.code.toByte()
        put(257, "ustar")
        return h
    }
    fun padding(size: Int) = ByteArray((512 - size % 512) % 512)
    val pax = "30 mtime=1765720560.000000000\n".encodeToByteArray()
    val body = json.encodeToByteArray()
    val tar = Buffer()
        .write(header("./PaxHeaders/latest-canonical.json", pax.size, 'x')).write(pax).write(padding(pax.size))
        .write(header("latest-canonical.json", body.size, '0')).write(body).write(padding(body.size))
        .write(ByteArray(1024))
    val gz = Buffer()
    GzipSink(gz).buffer().use { it.writeAll(tar) }
    return gz
}

class HeissePreiseArchiveTest {

    @Test fun streamsTheTarGzAndSkipsForeignAndBrokenEntries() {
        val seen = mutableListOf<ArchiveItem>()
        val result = HeissePreiseArchive.readTarGz(archiveTarGz(), accept = { _, _, _ -> true }, onItem = { seen += it })

        assertEquals(8, result.itemsRead)
        assertEquals(listOf("00-10722", "4260560833647", "547270", "503302", "2020003820694"), seen.map { it.id })

        val bresso = seen.first()
        assertEquals(Chain.BILLA, bresso.chain)
        assertEquals(Quantity(150.0, BaseUnit.GRAM), bresso.quantity)
        assertEquals(ArchivePoint(day("2026-05-21"), Cents(269)), bresso.history.first()) // oldest first
        assertEquals(ArchivePoint(day("2026-09-24"), Cents(259)), bresso.history.last())
        assertEquals("HOFER MARKTPLATZ Knoblauch 400g", seen[2].name) // numeric id, trimmed name

        assertEquals(day("2026-09-24"), result.coverageEnd[Chain.BILLA])
        assertEquals(day("2026-08-06"), result.coverageEnd[Chain.SPAR])
        assertEquals(day("2023-08-17"), result.coverageEnd[Chain.DM])
        assertNull(result.coverageEnd[Chain.LIDL])
    }

    @Test fun onlyAcceptedItemsAreParsed() {
        val seen = mutableListOf<String>()
        HeissePreiseArchive.readTarGz(archiveTarGz(), accept = { chain, _, _ -> chain == Chain.SPAR }, onItem = { seen += it.id })
        assertEquals(listOf("2020003820694"), seen)
    }
}

class ArchiveMatcherTest {
    private fun item(chain: Chain, id: String, name: String, quantity: Quantity?, euros: Long = 229) =
        ArchiveItem(chain, id, name, quantity, listOf(ArchivePoint(day("2025-01-01"), Cents(euros))))

    private fun run(targets: List<HistoryTarget>, items: List<ArchiveItem>): Map<String, at.koerb.history.ArchiveMatch> {
        val matcher = ArchiveMatcher(targets)
        items.filter { matcher.accepts(it.chain, it.id, it.name) }.forEach(matcher::offer)
        return matcher.results()
    }

    @Test fun billaAndSparOnlyByTheirOwnIds() {
        val target = HistoryTarget("BILLA:00-10722", Chain.BILLA, "00-10722", "Bresso Knoblauch", quantity = Quantity(150.0, BaseUnit.GRAM))
        val sameName = item(Chain.BILLA, "00-99999", "Bresso Knoblauch", Quantity(150.0, BaseUnit.GRAM))
        assertTrue(run(listOf(target), listOf(sameName)).isEmpty()) // a different sku is never used

        val match = run(listOf(target), listOf(sameName, item(Chain.BILLA, "00-10722", "Bresso Knoblauch", null)))["BILLA:00-10722"]!!
        assertEquals(MatchKind.ID, match.kind)
        assertEquals("00-10722", match.archiveId)
    }

    @Test fun barcodeMatchesArchiveGtinIds() {
        val target = HistoryTarget("DM:123", Chain.DM, "123", "Augenpads", gtin = "04260560833647")
        val match = run(listOf(target), listOf(item(Chain.DM, "4260560833647", "#be routine Augenpads", null)))["DM:123"]!!
        assertEquals(MatchKind.GTIN, match.kind)
    }

    @Test fun otherChainsByNameAndSameSize() {
        val knoblauch = HistoryTarget("HOFER:new-1", Chain.HOFER, "new-1", "Knoblauch", brand = "HOFER MARKTPLATZ", quantity = Quantity(400.0, BaseUnit.GRAM))
        val archive = listOf(
            item(Chain.HOFER, "547270", "HOFER MARKTPLATZ Knoblauch 400g", Quantity(400.0, BaseUnit.GRAM)),
            item(Chain.HOFER, "547271", "HOFER MARKTPLATZ Knoblauch 250g", Quantity(250.0, BaseUnit.GRAM)),
            item(Chain.SPAR, "1", "HOFER MARKTPLATZ Knoblauch", Quantity(400.0, BaseUnit.GRAM)), // other chain
        )
        val match = run(listOf(knoblauch), archive)["HOFER:new-1"]!!
        assertEquals(MatchKind.NAME, match.kind)
        assertEquals("547270", match.archiveId)

        // only the wrong size is there: no match
        assertTrue(run(listOf(knoblauch), archive.drop(1)).isEmpty())
        // size unknown: names must be (almost) the same
        val noSize = knoblauch.copy(quantity = null)
        assertEquals("547270", run(listOf(noSize), archive.take(1))["HOFER:new-1"]?.archiveId)
        assertTrue(run(listOf(noSize.copy(name = "Knoblauch geschält")), archive.take(1)).isEmpty())
    }

    @Test fun pricesOnAnotherScaleAreRejected() {
        // Körb knows the pack price 2,29 €, the archive item costs 22,90 (per kg): not the same thing
        val target = HistoryTarget("BILLA:1", Chain.BILLA, "1", "Käse", currentPrice = Cents(229))
        assertTrue(run(listOf(target), listOf(item(Chain.BILLA, "1", "Käse", null, euros = 2290))).isEmpty())
        assertNotNull(run(listOf(target), listOf(item(Chain.BILLA, "1", "Käse", null, euros = 199)))["BILLA:1"])
    }
}

class HistoryMergeTest {
    private val own = listOf(PricePoint(NOW - kotlin.time.Duration.parse("1d"), Cents(259)))

    @Test fun archiveFillsTheTimeBeforeKoerbsOwnPrices() {
        val archive = listOf(ArchivePoint(day("2025-06-01"), Cents(279)), ArchivePoint(day("2026-03-01"), Cents(199)))
        val merged = HistoryMerge.merge(archive, coverageEnd = day("2026-12-14"), own = own)
        assertEquals(3, merged.size)
        assertTrue(merged.all { it.known })

        val stats = PriceStatistics.compute(merged, NOW)
        val year = stats[Period.YEAR]!!
        assertTrue(year.fullPeriod)
        assertEquals(Cents(279), year.priceThen)
        assertEquals(Cents(-20), year.change)
        assertEquals(Cents(199), year.lowest)
        assertEquals(at("2025-06-01"), stats.trackedSince)
        assertNull(stats.gap)
    }

    @Test fun archivePointsAfterKoerbsFirstPriceAreIgnored() {
        val archive = listOf(ArchivePoint(day("2026-12-01"), Cents(100)), ArchivePoint(day("2026-12-15"), Cents(1)))
        val merged = HistoryMerge.merge(archive, coverageEnd = day("2026-12-15"), own = own)
        assertEquals(listOf(Cents(100), Cents(259)), merged.map { it.price })
    }

    @Test fun anArchiveThatStoppedLongAgoLeavesAGap() {
        // Spar: the archive stopped on 27.09.2026, Körb's own prices start yesterday
        val archive = listOf(ArchivePoint(day("2025-07-17"), Cents(369)), ArchivePoint(day("2026-08-06"), Cents(369)))
        val merged = HistoryMerge.merge(archive, coverageEnd = day("2026-09-27"), own = own)
        val marker = merged.single { !it.known }
        assertEquals(at("2026-09-28"), marker.at)
        assertFalse(marker.available)

        val stats = PriceStatistics.compute(merged.map { if (it.known) it.copy(price = Cents(259)) else it }, NOW)
        val month = stats[Period.MONTH]!!
        assertNull(month.priceThen) // not "the price from September"
        assertTrue(month.hasGap)
        assertFalse(month.fullPeriod)
        val year = stats[Period.YEAR]!!
        assertEquals(Cents(259), year.priceThen) // a year ago is covered by the archive
        assertFalse(year.fullPeriod) // but the gap is inside the year
        assertNull(stats.newLow)
        assertEquals(at("2026-09-28") to own.first().at, stats.gap)
    }

    @Test fun basketLeavesItemsWithAGapOutOfTheComparison() {
        val withGap = HistoryMerge.merge(
            listOf(ArchivePoint(day("2026-01-01"), Cents(300))), coverageEnd = day("2026-09-27"), own = own,
        )
        val complete = HistoryMerge.merge(
            listOf(ArchivePoint(day("2026-01-01"), Cents(300))), coverageEnd = day("2026-12-14"), own = own,
        )
        val stats = BasketStatistics.compute(mapOf("a" to withGap, "b" to complete), NOW)
        val month = stats[Period.MONTH]!!
        assertEquals(1, month.comparableItems)
        assertFalse(month.wholeBasket)
        assertEquals(Cents(300), month.totalThen)
        assertEquals(Cents(518), stats.currentTotal)
    }
}

class HistoryImporterTest {

    @Test fun importsTheBasketsHistoryAndRemembersWhatItLookedUp() = runTest {
        val dao = FakeDao()
        val repository = KoerbRepository(dao, FixedClock)
        dao.addToBasket("BILLA", "00-10722", "Bresso Knoblauch", null, Quantity(150.0, BaseUnit.GRAM), priceCents = 259)
        dao.addToBasket("HOFER", "88001", "Knoblauch", "HOFER MARKTPLATZ", Quantity(400.0, BaseUnit.GRAM), priceCents = 229)
        dao.addToBasket("LIDL", "77", "Knoblauch", null, Quantity(400.0, BaseUnit.GRAM), priceCents = 219)
        assertTrue(repository.isHistoryImportDue())

        val importer = HistoryImporter(repository, HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) }))
        val report = importer.importFrom(repository.pendingHistoryTargets(), archiveTarGz())
        repository.markHistoryAttempt(error = null)
        assertEquals(3, report.looked)
        assertEquals(2, report.matched)

        // Billa: history since 21.05.2026 (fixture), archive tracked Billa until 24.09. -> gap until Körb's first price
        val bresso = repository.priceStats("BILLA:00-10722")
        assertEquals(at("2026-05-21"), bresso.trackedSince)
        assertEquals(Cents(259), bresso.current)
        assertEquals(Cents(179), bresso[Period.YEAR]!!.lowest)

        val history = repository.observeBasketHistory().first()
        assertEquals(MatchKind.ID, history.sources["BILLA:00-10722"]?.kind)
        assertEquals(MatchKind.NAME, history.sources["HOFER:88001"]?.kind)
        assertEquals("HOFER MARKTPLATZ Knoblauch 400g", history.sources["HOFER:88001"]?.archiveName)
        assertNull(history.sources["LIDL:77"])
        // the basket filtered by chain: each chain's own total, together the whole basket
        assertEquals(setOf("BILLA", "HOFER", "LIDL"), history.byChain.keys)
        assertEquals(Cents(259), history.byChain["BILLA"]?.currentTotal)
        assertEquals(Cents(229), history.byChain["HOFER"]?.currentTotal)
        assertEquals(history.basket.currentTotal?.value, history.byChain.values.sumOf { it.currentTotal!!.value })

        // nothing left to download for; Lidl is looked up again in a month, with the next download
        assertTrue(repository.pendingHistoryTargets().isEmpty())
        assertFalse(repository.isHistoryImportDue(force = true))
        val status = repository.observeHistoryImportStatus().first()
        assertEquals(2, status.withHistory)
        assertEquals(1, status.checkedWithout)
        assertEquals(day("2025-09-30"), status.coverage[Chain.HOFER])
    }

    @Test fun aFailedDownloadIsRecordedAndRetriedSooner() = runTest {
        val dao = FakeDao()
        val repository = KoerbRepository(dao, FixedClock)
        dao.addToBasket("BILLA", "00-10722", "Bresso Knoblauch", null, null, priceCents = 259)
        val importer = HistoryImporter(repository, HttpClient(MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }) { expectSuccess = true })

        val failure = runCatching { importer.run(okio.fakefilesystem.FakeFileSystem(), "/tmp".toPath()) }
        assertTrue(failure.isFailure)
        val status = repository.observeHistoryImportStatus().first()
        assertNotNull(status.lastError)
        assertNull(status.lastSuccess)
        assertFalse(repository.isHistoryImportDue()) // not again right away …
        FixedClock.now = NOW + kotlin.time.Duration.parse("61m")
        try {
            assertTrue(repository.isHistoryImportDue()) // … but after an hour, not a day
        } finally {
            FixedClock.now = NOW
        }
    }
}

private object FixedClock : Clock {
    var now: Instant = NOW
    override fun now(): Instant = now
}

/** In-memory KoerbDao: just enough SQL semantics for the repository tests. */
internal class FakeDao : KoerbDao {
    private val changes = MutableStateFlow(0)
    private val products = mutableMapOf<String, ProductEntity>()
    private val observations = mutableListOf<PriceObservationEntity>()
    private val basket = mutableMapOf<String, BasketItemEntity>()
    private val settings = mutableMapOf<String, String>()
    private val imported = mutableMapOf<Pair<String, Long>, ImportedPriceEntity>()
    private val imports = mutableMapOf<String, HistoryImportEntity>()
    private fun changed() { changes.value++ }
    private fun <T> watch(query: () -> T): Flow<T> = changes.map { query() }

    fun addToBasket(chain: String, id: String, name: String, brand: String?, quantity: Quantity?, priceCents: Long) {
        val key = "$chain:$id"
        products[key] = ProductEntity(key, chain, id, name, brand, quantity?.amount, quantity?.unit?.name, null, null, null, 0)
        val at = (NOW - kotlin.time.Duration.parse("1d")).toEpochMilliseconds()
        observations += PriceObservationEntity(observations.size + 1L, key, "national", priceCents, null, null, true, at, at)
        basket[key] = BasketItemEntity(key, at, "ANY_CHANGE", null, 0)
        changed()
    }

    override suspend fun upsertProduct(product: ProductEntity) { products[product.productKey] = product; changed() }
    override suspend fun product(productKey: String) = products[productKey]
    override suspend fun latestObservation(productKey: String) = observations.lastOrNull { it.productKey == productKey }
    override suspend fun insertObservation(observation: PriceObservationEntity): Long {
        val id = (observations.maxOfOrNull { it.id } ?: 0) + 1
        observations += observation.copy(id = id); changed(); return id
    }
    override suspend fun touchObservation(id: Long, lastSeenAtEpochMs: Long) {
        val i = observations.indexOfFirst { it.id == id }
        if (i >= 0) observations[i] = observations[i].copy(lastSeenAtEpochMs = lastSeenAtEpochMs)
        changed()
    }
    override fun observeHistory(productKey: String) = watch { observations.filter { it.productKey == productKey } }
    override suspend fun history(productKey: String) = observations.filter { it.productKey == productKey }
    override fun observeBasketHistory() = watch { observations.filter { it.productKey in basket } }
    override suspend fun upsertBasketItem(item: BasketItemEntity) { basket[item.productKey] = item; changed() }
    override suspend fun basketItem(productKey: String) = basket[productKey]
    override suspend fun deleteBasketItem(productKey: String) { basket.remove(productKey); changed() }
    private fun update(key: String, change: (BasketItemEntity) -> BasketItemEntity) { basket[key]?.let { basket[key] = change(it) }; changed() }
    override suspend fun changeBasketCount(productKey: String, delta: Int) = update(productKey) { it.copy(count = (it.count + delta).coerceIn(1, 99)) }
    override suspend fun setBasketAlert(productKey: String, alertMode: String, targetPriceCents: Long?) =
        update(productKey) { it.copy(alertMode = alertMode, targetPriceCents = targetPriceCents) }
    override suspend fun setBasketMissCount(productKey: String, missCount: Int) = update(productKey) { it.copy(missCount = missCount) }
    override suspend fun basketItems() = basket.values.sortedByDescending { it.addedAtEpochMs }
    override fun observeBasket() = watch {
        basket.values.mapNotNull { item ->
            val p = products[item.productKey] ?: return@mapNotNull null
            val o = observations.lastOrNull { it.productKey == item.productKey }
            BasketRow(
                item.productKey, p.name, p.chain, p.quantityAmount, p.quantityUnit, item.alertMode, item.targetPriceCents,
                o?.priceCents, o?.regularPriceCents, o?.promoText, o?.available, o?.scope, o?.lastSeenAtEpochMs, item.count, p.imageUrl, p.webUrl,
            )
        }
    }
    override fun observeImportedBasketPrices() = watch {
        imported.values.filter { it.productKey in basket }.sortedWith(compareBy({ it.productKey }, { it.epochDay }))
    }
    override suspend fun importedPrices(productKey: String) = imported.values.filter { it.productKey == productKey }.sortedBy { it.epochDay }
    override fun observeHistoryImports() = watch { imports.values.toList() }
    override suspend fun deleteHistoryImport(productKey: String) { imports.remove(productKey); changed() }
    override suspend fun deleteObservations(productKey: String) { observations.removeAll { it.productKey == productKey }; changed() }
    override suspend fun historyImport(productKey: String) = imports[productKey]
    override suspend fun historyImports() = imports.values.toList()
    override suspend fun deleteImportedPrices(productKey: String) { imported.keys.removeAll { it.first == productKey }; changed() }
    override suspend fun insertImportedPrices(prices: List<ImportedPriceEntity>) {
        prices.forEach { imported[it.productKey to it.epochDay] = it }; changed()
    }
    override suspend fun upsertHistoryImport(entry: HistoryImportEntity) { imports[entry.productKey] = entry; changed() }
    private val saleLines = linkedMapOf<String, SaleLineEntity>()
    private val saleOffers = linkedMapOf<Pair<String, String>, SaleOfferEntity>()
    override suspend fun insertSaleLine(line: SaleLineEntity) { if (line.lineKey !in saleLines) saleLines[line.lineKey] = line; changed() }
    override suspend fun saleLines() = saleLines.values.toList()
    override fun observeSaleLines() = watch { saleLines.values.toList() }
    override suspend fun saleOffers(lineKey: String) = saleOffers.values.filter { it.lineKey == lineKey }
    override fun observeSaleOffers() = watch { saleOffers.values.toList() }
    override suspend fun deleteSaleLine(lineKey: String) { saleLines.remove(lineKey); changed() }
    override suspend fun deleteSaleOffers(lineKey: String) { saleOffers.keys.removeAll { it.first == lineKey }; changed() }
    override suspend fun insertSaleOffers(offers: List<SaleOfferEntity>) { offers.forEach { saleOffers[it.lineKey to it.productKey] = it }; changed() }
    override suspend fun setSaleLineChecked(lineKey: String, at: Long, products: Int, complete: Boolean): Int {
        val line = saleLines[lineKey] ?: return 0
        saleLines[lineKey] = line.copy(
            firstCheckedAtEpochMs = line.firstCheckedAtEpochMs ?: at, lastCheckedAtEpochMs = at, products = products, complete = complete, lastError = null,
        )
        changed(); return 1
    }
    override suspend fun setSaleLineError(lineKey: String, error: String?) {
        saleLines[lineKey]?.let { saleLines[lineKey] = it.copy(lastError = error) }; changed()
    }
    override suspend fun forgetSaleChecks(chain: String) {
        saleLines.values.filter { it.chain == chain }.forEach { saleLines[it.lineKey] = SaleLineEntity(it.lineKey, it.chain, it.name, it.followedAtEpochMs) }; changed()
    }
    override suspend fun deleteSaleOffersOf(chain: String) { saleOffers.values.removeAll { it.chain == chain }; changed() }
    private val normalPrices = linkedMapOf<String, NormalPriceEntity>()
    override suspend fun upsertNormalPrices(prices: List<NormalPriceEntity>) { prices.forEach { normalPrices[it.productKey] = it }; changed() }
    override suspend fun normalPrices(chain: String) =
        normalPrices.values.filter { it.chain == chain }.sortedWith(compareByDescending<NormalPriceEntity> { it.namedAtEpochMs }.thenBy { it.productKey })
    override suspend fun deleteNormalPricesBefore(before: Long) { normalPrices.values.removeAll { it.namedAtEpochMs < before }; changed() }
    private val seenPrices = linkedMapOf<String, SeenPriceEntity>()
    private var confirmedNames = emptyList<ConfirmedNameEntity>()
    override suspend fun upsertSeenPrice(price: SeenPriceEntity) { seenPrices[price.productKey] = price; changed() }
    override suspend fun seenPrice(productKey: String) = seenPrices[productKey]
    override suspend fun seenPrices(chain: String) = seenPrices.values.filter { it.chain == chain }.sortedByDescending { it.epochDay }
    override fun observeSeenPrices() = watch { seenPrices.values.sortedByDescending { it.storedAtEpochMs } }
    override suspend fun deleteSeenPrice(productKey: String) { seenPrices.remove(productKey); changed() }
    override suspend fun confirmedNames(chain: String) = confirmedNames.filter { it.chain == chain }
    override suspend fun deleteConfirmedNames(chain: String) { confirmedNames = confirmedNames.filter { it.chain != chain }; changed() }
    override suspend fun insertConfirmedNames(names: List<ConfirmedNameEntity>) { confirmedNames = confirmedNames + names; changed() }
    override suspend fun setting(name: String) = settings[name]
    override fun observeSetting(name: String) = watch { settings[name] }
    override suspend fun putSetting(setting: SettingEntity) { settings[setting.name] = setting.value; changed() }
    override suspend fun deleteSetting(name: String) { settings.remove(name); changed() }
}
