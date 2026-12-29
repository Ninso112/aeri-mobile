package io.github.grapedjuice.ytmrs.ui

import io.github.grapedjuice.ytmrs.innertube.Link
import io.github.grapedjuice.ytmrs.innertube.Track
import io.github.grapedjuice.ytmrs.player.Downloaded
import org.junit.Assert.assertEquals
import org.junit.Test

class LyricsForDownloadsTest {
    private val now = 1_700_000_000_000L

    private fun song(id: String, ago: Long = 0, size: Long = 10, by: Link = Link("Sam Example", "UCx")) =
        Downloaded(Track(id, id, artists = listOf(by)), now - ago, size = size)

    private fun wanted(vararg songs: Downloaded, asked: Set<String> = emptySet()) =
        LyricsForDownloads.wanted(songs.toList(), asked, now).map { it.id }

    @Test
    fun `finished downloads are asked for once each`() {
        assertEquals(listOf("b", "c"), wanted(song("a"), song("b"), song("c"), song("loading", size = 0), asked = setOf("a")))
    }

    @Test
    fun `downloads from before are not all asked for`() {
        val limit = LyricsForDownloads.LATELY_MS
        assertEquals(listOf("yesterday"), wanted(song("yesterday", ago = limit - 1), song("old", ago = limit)))
    }

    @Test
    fun `an episode has no lyrics to ask for`() {
        assertEquals(emptyList<String>(), wanted(song("episode", by = Link("A show", "MPSPx"))))
    }
}
