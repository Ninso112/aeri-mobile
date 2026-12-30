package io.github.grapedjuice.ytmrs.player

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import io.github.grapedjuice.ytmrs.innertube.Link
import io.github.grapedjuice.ytmrs.innertube.Track
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Downloads saved as files, in a folder an app like Files has. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class DownloadFilesTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var phone: LinkedPhone
    private val offline get() = phone.services.offline
    private val files get() = phone.services.downloadFiles
    private val tree: Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "root")

    @Before
    fun start() {
        Folder.root = folder.root
        Folder.renames = true
        val info = ProviderInfo().apply {
            authority = AUTHORITY
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        val documents = Robolectric.buildContentProvider(Folder::class.java).create(info).get()
        Robolectric.buildContentProvider(Asked::class.java).create(info).get().of = documents
        phone = LinkedPhone(context)
        runBlocking { offline.index.loaded() }
    }

    @After
    fun stop() = phone.close()

    private fun turnOn() {
        files.saveTo(tree)
        until { files.state.value.on }
    }

    private fun until(what: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!what()) {
            check(System.nanoTime() < end) { "not in time: ${files.state.value}" }
            Thread.sleep(5)
        }
    }

    /** As if [data] had just been downloaded as [track]. */
    private fun downloaded(track: Track, data: ByteArray, song: Track? = null, auto: Boolean = false) {
        val source = CacheDataSource.Factory().setCache(offline.cache).setUpstreamDataSourceFactory { ByteArrayDataSource(data) }.createDataSource()
        CacheWriter(source, DataSpec.Builder().setUri(ChunkedDataSource.uriFor(track.id)).setKey(track.id).build(), null, null).cache()
        offline.index.add(track, null, 1, auto)
        offline.index.finish(track.id, "audio/mp4", data.size.toLong(), null, song = song)
    }

    private fun save(id: String, cancelled: () -> Boolean = { false }) = files.save(id, cancelled)

    private val saved get() = folder.root.list().orEmpty().sorted()

    @Test
    fun nothingIsSavedUntilItIsOn() {
        downloaded(SONG, AAC)
        save(SONG.id)
        assertEquals(emptyList(), saved)
        turnOn()
        assertEquals("Music", files.state.value.folder)
        save(SONG.id)
        assertEquals(listOf("Singer - Song.m4a"), saved)
        assertFalse(files.state.value.failed)
        files.setOn(false)
        until { !files.state.value.on }
        downloaded(SONG.copy(id = "ccccccccccc", title = "Later"), AAC)
        save("ccccccccccc")
        assertEquals(listOf("Singer - Song.m4a"), saved)
    }

    @Test
    fun aSongSavedAgainIsNotThereTwice() {
        turnOn()
        downloaded(SONG, AAC)
        save(SONG.id)
        save(SONG.id)
        assertEquals(listOf("Singer - Song.m4a"), saved)
        // Another song of the same name is.
        downloaded(SONG.copy(id = "bbbbbbbbbbb"), OTHER)
        save("bbbbbbbbbbb")
        save("bbbbbbbbbbb")
        assertEquals(listOf("Singer - Song (1).m4a", "Singer - Song.m4a"), saved)
    }

    @Test
    fun whatIsNotYouTubesAacIsSavedAsItIs() {
        turnOn()
        val opus = byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte()) + ByteArray(200_000) { it.toByte() }
        downloaded(SONG, opus)
        save(SONG.id)
        assertContentEquals(opus, File(folder.root, "Singer - Song.webm").readBytes())
    }

    @Test
    fun aVideoKeptAsItsSongIsThatSong() {
        turnOn()
        downloaded(SONG.copy(title = "Song (Official Video)"), AAC, song = SONG.copy(id = "bbbbbbbbbbb"))
        save(SONG.id)
        assertEquals(listOf("Singer - Song.m4a"), saved)
    }

    @Test
    fun smartDownloadsAreLeftOut() {
        turnOn()
        downloaded(SONG, AAC, auto = true)
        save(SONG.id)
        assertEquals(emptyList(), saved)
    }

    @Test
    fun aFolderThatIsGoneIsSaidAndTheNextSongThatWorksClearsIt() {
        turnOn()
        downloaded(SONG, AAC)
        Folder.root = null
        save(SONG.id)
        assertTrue(files.state.value.failed)
        Folder.root = folder.root
        save(SONG.id)
        assertFalse(files.state.value.failed)
        assertEquals(listOf("Singer - Song.m4a"), saved)
    }

    @Test
    fun aCancelledOneLeavesNothingAndIsNoFailure() {
        turnOn()
        downloaded(SONG, AAC)
        save(SONG.id) { true }
        assertEquals(emptyList(), saved)
        assertFalse(files.state.value.failed)
    }

    @Test
    fun aFolderThatCannotRenameGetsTheNameAtOnce() {
        Folder.renames = false
        turnOn()
        downloaded(SONG, AAC)
        save(SONG.id)
        assertEquals(listOf("Singer - Song.m4a"), saved)
    }

    @Test
    fun theFolderIsKeptWhileTheOtherOneNeedsIt() {
        fun held() = context.contentResolver.persistedUriPermissions.any { it.uri == tree }
        turnOn()
        assertTrue(held())
        letGoOfFolder(context, tree.toString(), keptBy = DownloadFiles.folder(context))
        assertTrue(held())
        letGoOfFolder(context, tree.toString(), keptBy = null)
        assertFalse(held())
    }

    /** Hands on to [of]. Robolectric asks a provider the way from before Android 8, which documents don't answer. */
    class Asked : ContentProvider() {
        lateinit var of: Folder

        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = of.query(uri, projection, Bundle(), null)
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = of.call(method, arg, extras)
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = of.openFile(uri, mode)
        override fun getType(uri: Uri): String? = of.getType(uri)
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    /** A folder on the disk behind Android's documents. */
    class Folder : DocumentsProvider() {
        override fun onCreate() = true

        private fun file(id: String): File = (root ?: throw FileNotFoundException("gone")).let { if (id == "root") it else File(it, id) }

        private fun MatrixCursor.add(id: String) = apply {
            val f = file(id)
            val flags = Document.FLAG_SUPPORTS_DELETE or if (renames) Document.FLAG_SUPPORTS_RENAME else 0
            newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_DISPLAY_NAME, if (id == "root") "Music" else f.name)
                .add(Document.COLUMN_SIZE, f.length()).add(Document.COLUMN_FLAGS, flags)
        }

        private fun cursor(columns: Array<out String>?) = MatrixCursor(columns ?: arrayOf(Document.COLUMN_DOCUMENT_ID))

        private fun free(name: String): String {
            val at = name.lastIndexOf('.')
            return generateSequence(0) { it + 1 }.map { if (it == 0) name else "${name.take(at)} ($it)${name.drop(at)}" }.first { !file(it).exists() }
        }

        override fun queryRoots(projection: Array<out String>?): Cursor = cursor(projection)

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor = cursor(projection).add(documentId)

        override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
            cursor(projection).apply { file(parentDocumentId).list().orEmpty().forEach { add(it) } }

        override fun isChildDocument(parentDocumentId: String, documentId: String) = true

        override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String = free(displayName).also { file(it).createNewFile() }

        override fun renameDocument(documentId: String, displayName: String): String = free(displayName).also { file(documentId).renameTo(file(it)) }

        override fun deleteDocument(documentId: String) {
            file(documentId).delete()
        }

        override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
            ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode))

        companion object {
            var root: File? = null
            var renames = true
        }
    }

    private companion object {
        const val AUTHORITY = "test.documents"
        val SONG = Track("aaaaaaaaaaa", "Song", listOf(Link("Singer", null)))
        val AAC = Fragmented.of(listOf(Fragmented.samples(100, 1)))
        val OTHER = Fragmented.of(listOf(Fragmented.samples(90, 2)))
    }
}
