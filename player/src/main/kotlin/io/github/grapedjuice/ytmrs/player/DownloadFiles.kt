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
import okhttp3.Request
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException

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
 * picked. The files are the listener's: nothing here ever deletes one.
 */
class DownloadFiles internal constructor(context: Context, private val services: YtmServices) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val prefs by lazy { prefsOf(app) }
    private val _state = MutableStateFlow(SavedFiles())
    val state: StateFlow<SavedFiles> = _state.asStateFlow()

    init {
        scope.launch { show() }
    }

    /** Turns it on, into the folder [tree] picked in Android's picker. */
    fun saveTo(tree: Uri) {
        scope.launch {
            val old = folder(app)
            try {
                app.contentResolver.takePersistableUriPermission(tree, FOLDER_ACCESS)
            } catch (_: SecurityException) {
                prefs.edit { putBoolean(FAILED, true) }
                show()
                return@launch
            }
            if (old != tree.toString()) letGoOfFolder(app, old, keptBy = Backups.folder(app))
            prefs.edit {
                putBoolean(ON, true).putString(FOLDER, tree.toString()).remove(FAILED)
                putString(FOLDER_NAME, BackupFolder(app, tree).shownName())
            }
            show()
        }
    }

    fun setOn(on: Boolean) {
        _state.value = _state.value.copy(on = on)
        scope.launch {
            prefs.edit { putBoolean(ON, on) }
            show()
        }
    }

    /**
     * Saves the finished download [id] as a file, on the thread it was downloaded on. What goes wrong is
     * said in Settings: the song is downloaded either way. What Smart downloads fetched is left
     * out, as it comes and goes by itself and the files would pile up. Once [cancelled], it stops and
     * leaves nothing behind: a download that goes on later is saved then.
     */
    internal fun save(id: String, cancelled: () -> Boolean) {
        val tree = folder(app)?.takeIf { prefs.getBoolean(ON, false) } ?: return
        val d = services.offline.index[id]?.takeIf { it.size > 0 && !it.auto } ?: return
        val failed = try {
            write(d, BackupFolder(app, Uri.parse(tree)), cancelled)
            false
        } catch (e: Exception) {
            if (cancelled()) return
            Log.w(TAG, "a download could not be saved as a file: ${(e.cause ?: e).javaClass.simpleName}")
            true
        }
        prefs.edit { putBoolean(FAILED, failed) }
        show()
    }

    private fun write(d: Downloaded, folder: BackupFolder, cancelled: () -> Boolean) {
        // What is heard: a music video kept as its song is that song.
        val track = d.song ?: d.track
        val plain = M4aFile.of(d.size, tagsOf(track, cover(track))) { at, n -> read(d.id, at, n) }
        val name = DownloadNames.of(track, DownloadNames.ending(read(d.id, 0, minOf(d.size, 64).toInt())))
        // One at a time: what another left half written is told by its name.
        synchronized(this) {
            folder.save(name, plain?.size ?: d.size) { out ->
                fun copy(at: Long, n: Long) = pieces(d.id, at, n) { b, count ->
                    if (cancelled()) throw InterruptedIOException()
                    out.write(b, 0, count)
                }
                if (plain == null) {
                    copy(0, d.size)
                } else {
                    out.write(plain.head)
                    for (p in plain.audio) copy(p.at, p.length)
                }
            }
        }
    }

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

    private fun show() {
        val folder = folder(app)?.let { prefs.getString(FOLDER_NAME, null).orEmpty() }
        _state.value = SavedFiles(prefs.getBoolean(ON, false) && folder != null, folder, prefs.getBoolean(FAILED, false))
    }

    internal companion object {
        private const val TAG = "aeri"
        private const val ON = "on"
        private const val FOLDER = "folder"
        private const val FOLDER_NAME = "folderName"
        private const val FAILED = "failed"
        private const val COVER_PX = 544
        private const val MAX_COVER = 5L shl 20

        private fun prefsOf(app: Context) = app.getSharedPreferences("download_files", Context.MODE_PRIVATE)

        /** The folder picked, on or not. */
        fun folder(app: Context): String? = prefsOf(app).getString(FOLDER, null)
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
