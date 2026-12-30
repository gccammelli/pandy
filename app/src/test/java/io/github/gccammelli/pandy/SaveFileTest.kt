package io.github.gccammelli.pandy

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CancellationException
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Android 9 and older ask where to save a file: however that ends, whoever asked hears of it, and the next file can be saved. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SaveFileTest {
    private val activity = Robolectric.buildActivity(MainActivity::class.java).create().start().get()
    private val ends = mutableListOf<Throwable?>()

    private fun save() = activity.saveFile("pack.zip", "application/zip", byteArrayOf(1, 2, 3)) { ends += it }
    private fun answer(code: Int, uri: Uri?) = shadowOf(activity).run {
        val asked = nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, asked.action); assertEquals("pack.zip", asked.getStringExtra(Intent.EXTRA_TITLE))
        receiveResult(asked, code, uri?.let { Intent().setData(it) })
    }
    private fun ended(times: Int): Throwable? {
        val until = System.nanoTime() + 5_000_000_000L
        while (ends.size < times && System.nanoTime() < until) { shadowOf(activity.mainLooper).idle(); Thread.sleep(5) }
        assertEquals(times, ends.size); return ends.last()
    }

    @Test fun leavingTheSaveScreenIsToldAndTheNextFileCanBeSaved() {
        save(); save(); assertTrue("Another download" in ended(1)!!.message!!)
        answer(Activity.RESULT_CANCELED, null); assertIs<CancellationException>(ended(2))
        val written = ByteArrayOutputStream(); val uri = Uri.parse("content://test/pack.zip")
        shadowOf(activity.contentResolver).registerOutputStream(uri, written)
        save(); answer(Activity.RESULT_OK, uri); assertNull(ended(3)); assertContentEquals(byteArrayOf(1, 2, 3), written.toByteArray())
    }

    @Test fun aPhoneWithoutASaveScreenSaysSoEveryTime() {
        shadowOf(activity.application).checkActivities(true)
        save(); assertIs<ActivityNotFoundException>(ended(1))
        save(); assertIs<ActivityNotFoundException>(ended(2))
    }
}
