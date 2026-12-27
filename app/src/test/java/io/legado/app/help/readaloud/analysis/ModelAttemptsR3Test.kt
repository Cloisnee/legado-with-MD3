package io.legado.app.help.readaloud.analysis

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ModelAttemptsR3Test {
    @Test fun allInterleavingsDebitExactlyOneCounterAndNeverMultiplyTheTwoBudgets() = runTest {
        for (r in 1..3) for (v in 0..2) {
            for (mask in 0 until (1 shl (r + v))) {
                val failures = List(r + v) { if (mask and (1 shl it) == 0) FailureKind.RESPONSE else FailureKind.VALIDATION }
                val stop = (1..failures.size).first { n ->
                    val responses = failures.take(n).count { it == FailureKind.RESPONSE }
                    responses == r || n - responses == v + 1
                }
                for (success in listOf(false, true)) {
                    val ledger = ModelAttempts(r, v)
                    var calls = 0
                    val result = runCatching { ledger.run {
                        calls++
                        if (success && calls == stop) "done" else throw ModelFailure("test", failures[calls - 1])
                    } }
                    val charged = failures.take(if (success) stop - 1 else stop)
                    assertEquals(stop, calls); assertEquals(stop - 1, ledger.repeats)
                    assertEquals(charged.count { it == FailureKind.RESPONSE }, ledger.respFails)
                    assertEquals(charged.count { it == FailureKind.VALIDATION }, ledger.validFails)
                    if (success) assertEquals("done", result.getOrThrow())
                    else assertEquals(failures[stop - 1], (result.exceptionOrNull() as ModelFailure).kind)
                }
            }
            for (failure in listOf(ModelFailure("stop", FailureKind.TERMINAL), CancellationException("cancel"))) {
                val ledger = ModelAttempts(r, v)
                var calls = 0
                val result = runCatching { ledger.run<Unit> { calls++; throw failure } }
                assertSame(failure, result.exceptionOrNull()); assertEquals(1, calls)
                assertEquals(0, ledger.respFails + ledger.validFails + ledger.repeats)
            }
        }
    }
}
