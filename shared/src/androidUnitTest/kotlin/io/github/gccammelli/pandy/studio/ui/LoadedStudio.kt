package io.github.gccammelli.pandy.studio.ui

import android.os.Looper
import androidx.compose.ui.test.junit4.ComposeTestRule
import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.studio.Studio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.robolectric.Shadows.shadowOf
import kotlin.test.fail

/** The scope Studio gets in the app: its state only changes on the main thread. */
internal fun mainScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/** A Studio whose profiles have finished loading, on [printer] if one is given. Call it on the test's main thread. */
internal fun loadedStudio(host: Platform, printer: String? = null): Studio {
    val scope = mainScope()
    try {
        val studio = Studio(host, scope)
        val loading = studio.load(printer, preferRequested = printer != null)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!loading.isCompleted) {
            if (System.nanoTime() > deadline) fail("Studio did not load its profiles")
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        studio.loadError?.let { fail("Studio failed to load its profiles: $it") } // load() completes normally on failure
        return studio
    } catch (e: Throwable) {
        scope.cancel() // a Studio that is returned still needs its scope
        throw e
    }
}

/**
 * Waits for [condition] while work that comes back to the main thread from another one gets to run there: Compose's own
 * wait only moves its clock.
 */
internal fun ComposeTestRule.waitForMain(condition: () -> Boolean) = waitUntil(5000) { shadowOf(Looper.getMainLooper()).idle(); condition() }
