package at.koerb

import at.koerb.history.ArchiveMatcher
import at.koerb.history.HeissePreiseArchive
import at.koerb.history.HistoryTarget
import at.koerb.history.MatchKind
import at.koerb.model.BaseUnit
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Quantity
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTimedValue

/**
 * Runs only when KOERB_HP_ARCHIVE points to a downloaded latest-canonical.tar.gz (17.7 MB, not in the repo):
 * KOERB_HP_ARCHIVE=/path/latest-canonical.tar.gz ./gradlew :shared:testAndroidHostTest
 */
class HeissePreiseLiveArchiveTest {
    @Test fun realArchive() {
        val path = System.getenv("KOERB_HP_ARCHIVE")?.toPath() ?: return
        val targets = listOf(
            HistoryTarget("BILLA:00-10722", Chain.BILLA, "00-10722", "Bresso Knoblauch", currentPrice = Cents(259)),
            HistoryTarget("BILLA:00-10763", Chain.BILLA, "00-10763", "Cambozola orginal", currentPrice = Cents(2790)),
            HistoryTarget("SPAR:2020003820694", Chain.SPAR, "2020003820694", "135 East Hyogo Dry Gin"),
            HistoryTarget("DM:x", Chain.DM, "x", "Augenpads", gtin = "4260560833647"),
            HistoryTarget("HOFER:x", Chain.HOFER, "x", "Knoblauch", brand = "HOFER MARKTPLATZ", quantity = Quantity(400.0, BaseUnit.GRAM)),
            HistoryTarget("LIDL:x", Chain.LIDL, "x", "Vollmilch", quantity = Quantity(1000.0, BaseUnit.MILLILITER)),
        )
        val matcher = ArchiveMatcher(targets)
        val (read, time) = measureTimedValue {
            FileSystem.SYSTEM.source(path).use { HeissePreiseArchive.readTarGz(it, matcher::accepts, matcher::offer) }
        }
        val matches = matcher.results()
        println("LIVE read ${read.itemsRead} items in $time; coverage ${read.coverageEnd}")
        matches.values.forEach { println("LIVE ${it.productKey} -> ${it.kind} ${it.archiveId} '${it.archiveName}' ${it.history.size} points ${it.history.first()} .. ${it.history.last()}") }

        assertTrue(read.itemsRead > 200_000)
        assertEquals(MatchKind.ID, matches["BILLA:00-10722"]?.kind)
        assertEquals(Cents(259), matches["BILLA:00-10722"]?.history?.last()?.price)
        assertEquals(MatchKind.ID, matches["SPAR:2020003820694"]?.kind)
        assertEquals(MatchKind.GTIN, matches["DM:x"]?.kind)
        assertEquals(MatchKind.NAME, matches["HOFER:x"]?.kind)
        assertTrue("LIDL:x" !in matches)
    }
}
