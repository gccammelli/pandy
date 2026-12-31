package io.github.gccammelli.pandy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PhoneExchangeGateTest {
    @Test fun overlappingRequestsAreRejectedAndCancellationAllowsRetry() = runTest {
        val gate = PhoneExchangeGate()
        val waiting = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) { gate.run("SLICE_V1") { waiting.await() } }
        assertFailsWith<ApiException> { gate.run("SLICE_V1") { "second" } }
        first.cancelAndJoin()
        assertEquals("retry", gate.run("SLICE_V1") { "retry" })
        assertFailsWith<IllegalStateException> { gate.run("SLICE_V1") { error("failed") } }
        assertEquals("next", gate.run("SLICE_V1") { "next" })
    }

    @Test fun theQuestionWhatTheSlicerCanDoWaitsForItsTurn() = runTest {
        val gate = PhoneExchangeGate()
        for (running in listOf("CAPABILITIES_V1", "SLICE_V1")) {
            val busy = CompletableDeferred<Unit>()
            val first = launch(start = CoroutineStart.UNDISPATCHED) { gate.run(running) { busy.await() } }
            var answered = false
            val question = launch(start = CoroutineStart.UNDISPATCHED) { gate.run("CAPABILITIES_V1") { answered = true } }
            val givenUp = launch(start = CoroutineStart.UNDISPATCHED) { gate.run("CAPABILITIES_V1") { error("asked although cancelled") } }
            givenUp.cancelAndJoin()
            assertEquals(false, answered, running)
            busy.complete(Unit); first.join(); question.join()
            assertEquals(true, answered, running)
        }
        assertEquals("free", gate.run("SLICE_V1") { "free" })
    }
}
