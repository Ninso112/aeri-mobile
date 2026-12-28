package io.github.grapedjuice.ytmrs.player

import io.github.grapedjuice.ytmrs.innertube.Track
import kotlin.math.pow

/**
 * Smart downloads: which songs the app keeps downloaded by itself, worked out from the plays on
 * this phone. Plain data in, plain data out; [Offline] downloads and removes them.
 */
object SmartDownloads {
    /** How many songs there are to choose from in Settings. */
    val COUNTS = listOf(25, 50, 100)
    const val DEFAULT_COUNT = 50

    /** The choice nearest to [n], for a number saved by another version. */
    fun nearest(n: Int): Int = COUNTS.minBy { kotlin.math.abs(it.toLong() - n) }

    private const val DAY_MS = 86_400_000.0

    /** A play this many days ago says half as much as one now. */
    private const val HALF_DAYS = 30.0

    /** Longer ones (episodes, hour long mixes) would take the room of many songs. */
    private const val LONGEST_MS = 20 * 60_000L

    /** [fetch] is to be downloaded, best first; [drop] is to go. */
    data class Plan(val fetch: List<Track>, val drop: Set<String>)

    /** Songs played often and lately first. One skipped more often than played is none of them. */
    fun ranked(plays: List<Play>, now: Long): List<Track> = plays.groupBy { it.song.id }.values.mapNotNull { own ->
        val counted = own.filter { it.counts }
        if (counted.isEmpty() || own.count { it.skipped } > counted.size) return@mapNotNull null
        val last = own.maxBy { it.startedMs }
        val length = last.lengthMs ?: last.song.duration?.let { it * 1000L }
        if (length != null && length > LONGEST_MS) return@mapNotNull null
        last.song to counted.sumOf { 0.5.pow((now - it.startedMs).coerceAtLeast(0) / DAY_MS / HALF_DAYS) }
    }.sortedWith(compareByDescending<Pair<Track, Double>> { it.second }.thenBy { it.first.id }).map { it.first }

    /**
     * What to change so that the [count] best songs are here. [downloads] is what is on the phone
     * already: the listener's own downloads, and those in [wanted] (liked songs that are kept
     * downloaded), are never touched and don't count. Songs that are [out] are not picked. One in
     * [busy] may be playing: it stays for now.
     */
    fun plan(
        plays: List<Play>,
        now: Long,
        count: Int,
        downloads: List<Downloaded>,
        wanted: Set<String>,
        busy: Set<String>,
        out: (Track) -> Boolean,
    ): Plan {
        // With no history (cleared, or it could not be read) there is nothing to go by: all stays as it is.
        if (plays.isEmpty()) return Plan(emptyList(), emptySet())
        val (auto, own) = downloads.partition { it.auto }
        val taken = own.mapTo(HashSet(wanted)) { it.id }
        val picks = ranked(plays, now).asSequence().filter { it.id !in taken && !out(it) }.take(count).toList()
        val keep = picks.mapTo(HashSet()) { it.id }
        // One not complete yet is asked for again: it may have failed.
        val here = auto.filter { it.size > 0 }.mapTo(HashSet()) { it.id }
        return Plan(
            fetch = picks.filter { it.id !in here },
            drop = auto.map { it.id }.filterTo(LinkedHashSet()) { it !in keep && it !in taken && it !in busy },
        )
    }
}
