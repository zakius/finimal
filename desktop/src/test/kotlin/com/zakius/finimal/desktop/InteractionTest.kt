package com.zakius.finimal.desktop

import com.zakius.finimal.formatMs
import com.zakius.finimal.nextEpisode
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.LocationType

class InteractionTest {
    @Test fun clockMatchesLocalizedFormatterAtBoundaries() {
        for (ms in listOf(-1L, 0L, 59999L, 60000L, 3599999L, 3600000L, 3661000L, Long.MAX_VALUE)) {
            val s = ms.coerceAtLeast(0) / 1000
            val expected = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
                else "%d:%02d".format(s / 60, s % 60)
            assertEquals(expected, formatMs(ms))
        }
    }

    @Test fun skipSpecialsAndMissingEpisodesOnBothSidesOfNext() {
        fun episode(season: Int) = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.EPISODE, parentIndexNumber = season)
        val first = episode(1)
        val special = episode(0)
        val missing = episode(1).copy(locationType = LocationType.VIRTUAL)
        val last = episode(2)
        val series = listOf(first, special, missing, last)
        assertEquals(last, nextEpisode(first, series))
        for (ep in listOf(special, missing, last, episode(3))) assertNull(nextEpisode(ep, series))
    }
}
