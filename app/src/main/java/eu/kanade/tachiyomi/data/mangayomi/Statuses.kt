package eu.kanade.tachiyomi.data.mangayomi

import eu.kanade.tachiyomi.animesource.model.SAnime

/** Both kinds of titles share the numbers here, and the names there. */
internal object Statuses {
    private val names = mapOf(
        SAnime.UNKNOWN to "UNKNOWN",
        SAnime.ONGOING to "ONGOING",
        SAnime.COMPLETED to "COMPLETED",
        SAnime.PUBLISHING_FINISHED to "PUBLISHING_FINISHED",
        SAnime.CANCELLED to "CANCELED",
        SAnime.ON_HIATUS to "ON_HIATUS",
    )

    fun toWire(status: Long) = names[status.toInt()] ?: "UNKNOWN"

    fun toLocal(status: String) = (names.entries.find { it.value == status }?.key ?: SAnime.UNKNOWN).toLong()
}
