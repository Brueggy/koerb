package at.koerb

import at.koerb.ui.formatChecked
import at.koerb.ui.fullName
import at.koerb.ui.promoNote
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class ScreenTextTest {
    private val today = LocalDate(2026, 12, 31)

    @Test fun lastCheckNamesTheDay() {
        assertEquals("heute um 07:15", formatChecked(Instant.parse("2026-12-31T06:15:00Z"), today))
        assertEquals("gestern um 07:15", formatChecked(Instant.parse("2026-12-30T06:15:00Z"), today))
        assertEquals("am 28.12. um 07:15", formatChecked(Instant.parse("2026-12-28T06:15:00Z"), today))
        // half past midnight in Vienna is still the day before in UTC
        assertEquals("heute um 00:30", formatChecked(Instant.parse("2026-12-30T23:30:00Z"), today))
    }

    @Test fun brandIsNamedOnce() {
        assertEquals("Barilla Fusilli", fullName("Fusilli", "Barilla"))
        assertEquals("Barilla Fusilli", fullName("Barilla Fusilli", "BARILLA"))
        assertEquals("Fusilli", fullName("Fusilli", null))
    }

    @Test fun offerIsNamedOnce() {
        assertNull(promoNote("Aktion", onLabel = true))
        assertEquals("Aktion", promoNote("Aktion", onLabel = false)) // no old price known: the word is all there is
        assertEquals("Mengenvorteil ab 2 Stk. je € 1,29", promoNote("Mengenvorteil ab 2 Stk. je € 1,29", onLabel = true))
        assertNull(promoNote(null, onLabel = false))
    }
}
