package io.github.grapedjuice.ytmrs.player

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.edit
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.PlaceholderDataSource
import androidx.media3.datasource.cache.CacheDataSource
import io.github.grapedjuice.ytmrs.innertube.Track
import io.github.grapedjuice.ytmrs.innertube.coverUrls
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/** Saving downloads as files, as Settings shows it. */
data class SavedFiles(
    val on: Boolean = false,
    /** The folder's name; null when none is picked. */
    val folder: String? = null,
    /** The latest song could not be saved there. */
    val failed: Boolean = false,
)

/**
 * A copy of each song the listener downloads, as a file of its own in a folder they picked, for
 * other apps to play: the download itself is in a cache only this app reads. Off until a folder is
 * picked. The files are the listener's: nothing here ever deletes a whole one.
 *
 * A folder may be slow, or never answer (in the cloud, on a bad card). So songs wait their turn in a list
 * of their own, off the download threads, one at a time for each folder. The list is kept: what the
 * app was closed on is saved when it starts again.
 */
class DownloadFiles internal constructor(context: Context, private val services: YtmServices) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The switch's changes, in their order. */
    private val switching = Dispatchers.IO.limitedParallelism(1)
    private val prefs by lazy { prefsOf(app) }

    /** Held for the settings and the list, never while a folder is asked for something. */
    private val lock = Any()
    private val turns = ConcurrentHashMap<String, Mutex>()
    private val _state = MutableStateFlow(SavedFiles())
    val state: StateFlow<SavedFiles> = _state.asStateFlow()

    init {
        scope.launch {
            show()
            services.offline.index.loaded()
            waiting().forEach(::start)
        }
    }

    /** Turns it on, into the folder [tree] picked in Android's picker. Songs still waiting go in the one picked before. */
    fun saveTo(tree: Uri) {
        scope.launch {
            val name = BackupFolder(app, tree).shownName()
            synchronized(lock) {
                val old = folder(app)
                try {
                    app.contentResolver.takePersistableUriPermission(tree, FOLDER_ACCESS)
                    prefs.edit { putBoolean(ON, true).putString(FOLDER, tree.toString()).putString(FOLDER_NAME, name).remove(FAILED) }
                    if (old != null) letGoOfFolder(app, old)
                } catch (_: SecurityException) {
                    prefs.edit { putBoolean(FAILED, true) }
                }
                show()
            }
        }
    }

    fun setOn(on: Boolean) {
        scope.launch(switching) {
            synchronized(lock) {
                prefs.edit { putBoolean(ON, on) }
                show()
            }
        }
    }

    /**
     * Has the finished download [id] saved as a file, and returns at once. What goes wrong is said in Settings:
     * the song is downloaded either way. What Smart downloads fetched is left out, as it comes and goes
     * by itself and the files would pile up; it is saved once the listener downloads it too ([Offline.own]).
     */
    internal fun add(id: String) {
        if (ready(id) == null) return
        val song = synchronized(lock) {
            val tree = folder(app)?.takeIf { prefs.getBoolean(ON, false) } ?: return
            Waiting(id, tree).also { keep(waiting() + it) }
        }
        start(song)
    }

    /** The song [id], when all of it is here and it is the listener's own. */
    private fun ready(id: String): Downloaded? = services.offline.index[id]?.takeIf { it.size > 0 && !it.auto }

    private fun start(song: Waiting) {
        scope.launch { turns.getOrPut(song.tree) { Mutex() }.withLock { save(song) } }
    }

    private fun save(song: Waiting) {
        if (song !in waiting()) return
        // Null when there is nothing to say: the song was removed meanwhile.
        val saved = ready(song.id)?.let {
            try {
                write(it, BackupFolder(app, Uri.parse(song.tree)))
                true
            } catch (e: Throwable) {
                Log.w(TAG, "a download could not be saved as a file: ${(e.cause ?: e).javaClass.simpleName}")
                if (ready(song.id) == null) null else false
            }
        }
        val again = synchronized(lock) {
            val now = folder(app)
            // The folder may be changed just because it doesn't work any more: the song goes in the new one then.
            val next = if (saved == false && now != null && now != song.tree && prefs.getBoolean(ON, false)) Waiting(song.id, now) else null
            keep(waiting() - song + listOfNotNull(next))
            if (now != song.tree) letGoOfFolder(app, song.tree) else if (saved != null) prefs.edit { putBoolean(FAILED, !saved) }
            show()
            next
        }
        again?.let(::start)
    }

    /** The songs still to be saved, the first to go first. */
    internal fun waiting(): List<Waiting> = synchronized(lock) { waiting(app) }

    private fun keep(songs: List<Waiting>) = prefs.edit(commit = true) { putString(WAITING, songs.joinToString("\n") { "${it.id} ${it.tree}" }) }

    private fun write(d: Downloaded, folder: BackupFolder) {
        // What is heard: a music video kept as its song is that song.
        val track = d.song ?: d.track
        val plain = M4aFile.of(d.size, tagsOf(track, cover(track))) { at, n -> read(d.id, at, n) }
        val name = DownloadNames.of(track, DownloadNames.ending(read(d.id, 0, minOf(d.size, 64).toInt())))
        folder.save(name, plain?.size ?: d.size, plain?.let { p -> p.audio.sumOf { it.length } }) { out ->
            if (plain == null) {
                copy(d.id, 0, d.size, out)
            } else {
                out.write(plain.head)
                for (p in plain.audio) copy(d.id, p.at, p.length, out)
            }
        }
    }

    private fun copy(id: String, at: Long, n: Long, out: OutputStream) = pieces(id, at, n) { b, count -> out.write(b, 0, count) }

    private fun tagsOf(t: Track, cover: ByteArray?) = SongTags(t.title, t.artistLine, t.artists.firstOrNull()?.name, t.album?.name, t.trackNr, cover)

    /** The song's cover, or null when it can't be had: the file is saved without. */
    private fun cover(track: Track): ByteArray? = coverUrls(track.thumbs, COVER_PX).firstNotNullOfOrNull { url ->
        try {
            services.http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                val body = r.body
                if (!r.isSuccessful || body.contentLength() > MAX_COVER) null else body.source().apply { request(MAX_COVER + 1) }.buffer.takeIf { it.size <= MAX_COVER }?.readByteArray()?.takeIf(::isPicture)
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** JPEG or PNG, what a .m4a can have. */
    private fun isPicture(b: ByteArray) = b.size > 4 && (b[0] == 0xff.toByte() && b[1] == 0xd8.toByte() || b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte())

    private fun read(id: String, at: Long, n: Int): ByteArray {
        val into = ByteArray(n)
        var filled = 0
        pieces(id, at, n.toLong()) { b, count ->
            b.copyInto(into, filled, 0, count)
            filled += count
        }
        return into
    }

    /** Hands [to] the [n] bytes from [at] of [id]'s download, in pieces. */
    @OptIn(UnstableApi::class)
    private fun pieces(id: String, at: Long, n: Long, to: (ByteArray, Int) -> Unit) {
        if (n == 0L) return
        val source = CacheDataSource(services.offline.cache, PlaceholderDataSource.INSTANCE)
        try {
            source.open(DataSpec.Builder().setUri(ChunkedDataSource.uriFor(id)).setKey(id).setPosition(at).setLength(n).build())
            val buffer = ByteArray(minOf(n, 64L * 1024).toInt())
            var left = n
            while (left > 0) {
                val count = source.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (count < 0) throw EOFException()
                to(buffer, count)
                left -= count
            }
        } finally {
            source.close()
        }
    }

    private fun show() = synchronized(lock) {
        val folder = folder(app)?.let { prefs.getString(FOLDER_NAME, null).orEmpty() }
        _state.value = SavedFiles(prefs.getBoolean(ON, false) && folder != null, folder, prefs.getBoolean(FAILED, false))
    }

    /** The download [id], to be saved in the folder [tree]: the one picked when it was done. */
    internal data class Waiting(val id: String, val tree: String)

    internal companion object {
        private const val TAG = "aeri"
        private const val ON = "on"
        private const val FOLDER = "folder"
        private const val FOLDER_NAME = "folderName"
        private const val FAILED = "failed"
        private const val WAITING = "waiting"
        private const val COVER_PX = 544
        private const val MAX_COVER = 5L shl 20

        private fun prefsOf(app: Context) = app.getSharedPreferences("download_files", Context.MODE_PRIVATE)

        /** The folder picked, on or not. */
        fun folder(app: Context): String? = prefsOf(app).getString(FOLDER, null)

        private fun waiting(app: Context): List<Waiting> = prefsOf(app).getString(WAITING, null).orEmpty().lines()
            .mapNotNull { l -> l.split(' ').takeIf { it.size == 2 }?.let { Waiting(it[0], it[1]) } }

        /** Whether songs are saved in [tree], or still wait to be. */
        fun needs(app: Context, tree: String): Boolean = folder(app) == tree || waiting(app).any { it.tree == tree }
    }
}

/** What saved songs are called. */
internal object DownloadNames {
    /** "Artist - Title.m4a", with nothing in it Windows, a memory card or Android refuses. */
    fun of(track: Track, ending: String): String {
        val whole = listOf(track.artistLine, track.title).filter { it.isNotBlank() }.joinToString(" - ")
        val clean = whole.map { if (it.isISOControl() || it in "<>:\"/\\|?*") '_' else it }.joinToString("")
        // Names go up to 255 bytes: room is left for the ending and " (2)". Never half of a character.
        val short = StringBuilder()
        var bytes = 0
        for (c in clean.trim().codePoints()) {
            val s = String(Character.toChars(c))
            bytes += s.toByteArray().size
            if (bytes > MAX_BYTES) break
            short.append(s)
        }
        // One that starts with a dot is hidden.
        return short.trim { it == '.' || it == ' ' }.ifEmpty { track.id }.toString() + ".$ending"
    }

    /** The ending of a file that starts with [start], by what it is: an audio source can say anything. */
    fun ending(start: ByteArray): String {
        val text = String(start, Charsets.ISO_8859_1)
        val first = start.getOrElse(0) { 0 }.toInt() and 0xff
        val second = start.getOrElse(1) { 0 }.toInt() and 0xff
        return when {
            text.startsWith("ftyp", 4) -> "m4a"
            text.startsWith("\u001aE\u00df\u00a3") -> "webm"
            text.startsWith("fLaC") -> "flac"
            text.startsWith("OggS") -> if ("OpusHead" in text) "opus" else "ogg"
            text.startsWith("RIFF") -> "wav"
            first == 0xff && second and 0xf6 == 0xf0 -> "aac"
            else -> "mp3"
        }
    }

    private const val MAX_BYTES = 200
}
