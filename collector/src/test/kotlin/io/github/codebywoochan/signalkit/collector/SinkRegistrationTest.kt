@file:OptIn(io.github.codebywoochan.signalkit.core.SignalKitTestingApi::class)

package io.github.codebywoochan.signalkit.collector

import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.core.SourcePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

/** Duplicate registration (rejected with an inactive handle), closing handles, slow sink reports and sinks that cancel themselves. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SinkRegistrationTest {
    private val policy = object : SourcePolicy {
        override fun isCollectionEnabled() = true
        override fun isPackageAllowed(packageName: String) = true
        override fun isSenderAllowed(normalizedSender: String) = true
    }
    private fun sig() = RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, "가상 승인", 1, 2)
    private val calls = AtomicInteger()
    private val mySink = SignalSink { calls.incrementAndGet(); IngestOutcome.STORED }

    @Before fun reset() { SignalCollector.resetForTesting(); SignalCollector.initialize(policy) }

    @Test fun duplicateRegistrationIsRejectedWithNoopHandle() = runBlocking {
        val first = SignalCollector.addSink(mySink)
        val second = SignalCollector.addSink(mySink)
        assertTrue(first.isActive); assertFalse(second.isActive)
        assertEquals(1, SignalCollector.sinkCount)
        SignalCollector.submit(sig())
        assertEquals(1, calls.get())
    }

    @Test fun closingSecondHandleKeepsFirstRegistration() = runBlocking {
        val first = SignalCollector.addSink(mySink)
        SignalCollector.addSink(mySink).close()
        assertTrue(first.isActive)
        assertEquals(1, SignalCollector.sinkCount)
        SignalCollector.submit(sig())
        assertEquals(1, calls.get())
    }

    @Test fun closingFirstHandleRemovesSink() = runBlocking {
        val first = SignalCollector.addSink(mySink)
        SignalCollector.addSink(mySink)
        first.close()
        assertFalse(first.isActive)
        assertEquals(0, SignalCollector.sinkCount)
    }

    @Test fun closeIsIdempotent() {
        val other = SignalCollector.addSink { IngestOutcome.NO_RULE_MATCH }
        val first = SignalCollector.addSink(mySink)
        first.close(); first.close(); first.close()
        assertEquals(1, SignalCollector.sinkCount)
        assertTrue(other.isActive)
    }

    @Test fun reRegisterAfterCloseAndStaleHandleDoesNotRemoveNewRegistration() = runBlocking {
        val old = SignalCollector.addSink(mySink)
        old.close()
        val fresh = SignalCollector.addSink(mySink)
        assertTrue(fresh.isActive)
        old.close()                       // stale handle
        assertTrue(fresh.isActive)
        SignalCollector.submit(sig())
        assertEquals(1, calls.get())
    }

    @Test fun concurrentRegisterAndUnregister() = runBlocking {
        val sinks = List(50) { i -> SignalSink { if (i < 0) IngestOutcome.FAILED else IngestOutcome.STORED } }   // capturing i makes each lambda a distinct instance
        withTimeout(10_000) {
            sinks.map { s -> async(Dispatchers.Default) {
                repeat(20) { SignalCollector.addSink(s).close(); SignalCollector.addSink(s); SignalCollector.addSink(s) }
            } }.awaitAll()
        }
        assertEquals(50, SignalCollector.sinkCount)   // each sink registered exactly once
    }

    @Test fun sinkCancellingItselfIsFailureAndLaterSinksStillRun() = runBlocking {
        val after = AtomicInteger()
        SignalCollector.addSink { withTimeout(10) { delay(5_000) }; IngestOutcome.STORED }  // cancelled by its own withTimeout
        SignalCollector.addSink { after.incrementAndGet(); IngestOutcome.STORED }
        assertEquals(listOf(IngestOutcome.FAILED, IngestOutcome.STORED), SignalCollector.submit(sig()))
        assertEquals(1, after.get())
    }

    @Test fun slowSinkIsReported() = runBlocking {
        val slow = Collections.synchronizedList(mutableListOf<String>())
        SignalCollector.initialize(policy, object : CollectorEvents {
            override fun onSlowSink(at: Long, sinkClass: String, durationMs: Long) { slow += sinkClass }
        })
        SignalCollector.slowSinkWarnMs = 50
        SignalCollector.addSink { delay(80); IngestOutcome.STORED }
        SignalCollector.addSink { IngestOutcome.STORED }
        SignalCollector.submit(sig())
        assertEquals(1, slow.size)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ThrowingListenerTest {
    private val policy = object : SourcePolicy {
        override fun isCollectionEnabled() = true
        override fun isPackageAllowed(packageName: String) = true
        override fun isSenderAllowed(normalizedSender: String) = true
    }

    @Before fun reset() = SignalCollector.resetForTesting()

    @Test fun throwingDispatchFailedListenerDoesNotSkipOtherSinks() = runBlocking {
        SignalCollector.initialize(policy, object : CollectorEvents {
            override fun onDispatchFailed(at: Long, error: Throwable) = error("host listener bug")
        })
        val after = AtomicInteger()
        SignalCollector.addSink { error("sink failure") }
        SignalCollector.addSink { after.incrementAndGet(); IngestOutcome.STORED }
        val outcomes = SignalCollector.submit(RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, "synthetic", 1, 2))
        assertEquals(listOf(IngestOutcome.FAILED, IngestOutcome.STORED), outcomes)
        assertEquals(1, after.get())
    }
}
