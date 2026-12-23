package io.github.gccammelli.pandy

import android.os.Looper
import androidx.compose.runtime.snapshots.ObserverHandle
import androidx.compose.runtime.snapshots.Snapshot
import org.junit.rules.ExternalResource
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Fails a screen test in which Compose state changed off the main thread.
 *
 * Such a change asks Android's Choreographer for a frame. If that happens while Robolectric resets between two tests,
 * the Choreographer waits forever for a frame that was thrown away, and the next test to launch an activity fails with a
 * NullPointerException in ActivityController.windowFocusChanged, whatever that test is about.
 */
class MainThreadStateRule : ExternalResource() {
    private val offMain = ConcurrentLinkedQueue<Throwable>()
    private var observer: ObserverHandle? = null

    override fun before() {
        observer = Snapshot.registerGlobalWriteObserver {
            if (Looper.myLooper() != Looper.getMainLooper()) offMain += Throwable("Compose state changed on ${Thread.currentThread().name}")
        }
    }

    override fun after() {
        observer?.dispose()
        offMain.firstOrNull()?.let { throw AssertionError("Compose state must only change on the main thread", it) }
    }
}
