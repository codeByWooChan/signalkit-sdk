@file:OptIn(io.github.codebywoochan.signalkit.core.SignalKitTestingApi::class)

package io.github.codebywoochan.signalkit.collector

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.core.SourcePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** Multiple sinks and observers, and initialization (synthetic data). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SignalCollectorTest {
    private val policy = object : SourcePolicy {
        override fun isCollectionEnabled() = true
        override fun isPackageAllowed(packageName: String) = true
        override fun isSenderAllowed(normalizedSender: String) = true
    }
    private fun sig(i: Int = 0) = RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, "가상 $i", 1000L + i, 2000L)

    @Before fun reset() = SignalCollector.resetForTesting()

    @Test fun multipleSinksReceiveInRegistrationOrder() = runBlocking {
        val order = Collections.synchronizedList(mutableListOf<String>())
        SignalCollector.initialize(policy)
        SignalCollector.addSink { order += "A"; IngestOutcome.STORED }
        SignalCollector.addSink { order += "B"; IngestOutcome.NO_RULE_MATCH }
        assertEquals(listOf(IngestOutcome.STORED, IngestOutcome.NO_RULE_MATCH), SignalCollector.submit(sig()))
        assertEquals(listOf("A", "B"), order)
    }

    @Test fun failingSinkDoesNotAffectOthers() = runBlocking {
        val failures = AtomicInteger()
        SignalCollector.initialize(policy, object : CollectorEvents { override fun onDispatchFailed(at: Long, error: Throwable) { failures.incrementAndGet() } })
        val second = AtomicInteger()
        SignalCollector.addSink { throw IllegalStateException("synthetic failure") }
        SignalCollector.addSink { second.incrementAndGet(); IngestOutcome.STORED }
        assertEquals(listOf(IngestOutcome.FAILED, IngestOutcome.STORED), SignalCollector.submit(sig()))
        assertEquals(1, second.get()); assertEquals(1, failures.get())
        // Collection keeps going with the next signal.
        assertEquals(IngestOutcome.STORED, SignalCollector.submit(sig(1))[1])
    }

    @Test fun sinkRegistrationCanBeClosed() = runBlocking {
        SignalCollector.initialize(policy)
        val calls = AtomicInteger()
        val reg = SignalCollector.addSink { calls.incrementAndGet(); IngestOutcome.STORED }
        SignalCollector.submit(sig(1)); reg.close(); SignalCollector.submit(sig(2))
        assertEquals(1, calls.get()); assertEquals(0, SignalCollector.sinkCount)
    }

    @Test fun observersReceiveSignalsWithOutcomes() = runBlocking {
        SignalCollector.initialize(policy)
        SignalCollector.addSink { IngestOutcome.STORED }
        val a = async { SignalCollector.signals.first() }
        val b = async { SignalCollector.signals.first() }
        while (SignalCollector.signals.subscriptionCount() < 2) yield()
        SignalCollector.submit(sig())
        assertEquals(listOf(IngestOutcome.STORED), a.await().outcomes)
        assertEquals(listOf(IngestOutcome.STORED), b.await().outcomes)
    }

    @Test fun observerOnlyWithoutSinkStillReceives() = runBlocking {
        SignalCollector.initialize(policy)
        val got = async { SignalCollector.signals.first() }
        while (SignalCollector.signals.subscriptionCount() < 1) yield()
        SignalCollector.submit(sig())
        assertTrue(got.await().outcomes.isEmpty())
        assertEquals(0L, SignalCollector.droppedCount)
    }

    @Test fun noSinkAndNoObserverIsCountedAsDropped() = runBlocking {
        SignalCollector.initialize(policy)
        assertTrue(SignalCollector.submit(sig()).isEmpty())
        assertEquals(1L, SignalCollector.droppedCount)
    }

    @Test fun signalsBeforeInitializeAreDropped() = runBlocking {
        assertEquals(CollectorState.NOT_INITIALIZED, SignalCollector.state.value)
        assertTrue(SignalCollector.submit(sig()).isEmpty())
        assertEquals(1L, SignalCollector.droppedCount)
        SignalCollector.initialize(policy)
        SignalCollector.addSink { IngestOutcome.STORED }
        assertEquals(listOf(IngestOutcome.STORED), SignalCollector.submit(sig()))
    }

    @Test fun duplicateInitializeKeepsSinks() = runBlocking {
        assertTrue(SignalCollector.initialize(policy))
        SignalCollector.addSink { IngestOutcome.STORED }
        assertFalse(SignalCollector.initialize(policy))
        assertEquals(1, SignalCollector.sinkCount)
        assertEquals(CollectorState.READY, SignalCollector.state.value)
    }

    @Test fun processRecreationRequiresReinitialize() = runBlocking {
        SignalCollector.initialize(policy); SignalCollector.addSink { IngestOutcome.STORED }
        SignalCollector.resetForTesting() // process death, then a new process
        assertFalse(SignalCollector.isInitialized)
        SignalCollector.initialize(policy); SignalCollector.addSink { IngestOutcome.STORED } // Application.onCreate runs again
        assertEquals(listOf(IngestOutcome.STORED), SignalCollector.submit(sig()))
    }

    @Test fun slowObserverDoesNotBlockCollection() = runBlocking {
        SignalCollector.initialize(policy)
        val stored = AtomicInteger()
        SignalCollector.addSink { stored.incrementAndGet(); IngestOutcome.STORED }
        val slow = launch(Dispatchers.Default) { SignalCollector.signals.collect { delay(1_000) } }
        while (SignalCollector.signals.subscriptionCount() < 1) yield()
        withTimeout(5_000) { repeat(300) { SignalCollector.submit(sig(it)) } } // not blocked even past the 64-event buffer
        assertEquals(300, stored.get())
        slow.cancel()
    }

    @Test fun concurrentSubmitsAreProcessedSerially() = runBlocking {
        SignalCollector.initialize(policy)
        val inside = AtomicInteger(); val maxInside = AtomicInteger()
        SignalCollector.addSink(SignalSink {
            val n = inside.incrementAndGet(); maxInside.accumulateAndGet(n) { a, b -> maxOf(a, b) }
            delay(1); inside.decrementAndGet(); IngestOutcome.STORED
        })
        (0 until 50).map { i -> async(Dispatchers.Default) { SignalCollector.submit(sig(i)) } }.awaitAll()
        assertEquals(1, maxInside.get())
    }
}

private suspend fun kotlinx.coroutines.flow.SharedFlow<*>.subscriptionCount(): Int =
    (SignalCollector.signals as? kotlinx.coroutines.flow.MutableSharedFlow<*>)?.subscriptionCount?.value
        ?: subscriptionCountViaReflection()

private fun subscriptionCountViaReflection(): Int {
    val f = SignalCollector::class.java.getDeclaredField("_signals").apply { isAccessible = true }
    return (f.get(SignalCollector) as kotlinx.coroutines.flow.MutableSharedFlow<*>).subscriptionCount.value
}
