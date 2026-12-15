package at.koerb.history

import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Quantity
import at.koerb.model.QuantityParser
import at.koerb.sources.arr
import at.koerb.sources.double
import at.koerb.sources.obj
import at.koerb.sources.string
import kotlinx.datetime.LocalDate
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.okio.decodeBufferedSourceToSequence
import okio.Buffer
import okio.BufferedSource
import okio.EOFException
import okio.GzipSource
import okio.IOException
import okio.Source
import okio.Timeout
import okio.buffer

/** One product of the archive, reduced to what Körb needs. */
data class ArchiveItem(
    val chain: Chain,
    val id: String,
    val name: String,
    val quantity: Quantity?,
    /** Oldest first. */
    val history: List<ArchivePoint>,
)

/** From [date] on, the product cost [price] (as seen by Heisse Preise's daily run). */
data class ArchivePoint(val date: LocalDate, val price: Cents)

data class ArchiveReadResult(
    val itemsRead: Int,
    /** Newest price date per chain = the last day the archive still tracked that chain. */
    val coverageEnd: Map<Chain, LocalDate>,
)

/**
 * The daily database dump of Heisse Preise (heisse-preise.io, github.com/badlogic/heissepreise), published as
 * a GitHub release: a .tar.gz with one JSON array `[{store, id, name, quantity, unit, priceHistory:[{date, price}], …}]`,
 * prices in euros, history newest first. 17.7 MB compressed, 218 MB of JSON (Dec 2026): it is streamed item by
 * item and never held in memory, and items are parsed defensively (one odd item doesn't stop the import).
 *
 * Checked 15.12.2026: billa (2017 → today, id = Billa sku), spar (2017 → 27.09.2026, id = product-number),
 * hofer (→ 11/2025, old shop ids), dm (→ 07/2025, id = GTIN), mpreis (→ 06/2024). No lidl, penny or Sutterlüty.
 */
object HeissePreiseArchive {
    const val URL = "https://github.com/falknerdominik/heisse-preise-data/releases/latest/download/latest-canonical.tar.gz"
    const val CREDIT = "Heisse Preise (heisse-preise.io)"

    /** Archive "store" values of Austrian chains. Foreign shops (dmDe, sparSi, reweDe, …) are skipped. */
    val STORES: Map<String, Chain> = mapOf(
        "billa" to Chain.BILLA,
        "spar" to Chain.SPAR,
        "hofer" to Chain.HOFER,
        "dm" to Chain.DM,
        "mpreis" to Chain.MPREIS,
        "lidl" to Chain.LIDL,
        "penny" to Chain.PENNY,
    )

    /** Chains whose archive ids are the same ids Körb uses, so only an exact id match counts. */
    val ID_CHAINS: Set<Chain> = setOf(Chain.BILLA, Chain.SPAR)

    /** Chains the archive has history for (Dec 2026). Only these make a download worthwhile. */
    val CHAINS_WITH_HISTORY: Set<Chain> = setOf(Chain.BILLA, Chain.SPAR, Chain.HOFER, Chain.DM, Chain.MPREIS)

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /** Streams a `.tar.gz` archive; see [readJson]. */
    fun readTarGz(source: Source, accept: (Chain, String, String) -> Boolean, onItem: (ArchiveItem) -> Unit): ArchiveReadResult {
        val tar = GzipSource(source).buffer()
        while (true) {
            val entry = tar.nextTarEntry() ?: throw IOException("no JSON file in the archive")
            if (entry.isRegularFile && entry.name.endsWith(".json")) {
                return readJson(LimitedSource(tar, entry.size).buffer(), accept, onItem)
            }
            tar.skip(entry.paddedSize)
        }
    }

    /**
     * Streams the JSON array. [accept] sees chain, id and name first; only accepted items get their history
     * parsed and are passed to [onItem].
     */
    @OptIn(ExperimentalSerializationApi::class)
    fun readJson(source: BufferedSource, accept: (Chain, String, String) -> Boolean, onItem: (ArchiveItem) -> Unit): ArchiveReadResult {
        var count = 0
        val newest = mutableMapOf<Chain, String>()
        json.decodeBufferedSourceToSequence(source, JsonElement.serializer(), DecodeSequenceMode.ARRAY_WRAPPED).forEach { element ->
            count++
            val item = element.obj() ?: return@forEach
            val chain = item.string("store")?.let(STORES::get) ?: return@forEach
            item["priceHistory"].arr().orEmpty().forEach { point ->
                val date = point.obj()?.string("date") ?: return@forEach
                if (date.length == 10 && date > (newest[chain] ?: "")) newest[chain] = date
            }
            val id = (item["id"] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return@forEach
            val name = item.string("name")?.trim().orEmpty()
            if (accept(chain, id, name)) toItem(chain, id, name, item)?.let(onItem)
        }
        return ArchiveReadResult(count, newest.mapNotNull { (chain, date) -> parseDate(date)?.let { chain to it } }.toMap())
    }

    private fun toItem(chain: Chain, id: String, name: String, item: JsonObject): ArchiveItem? {
        val history = item["priceHistory"].arr().orEmpty().mapNotNull { element ->
            val point = element.obj() ?: return@mapNotNull null
            val date = point.string("date")?.let(::parseDate) ?: return@mapNotNull null
            val euros = point.double("price")?.takeIf { it > 0.0 && it < 10_000.0 } ?: return@mapNotNull null
            ArchivePoint(date, Cents.ofEuros(euros))
        }.sortedBy { it.date }.distinctBy { it.date }
        if (history.isEmpty()) return null
        val amount = item.double("quantity")
        val unit = item.string("unit")
        val quantity = if (amount != null && unit != null) QuantityParser.of(amount, unit) else null
        return ArchiveItem(chain, id, name, quantity, history)
    }

    private fun parseDate(text: String): LocalDate? = runCatching { LocalDate.parse(text.take(10)) }.getOrNull()
}

// ------------------------------------------------------------------ minimal tar reader (ustar / GNU / pax)

internal class TarEntry(val name: String, val size: Long, private val type: Char) {
    /** '0' or NUL = regular file; pax ('x', 'g') and GNU long-name ('L') headers are skipped like other entries. */
    val isRegularFile: Boolean get() = type == '0' || type == '\u0000'
    val paddedSize: Long get() = (size + 511) / 512 * 512
}

/** Reads the next 512-byte tar header, or null at the end-of-archive marker. */
internal fun BufferedSource.nextTarEntry(): TarEntry? {
    if (exhausted()) return null
    val header = readByteArray(512)
    if (header.all { it == 0.toByte() }) return null
    fun field(from: Int, to: Int) = header.copyOfRange(from, to).decodeToString().substringBefore('\u0000')
    val name = field(0, 100)
    val prefix = field(345, 500)
    val size = field(124, 136).trim().ifEmpty { "0" }.toLong(8)
    return TarEntry(if (prefix.isEmpty()) name else "$prefix/$name", size, header[156].toInt().toChar())
}

/** Exposes exactly [remaining] bytes of [upstream], so the JSON reader stops at the end of the file entry. */
private class LimitedSource(private val upstream: BufferedSource, private var remaining: Long) : Source {
    override fun read(sink: Buffer, byteCount: Long): Long {
        if (remaining == 0L) return -1L
        val read = upstream.read(sink, minOf(byteCount, remaining))
        if (read == -1L) throw EOFException("tar entry truncated")
        remaining -= read
        return read
    }

    override fun timeout(): Timeout = upstream.timeout()

    override fun close() = Unit
}
