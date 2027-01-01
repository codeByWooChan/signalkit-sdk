@file:OptIn(io.github.codebywoochan.signalkit.core.SignalKitTestingApi::class)

package io.github.codebywoochan.signalkit.samples

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.Sha256Hasher
import io.github.codebywoochan.signalkit.rules.RuleEngine
import io.github.codebywoochan.signalkit.SignalKit
import io.github.codebywoochan.signalkit.storage.StoreConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Runs the sample code against synthetic messages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExamplesTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun sms(body: String) = RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, body, System.currentTimeMillis(), System.currentTimeMillis())

    @Before @After fun reset() = SignalKit.resetForTesting()

    @Test fun ruleEngineOnly() {
        assertEquals(12300L, extractAmount("Card APPROVED 12,300 KRW"))
    }

    @Test fun ownStorageSink() = runBlocking {
        val sink = MyLedgerSink(RuleEngine(), listOf(cardApprovalRule()))
        val kit = SignalKit.initialize(ctx) { addSink(sink) }
        allowSources() // sinks receive nothing until collection is on and the source is allowed
        assertEquals(listOf(IngestOutcome.STORED), kit.submit(sms("Card APPROVED 4,500 KRW")))
        assertEquals(listOf(IngestOutcome.NO_RULE_MATCH), kit.submit(sms("Parcel shipped")))
        assertEquals(listOf("card-approval" to "4500"), sink.saved)
    }

    @Test fun sdkStorageRuleAndKeywordSearch() = runBlocking {
        SignalKit.initialize(ctx) { useStorage(StoreConfig(inMemory = true, settingsName = "ex"), Sha256Hasher) }
        allowSources()
        assertTrue(registerRule() != null)
        assertEquals(IngestOutcome.STORED, SignalKit.get().submit(sms("Card APPROVED 7,000 KRW at Bookshop")).single())
        assertEquals(1, searchKeyword("7000").size)
        assertTrue(permissionSummary(ctx).contains("missing="))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsagePatternsTest {
    private val ctx: android.content.Context get() = ApplicationProvider.getApplicationContext()
    private val t = System.currentTimeMillis() - 60_000
    private fun push(body: String) = RawSignal(CollectionPath.PUSH_REALTIME, "com.example.pay", "Example Pay", null, "Example Pay", body, t, t, 1, "k$body")
    private fun sms(body: String) = RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, body, t, t)
    private class MemoryLedger : LedgerStore {
        val rows = linkedMapOf<String, LedgerEntry>()
        override suspend fun upsert(entry: LedgerEntry) { rows.putIfAbsent(entry.dedupKey, entry) }
    }

    @Before fun reset() = SignalKit.resetForTesting()
    @After fun after() = SignalKit.resetForTesting()

    @Test fun rawSinkSeesOnlyGatePassingSignals() = runBlocking {
        val raw = RawCounterSink()
        val kit = SignalKit.initialize(ctx) { addSink(raw) }
        allowSources()
        kit.submit(sms("Card APPROVED 1 KRW")); kit.submit(push("Hello")); kit.submit(sms("verification code 000000"))
        assertEquals(1, raw.sms); assertEquals(1, raw.push)
    }

    @Test fun ledgerGetsOnlyMatchesAsValues() = runBlocking {
        val ledger = MemoryLedger()
        val kit = SignalKit.initialize(ctx) {
            addMatchedSink(listOf(cardApprovalRule()), hasher = io.github.codebywoochan.signalkit.core.Sha256Hasher) { e -> e.toLedgerEntries().forEach { ledger.upsert(it) } }
        }
        allowSources()
        kit.submit(sms("Card APPROVED 4,500 KRW")); kit.submit(push("Card APPROVED 7,000 KRW")); kit.submit(sms("Parcel shipped"))
        assertEquals(listOf(4500L, 7000L), ledger.rows.values.map { it.amount })
        assertEquals(listOf("SMS_REALTIME", "PUSH_REALTIME"), ledger.rows.values.map { it.source })
    }
}
