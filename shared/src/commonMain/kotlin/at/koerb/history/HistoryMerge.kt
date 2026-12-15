package at.koerb.history

import at.koerb.refresh.RefreshPolicy
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlin.time.Duration.Companion.days

/** Puts imported archive history in front of Körb's own price history. Pure. */
object HistoryMerge {
    /** A shorter stretch between the archive's last day and Körb's first price isn't worth marking. */
    val MAX_SILENT_GAP = 3.days

    /**
     * Archive points count only before Körb's own first price (Körb's own data always wins). If the archive
     * stopped tracking the chain ([coverageEnd]) well before that, the stretch in between is marked unknown,
     * so "vor einem Monat" isn't answered with a price from half a year ago.
     */
    fun merge(
        archive: List<ArchivePoint>,
        coverageEnd: LocalDate?,
        own: List<PricePoint>,
        zone: TimeZone = RefreshPolicy.ZONE,
    ): List<PricePoint> {
        val firstOwn = own.minOfOrNull { it.at }
        val imported = archive.sortedBy { it.date }
            .map { PricePoint(it.date.atStartOfDayIn(zone), it.price) }
            .filter { firstOwn == null || it.at < firstOwn }
        if (imported.isEmpty()) return own
        if (firstOwn == null) return imported
        val gapStart = coverageEnd?.plus(1, DateTimeUnit.DAY)?.atStartOfDayIn(zone)
        val marker = if (gapStart != null && gapStart > imported.last().at && firstOwn - gapStart > MAX_SILENT_GAP) {
            listOf(PricePoint(gapStart, imported.last().price, available = false, known = false))
        } else {
            emptyList()
        }
        return imported + marker + own.sortedBy { it.at }
    }
}
