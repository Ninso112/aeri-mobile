package io.github.grapedjuice.ytmrs.screens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import coil3.ColorImage
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.SuccessResult
import io.github.grapedjuice.ytmrs.R
import io.github.grapedjuice.ytmrs.ui.CoverChange
import io.github.grapedjuice.ytmrs.ui.EditAsk
import io.github.grapedjuice.ytmrs.ui.EditPlaylistSheet
import io.github.grapedjuice.ytmrs.ui.LocalUi
import io.github.grapedjuice.ytmrs.ui.PlaylistCover
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** A picture of your own for a playlist, on the Edit playlist sheet. */
@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = PHONE)
class PlaylistCoverTest : OfflineScreens() {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Red, green and blue next to one another, each a third of the width. */
    private fun stripes(w: Int, h: Int, colors: List<Int> = listOf(Color.RED, Color.GREEN, Color.BLUE)): Bitmap =
        Bitmap.createBitmap(IntArray(w * h) { colors[(it % w) * 3 / w] }, w, h, Bitmap.Config.ARGB_8888)

    private fun size(jpeg: ByteArray) = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)

    private fun near(want: Int, got: Int) {
        val off = listOf(Color.red(want) - Color.red(got), Color.green(want) - Color.green(got), Color.blue(want) - Color.blue(got)).maxOf { kotlin.math.abs(it) }
        assertTrue("${Integer.toHexString(got)} is not ${Integer.toHexString(want)}", off < 12)
    }

    @Test
    fun aCoverIsTheMiddleSquareAndNotLargerThanNeeded() {
        val small = size(PlaylistCover.jpeg(stripes(300, 100)))
        assertEquals(100 to 100, small.width to small.height)
        for (x in listOf(4, 50, 95)) near(Color.GREEN, small.getPixel(x, 50))
        val large = size(PlaylistCover.jpeg(stripes(4500, 1500)))
        assertEquals(1200 to 1200, large.width to large.height)
        near(Color.GREEN, large.getPixel(600, 600))
    }

    @Test
    fun whatIsSeeThroughIsBlack() {
        val clear = Color.argb(0, 255, 255, 255)
        near(Color.BLACK, size(PlaylistCover.jpeg(stripes(60, 60, listOf(clear, clear, clear)))).getPixel(30, 30))
    }

    @Test
    fun aFileThatIsNoPictureIsNone() {
        // The app's own loader, in place of the one that answers everything.
        SingletonImageLoader.setUnsafe(ImageLoader(context))
        val good = File(context.cacheDir, "good.png").apply { outputStream().use { stripes(90, 30).compress(Bitmap.CompressFormat.PNG, 100, it) } }
        val bad = File(context.cacheDir, "bad.png").apply { writeText("not a picture") }
        val read = runBlocking { PlaylistCover.read(context, Uri.fromFile(good)) }
        assertEquals(30, size(read!!).width)
        assertNull(runBlocking { PlaylistCover.read(context, Uri.fromFile(bad)) })
    }

    /** The system's picker, which answers at once: the first picture, then the second... */
    private fun picker() = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            private var n = 0

            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                dispatchResult(requestCode, Uri.parse("content://pictures/${++n}"))
            }
        }
    }

    @Test
    fun thePickedPictureIsSavedAndSoIsTakingItOff() {
        app(downloads = false)
        val saved = mutableListOf<CoverChange?>()
        val ask = EditAsk("Morning Commute", "", art("morning")) { _, _, _, cover -> saved += cover }
        show {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker()) { Column { EditPlaylistSheet(LocalUi.current, ask) } }
        }
        val save = screen.onNodeWithText(string(R.string.save))
        val remove = screen.onNodeWithText(string(R.string.edit_playlist_picture_remove))
        picture("edit_playlist_picture_aeri")
        save.performClick()
        assertNull("Nothing was changed", saved.single())
        screen.onNodeWithText(string(R.string.edit_playlist_picture_change)).performClick()
        settle()
        save.performClick()
        assertEquals(544, size((saved.last() as CoverChange.Set).jpeg).width)
        remove.performClick()
        settle()
        remove.assertDoesNotExist()
        save.performClick()
        assertSame(CoverChange.Remove, saved.last())
    }

    /** A large picture, or one from the cloud, takes a while. */
    @Test
    fun nothingIsSavedBeforeThePictureIsReadAndTheLastChoiceStays() {
        app(downloads = false)
        val read = mapOf("content://pictures/1" to CompletableDeferred<Unit>(), "content://pictures/2" to CompletableDeferred(), "content://pictures/3" to CompletableDeferred())
        val slow = Interceptor { chain ->
            val at = chain.request.data.toString()
            // Not the same size, to tell them apart; one that is no longer wanted may still arrive.
            read[at]?.let { withContext(NonCancellable) { it.await() } }
            val side = 100 * (at.last().digitToIntOrNull() ?: 5)
            SuccessResult(ColorImage(Color.RED, side, side), chain.request, DataSource.DISK)
        }
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).components { add(slow) }.build())
        val saved = mutableListOf<CoverChange?>()
        val ask = EditAsk("Morning Commute", "", art("morning")) { _, _, _, cover -> saved += cover }
        show {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker()) { Column { EditPlaylistSheet(LocalUi.current, ask) } }
        }
        val save = screen.onNodeWithText(string(R.string.save))
        val change = screen.onNodeWithText(string(R.string.edit_playlist_picture_change))
        val remove = screen.onNodeWithContentDescription(string(R.string.edit_playlist_picture_remove_label))
        val loading = screen.onNodeWithContentDescription(string(R.string.loading))
        loading.assertDoesNotExist()

        change.performClick()
        settle()
        loading.assertExists()
        save.assertIsNotEnabled()
        picture("edit_playlist_picture_loading_aeri")
        remove.performClick()
        settle()
        loading.assertDoesNotExist()
        read.getValue("content://pictures/1").complete(Unit)
        settle()
        save.performClick()
        assertSame("The picture came back", CoverChange.Remove, saved.last())

        // The second is still read as the third is picked.
        change.performClick()
        settle()
        change.performClick()
        settle()
        read.getValue("content://pictures/3").complete(Unit)
        until("The picture was not read") { settle(); !there(loading) }
        read.getValue("content://pictures/2").complete(Unit)
        settle()
        save.assertIsEnabled().performClick()
        assertEquals(300, size((saved.last() as CoverChange.Set).jpeg).width)
    }

    private fun there(node: SemanticsNodeInteraction) = runCatching { node.assertExists() }.isSuccess
}
