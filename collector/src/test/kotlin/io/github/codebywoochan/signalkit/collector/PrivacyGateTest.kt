@file:OptIn(io.github.codebywoochan.signalkit.core.SignalKitTestingApi::class)

package io.github.codebywoochan.signalkit.collector

import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SensitiveContentDetector
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.core.SourcePolicy
import io.github.codebywoochan.signalkit.core.SourceType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/** The common privacy gate runs on every path before sinks and SharedFlow observers (synthetic data). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrivacyGateTest {
    private class Policy(
        var enabled: Boolean = true, var sms: Boolean = true, var push: Boolean = true,
        val senders: Set<String> = setOf("15880000"), val packages: Set<String> = setOf("com.example.pay"),
        val boom: Boolean = false,
    ) : SourcePolicy {
        override fun isCollectionEnabled() = if (boom) error("policy bug") else enabled
        override fun isSourceEnabled(type: SourceType) = if (type == SourceType.SMS) sms else push
        override fun isPackageAllowed(packageName: String) = packageName in packages
        override fun isSenderAllowed(normalizedSender: String) = normalizedSender in senders
    }
    private fun sms(body: String, sender: String = "15880000", path: CollectionPath = CollectionPath.SMS_REALTIME) =
        RawSignal(path, null, null, sender, null, body, 1_000, 2_000)
    private fun push(body: String, pkg: String = "com.example.pay", title: String? = "Example Pay") =
        RawSignal(CollectionPath.PUSH_REALTIME, pkg, "Example Pay", null, title, body, 1_000, 2_000, 1, "k")

    private val delivered = Collections.synchronizedList(mutableListOf<String>())
    private val filteredEvents = Collections.synchronizedList(mutableListOf<Pair<CollectionPath, IngestOutcome>>())
    private val events = object : CollectorEvents {
        override fun onSignalFiltered(at: Long, path: CollectionPath, outcome: IngestOutcome) { filteredEvents += path to outcome }
    }
    private val sink = SignalSink { delivered += it.body; IngestOutcome.STORED }

    @Before fun reset() = SignalCollector.resetForTesting()

    private fun init(p: SourcePolicy, detector: SensitiveContentDetector = SensitiveContentDetector()) {
        SignalCollector.initialize(p, events) { detector }
        SignalCollector.addSink(sink)
    }

    @Test fun otpNeverReachesCustomSinkViaSubmit() = runBlocking {
        init(Policy())
        listOf("Your verification code is 000000", "인증번호 [000000] 를 입력하세요", "비밀번호 변경 안내 000000").forEach {
            assertEquals(listOf(IngestOutcome.FILTERED_SENSITIVE), SignalCollector.submit(sms(it)))
        }
        assertTrue(delivered.isEmpty())
        assertEquals(3L, SignalCollector.filteredCount)
        assertEquals(List(3) { CollectionPath.SMS_REALTIME to IngestOutcome.FILTERED_SENSITIVE }, filteredEvents)
    }

    @Test fun otpNeverReachesSharedFlowObserver() = runBlocking {
        init(Policy())
        val ready = CompletableDeferred<Unit>()
        val first = async(Dispatchers.Default) {
            SignalCollector.signals.also { ready.complete(Unit) }.first()
        }
        ready.await(); while (subscribers() < 1) yield()
        SignalCollector.submit(sms("OTP 000000 for login"))
        SignalCollector.submit(sms("Card APPROVED 1,000 KRW"))
        val seen = withTimeout(3_000) { first.await() }
        assertEquals("Card APPROVED 1,000 KRW", seen.signal.body)   // the first observed event is not the OTP
    }

    @Test fun otpInPushTitleOrBodyIsFiltered() = runBlocking {
        init(Policy())
        assertEquals(listOf(IngestOutcome.FILTERED_SENSITIVE), SignalCollector.submit(push("000000", title = "인증번호")))
        assertEquals(listOf(IngestOutcome.FILTERED_SENSITIVE), SignalCollector.submit(push("Your OTP is 000000")))
        assertTrue(delivered.isEmpty())
    }

    @Test fun systemCallbackPathIsGatedToo() = runBlocking {
        init(Policy())
        // Internal paths used by the listener and the receiver
        assertEquals(listOf(IngestOutcome.FILTERED_SENSITIVE), SignalCollector.dispatchAndWait(push("인증번호 000000")))
        assertTrue(SignalCollector.dispatchWithDeadline(listOf(sms("보안코드 000000")), 2_000))
        assertTrue(delivered.isEmpty())
    }

    @Test fun disallowedSourcesAndDisabledCollectionAreNotDelivered() = runBlocking {
        val p = Policy()
        init(p)
        assertEquals(listOf(IngestOutcome.NOT_ALLOWED), SignalCollector.submit(sms("Card APPROVED", sender = "0100000000")))
        assertEquals(listOf(IngestOutcome.NOT_ALLOWED), SignalCollector.submit(push("Card APPROVED", pkg = "com.example.other")))
        assertEquals(listOf(IngestOutcome.NOT_ALLOWED), SignalCollector.submit(RawSignal(CollectionPath.SMS_REALTIME, null, null, null, null, "x", 1, 1)))
        p.sms = false
        assertEquals(listOf(IngestOutcome.COLLECTION_DISABLED), SignalCollector.submit(sms("Card APPROVED")))
        assertEquals(listOf(IngestOutcome.STORED), SignalCollector.submit(push("Card APPROVED")))
        p.enabled = false
        assertEquals(listOf(IngestOutcome.COLLECTION_DISABLED), SignalCollector.submit(push("Card APPROVED")))
        // History signals follow the same policy; the explicit-import exception exists only in storage's RunOptions.
        assertEquals(listOf(IngestOutcome.COLLECTION_DISABLED), SignalCollector.submit(sms("Card APPROVED", path = CollectionPath.SMS_HISTORY)))
        assertEquals(listOf("Card APPROVED"), delivered)
    }

    @Test fun historySignalsPassSameAllowAndSensitiveChecks() = runBlocking {
        init(Policy())
        assertEquals(listOf(IngestOutcome.NOT_ALLOWED), SignalCollector.submit(sms("Card APPROVED", sender = "0100000000", path = CollectionPath.SMS_HISTORY)))
        assertEquals(listOf(IngestOutcome.FILTERED_SENSITIVE), SignalCollector.submit(sms("인증번호 000000", path = CollectionPath.SMS_HISTORY)))
        assertEquals(listOf(IngestOutcome.STORED), SignalCollector.submit(sms("Card APPROVED", path = CollectionPath.SMS_HISTORY)))
        assertEquals(listOf("Card APPROVED"), delivered)
    }

    @Test fun hostSensitiveKeywordsApply() = runBlocking {
        init(Policy(), SensitiveContentDetector(listOf("가상보안")))
        assertEquals(listOf(IngestOutcome.FILTERED_SENSITIVE), SignalCollector.submit(sms("가상보안 안내 Card APPROVED")))
        assertTrue(delivered.isEmpty())
    }

    @Test fun brokenPolicyFailsClosed() = runBlocking {
        init(Policy(boom = true))
        assertEquals(listOf(IngestOutcome.FAILED), SignalCollector.submit(sms("Card APPROVED")))
        assertTrue(delivered.isEmpty())
    }

    private fun subscribers(): Int {
        val f = SignalCollector::class.java.getDeclaredField("_signals").apply { isAccessible = true }
        return (f.get(SignalCollector) as kotlinx.coroutines.flow.MutableSharedFlow<*>).subscriptionCount.value
    }
}
