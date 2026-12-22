package at.koerb.alerts

import at.koerb.model.Cents

/** What the user chose in the "Preisalarm" dialog. */
data class AlertChoice(val mode: AlertMode, val target: Cents?)

object AlertInput {
    private val euros = Regex("""^\s*€?\s*(\d{1,4})(?:[.,](\d{1,2}))?\s*€?\s*$""")

    /** "1,49", "1.5", "€ 2" -> cents; null for anything that isn't a price above zero. */
    fun parsePrice(text: String): Cents? {
        val (whole, fraction) = euros.find(text)?.destructured ?: return null
        return Cents(whole.toLong() * 100 + fraction.padEnd(2, '0').toLong()).takeIf { it.value > 0 }
    }

    /**
     * The settings to save, or null while [text] isn't a price. An empty field means no target; "only the alarm"
     * would then never report anything, so it becomes the default mode.
     */
    fun choice(text: String, mode: AlertMode): AlertChoice? {
        if (text.isBlank()) return AlertChoice(if (mode == AlertMode.BELOW_TARGET) AlertMode.ANY_CHANGE else mode, null)
        return parsePrice(text)?.let { AlertChoice(mode, it) }
    }
}
