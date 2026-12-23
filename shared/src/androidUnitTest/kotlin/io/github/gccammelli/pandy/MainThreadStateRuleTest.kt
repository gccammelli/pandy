package io.github.gccammelli.pandy

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.concurrent.thread
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainThreadStateRuleTest {
    private val state = mutableStateOf(0)

    private fun underRule(body: () -> Unit) = MainThreadStateRule().apply(object : Statement() {
        override fun evaluate() = body()
    }, Description.EMPTY).evaluate()

    @Test fun changesOnTheMainThreadPass() = underRule {
        state.value++
        Snapshot.withMutableSnapshot { state.value++ }
    }

    @Test fun aChangeOnAnotherThreadFails() {
        assertFailsWith<AssertionError> { underRule { thread { state.value++ }.join() } }
    }

    @Test fun aSnapshotAppliedOnAnotherThreadFails() {
        assertFailsWith<AssertionError> { underRule { thread { Snapshot.withMutableSnapshot { state.value++ } }.join() } }
    }

    @Test fun anotherThreadPassingOnMainThreadChangesPasses() = underRule {
        state.value++
        thread { Snapshot.sendApplyNotifications() }.join()
    }
}
