@file:OptIn(io.github.codebywoochan.signalkit.core.SignalKitTestingApi::class)

package io.github.codebywoochan.signalkit.collector

import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.core.SourcePolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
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

/** Delivery and concurrency scenarios (synthetic data). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConcurrencyTest {
    private val policy = object : SourcePolicy {
        override fun isCollectionEnabled() = true
        override fun isPackageAllowed(packageName: String) = true
        override fun isSenderAllowed(normalizedSender: String) = true
    }
    private fun sig(i: Int = 0) = RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, "가상 $i", 1000L + i, 2000L)

    @Before fun reset() = SignalCollector.resetForTesting()

    @Test fun sameSinkRegisteredTwiceRunsOnce() = runBlocking {
        SignalCollector.initialize(policy)
        val calls = AtomicInteger()
        val sink = SignalSink { calls.incrementAndGet(); IngestOutcome.STORED }
        SignalCollector.addSink(sink); SignalCollector.addSink(sink)
        assertEquals(1, SignalCollector.sinkCount)
        SignalCollector.submit(sig())
        assertEquals(1, calls.get())
    }

    @Test fun unregisterDuringProcessingStopsLaterSignalsOnly() = runBlocking {
        SignalCollector.initialize(policy)
        val calls = AtomicInteger()
        lateinit var reg: SinkRegistration
        reg = SignalCollector.addSink { calls.incrementAndGet(); reg.close(); IngestOutcome.STORED }
        SignalCollector.addSink { IngestOutcome.NO_RULE_MATCH }
        assertEquals(listOf(IngestOutcome.STORED, IngestOutcome.NO_RULE_MATCH), SignalCollector.submit(sig(1)))
        assertEquals(listOf(IngestOutcome.NO_RULE_MATCH), SignalCollector.submit(sig(2)))
        assertEquals(1, calls.get())
        assertEquals(1, SignalCollector.sinkCount)
    }

    @Test fun longDelayInOneSinkDelaysButDoesNotDropOthers() = runBlocking {
        SignalCollector.initialize(policy)
        val order = Collections.synchronizedList(mutableListOf<String>())
        SignalCollector.addSink { order += "slow-${it.body}"; delay(300); IngestOutcome.STORED }
        SignalCollector.addSink { order += "fast-${it.body}"; IngestOutcome.STORED }
        val t0 = System.nanoTime()
        listOf(async(Dispatchers.Default) { SignalCollector.submit(sig(1)) }, async(Dispatchers.Default) { SignalCollector.submit(sig(2)) }).awaitAll()
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(4, order.size)
        assertTrue("two slow sink calls should run serially (>= 600 ms), took ${ms}ms", ms >= 590)
        // All sinks finish one signal before the next signal starts.
        assertEquals(order[0].substringAfter('-'), order[1].substringAfter('-'))
    }

    @Test fun reentrantSubmitFromSinkDoesNotDeadlock() = runBlocking {
        SignalCollector.initialize(policy)
        val inner = CompletableDeferred<Unit>()
        SignalCollector.addSink { s ->
            if (s.body == "가상 1") {
                assertTrue(SignalCollector.submit(sig(2)).isEmpty()) // re-entrant: queued, returns immediately
            } else inner.complete(Unit)
            IngestOutcome.STORED
        }
        withTimeout(3_000) {
            SignalCollector.submit(sig(1))
            inner.await() // the queued signal is still processed
        }
    }

    @Test fun cancellationReleasesLock() = runBlocking {
        SignalCollector.initialize(policy)
        val started = CompletableDeferred<Unit>()
        SignalCollector.addSink { s -> if (s.body == "가상 1") { started.complete(Unit); delay(10_000) }; IngestOutcome.STORED }
        val job = launch(Dispatchers.Default) { SignalCollector.submit(sig(1)) }
        started.await(); job.cancel(); job.join()
        withTimeout(2_000) { assertEquals(listOf(IngestOutcome.STORED), SignalCollector.submit(sig(2))) }
    }

    @Test fun smsDeadlineCancelsSlowProcessingAndRecovers() = runBlocking {
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        SignalCollector.initialize(policy, object : CollectorEvents {
            override fun onDispatchFailed(at: Long, error: Throwable) { failures += error }
        })
        SignalCollector.addSink { s -> if (s.body == "가상 1") delay(5_000); IngestOutcome.STORED }
        assertFalse(SignalCollector.dispatchWithDeadline(listOf(sig(1)), 200))
        assertTrue(failures.single() is DeadlineExceededException)   // the overrun is reported
        assertTrue(SignalCollector.dispatchWithDeadline(listOf(sig(2), sig(3)), 2_000))
    }

    @Test fun initializeWhileSignalsArriveDoesNotCrash() = runBlocking {
        val stored = AtomicInteger()
        val senders = (0 until 50).map { i -> async(Dispatchers.Default) { SignalCollector.submit(sig(i)) } }
        SignalCollector.initialize(policy)
        SignalCollector.addSink { stored.incrementAndGet(); IngestOutcome.STORED }
        senders.awaitAll()
        // Signals before initialize are dropped and counted; later ones are processed.
        assertEquals(50L, stored.get() + SignalCollector.droppedCount)
    }

    @Test fun sharedFlowOverflowDropsOldestButKeepsLatest() = runBlocking {
        SignalCollector.initialize(policy)
        SignalCollector.addSink { IngestOutcome.STORED }
        val got = Collections.synchronizedList(mutableListOf<String>())
        val gate = CompletableDeferred<Unit>()
        val collector = launch(Dispatchers.Default) {
            SignalCollector.signals.collect { got += it.signal.body; gate.await() } // slow observer stalled on the first event
        }
        while (subscribers() < 1) yield()
        repeat(200) { SignalCollector.submit(sig(it)) }
        gate.complete(Unit)
        withTimeout(3_000) { while (got.lastOrNull() != "가상 199") delay(10) }
        collector.cancel()
        assertTrue("events beyond the 64-event buffer should be dropped, received ${got.size}", got.size < 200)
    }

    @Test fun serialProcessingThroughput() = runBlocking {
        SignalCollector.initialize(policy)
        SignalCollector.addSink { IngestOutcome.STORED }
        SignalCollector.addSink { IngestOutcome.NO_RULE_MATCH }
        val n = 2_000
        val t0 = System.nanoTime()
        (0 until n).map { i -> async(Dispatchers.Default) { SignalCollector.submit(sig(i)) } }.awaitAll()
        val perSec = n / ((System.nanoTime() - t0) / 1e9)
        println("Serial throughput with two trivial sinks: %.0f signals/s".format(perSec))
        assertTrue("serialization overhead too high: $perSec signals/s", perSec > 500)
    }

    private fun subscribers(): Int {
        val f = SignalCollector::class.java.getDeclaredField("_signals").apply { isAccessible = true }
        return (f.get(SignalCollector) as kotlinx.coroutines.flow.MutableSharedFlow<*>).subscriptionCount.value
    }
}
