package com.foxtrader.app.domain.usecase.snromega

/**
 * Status of the "SNRZ Master Class 2026" textbook patterns.
 *
 * The document is the authoritative definition of these patterns and it is not
 * in this repository, so none of them is detected. Guessing at a definition and
 * shipping it under the textbook's name would be worse than not having it: the
 * trader would believe a rule was checked that nobody had read.
 *
 * To implement one, fill in its page and definition from the source, add its
 * detector and its positive and negative tests, and change its status here.
 */
object SnrzRulebook {

    enum class Status { SOURCE_MISSING }

    data class Entry(
        val name: String,
        val status: Status,
        val sourcePage: Int?,
        /** The nearest generic behaviour the engine does have. Not a definition of the pattern. */
        val nearestGeneric: String?,
    )

    const val SOURCE = "SNRZ Master Class 2026 (PDF)"

    val entries: List<Entry> = listOf(
        Entry("Trend SNR", Status.SOURCE_MISSING, null, null),
        Entry("PO2", Status.SOURCE_MISSING, null, null),
        Entry("PO2 Inversion", Status.SOURCE_MISSING, null, null),
        Entry("Valid Support", Status.SOURCE_MISSING, null, "Swing support with confirmed displacement"),
        Entry("Valid Resistance", Status.SOURCE_MISSING, null, "Swing resistance with confirmed displacement"),
        Entry("Valid Inversion", Status.SOURCE_MISSING, null, "Accepted break followed by departure"),
        Entry("SRR", Status.SOURCE_MISSING, null, null),
        Entry("RSS", Status.SOURCE_MISSING, null, null),
        Entry("SBR", Status.SOURCE_MISSING, null, "Broken support → resistance"),
        Entry("RBS", Status.SOURCE_MISSING, null, "Broken resistance → support"),
        Entry("GAP", Status.SOURCE_MISSING, null, null),
        Entry("Fresh Zone", Status.SOURCE_MISSING, null, "Confirmed and never revisited"),
        Entry("Tested Zone", Status.SOURCE_MISSING, null, "At least one encounter"),
        Entry("Failed Zone", Status.SOURCE_MISSING, null, "Accepted closes beyond the far edge"),
    )

    val missing: List<Entry> get() = entries.filter { it.status == Status.SOURCE_MISSING }
}
