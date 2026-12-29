package io.github.grapedjuice.ytmrs.ui

import io.github.grapedjuice.ytmrs.innertube.show
import io.github.grapedjuice.ytmrs.player.Downloaded

/**
 * Which downloaded songs get their lyrics fetched along, to have them with no network. The lyrics
 * services are gone easy on: songs are asked for one after the other, once each while the app runs,
 * and only those downloaded lately, not everything on the phone.
 */
internal object LyricsForDownloads {
    /** Between two songs that had to be asked for. */
    const val GAP_MS = 2_000L

    /** A song whose lyrics didn't come (the app was closed, the network went) is tried again this long. */
    const val LATELY_MS = 3 * 24 * 60 * 60_000L

    /** The songs of [downloads] to get lyrics for now, not those in [asked]: finished ones, and no podcast episodes. */
    fun wanted(downloads: List<Downloaded>, asked: Set<String>, now: Long): List<Downloaded> =
        downloads.filter { it.size > 0 && now - it.at < LATELY_MS && it.id !in asked && it.track.show == null }
}
