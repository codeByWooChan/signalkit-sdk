@file:OptIn(io.github.codebywoochan.signalkit.core.SignalKitTestingApi::class)

package io.github.codebywoochan.signalkit

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.Sha256Hasher
import io.github.codebywoochan.signalkit.rules.ConditionGroup
import io.github.codebywoochan.signalkit.rules.MatchCondition
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleDefinition
import io.github.codebywoochan.signalkit.rules.StoragePolicy
import io.github.codebywoochan.signalkit.storage.EventFilter
import io.github.codebywoochan.signalkit.storage.LifecycleLog
import io.github.codebywoochan.signalkit.storage.StoreConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Readiness, default-rule seeding races, failure reporting and retry.
 * Timing is controlled with gates rather than delays.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReadinessTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val approval = Rule(0, "default-approval", definition = RuleDefinition(condition = ConditionGroup(children = listOf(MatchCondition(value = "APPROVED")))))
    private fun sms(body: String) = (System.currentTimeMillis() - 60_000).let { RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, body, it, it) }

    @Before fun reset() = SignalKit.resetForTesting()
    @After fun after() = SignalKit.resetForTesting()

    private fun SignalKit.allow() { settings!!.setCollectionEnabled(true); settings!!.setSenderAllowed("1588-0000", true) }
    private fun initWith(cfg: StoreConfig, vararg rules: Rule) = SignalKit.initialize(ctx) { useStorage(cfg, Sha256Hasher); defaultRules(*rules) }

    @Test fun eventDuringDefaultRuleRegistrationWaitsAndIsStored() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        SignalKit.beforeInitForTesting = { gate.await() }
        assertEquals(SignalKitState.NOT_INITIALIZED, SignalKit.currentReadiness)
        val kit = initWith(StoreConfig(inMemory = true, settingsName = "r1"), approval)
        kit.allow()
        assertEquals(SignalKitState.INITIALIZING, kit.readiness.value)
        val pending = async(Dispatchers.Default) { kit.submit(sms("Card APPROVED 1,000 KRW")) }
        assertFalse(pending.isCompleted) // held until default rules are seeded
        gate.complete(Unit)
        assertEquals(listOf(IngestOutcome.STORED), withTimeout(5_000) { pending.await() })
        assertEquals(SignalKitState.READY, kit.awaitReady())
    }

    @Test fun submitImmediatelyAfterFirstInitializeIsStored() = runBlocking {
        val kit = initWith(StoreConfig(inMemory = true, settingsName = "r2"), approval)
        kit.allow()
        assertEquals(listOf(IngestOutcome.STORED), kit.submit(sms("Card APPROVED 2,000 KRW")))
        assertEquals(SignalKitState.READY, kit.readiness.value)
    }

    @Test fun invalidDefaultRuleMarksFailedAndEventsAreNotSilentlyDropped() = runBlocking {
        val bad = approval.copy(name = "bad", storagePolicy = StoragePolicy.ENCRYPTED) // rejected by RuleValidator
        val kit = initWith(StoreConfig(inMemory = true, settingsName = "r3"), approval, bad)
        assertEquals(SignalKitState.FAILED, kit.awaitReady())
        assertEquals("RuleValidationException", kit.initFailure)
        assertEquals(1, kit.store!!.recentLogsOf(LifecycleLog.INIT_FAILED).first().size)
        kit.allow()
        // FAILED does not drop signals; they are evaluated with the rules that were saved.
        assertEquals(listOf(IngestOutcome.STORED), kit.submit(sms("Card APPROVED 3,000 KRW")))
        assertEquals(SignalKitState.FAILED, kit.retryInitialization()) // the cause is still there
    }

    @Test fun failedInitCanBeRetried() = runBlocking {
        val attempts = AtomicInteger()
        SignalKit.beforeInitForTesting = { if (attempts.incrementAndGet() == 1) throw IllegalStateException("synthetic") }
        val kit = initWith(StoreConfig(inMemory = true, settingsName = "r4"), approval)
        assertEquals(SignalKitState.FAILED, kit.awaitReady())
        assertEquals("IllegalStateException", kit.initFailure)
        assertEquals(SignalKitState.READY, kit.retryInitialization())
        assertNull(kit.initFailure)
        assertEquals(1, kit.store!!.rules.allRules().count { it.name == "default-approval" })
    }

    @Test fun storageOpenFailureIsReportedNotReady() = runBlocking {
        // A database from a newer schema (e.g. after an app downgrade) has no migration path and must not be wiped.
        ctx.deleteDatabase("future-signals.db")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(ctx.getDatabasePath("future-signals.db"), null).use { it.version = 99 }
        val kit = initWith(StoreConfig(databaseName = "future-signals.db", settingsName = "r5"))
        assertEquals(SignalKitState.FAILED, kit.awaitReady())
        assertTrue(kit.initFailure!!.isNotEmpty())
        assertTrue(ctx.getDatabasePath("future-signals.db").exists())
    }

    @Test fun concurrentInitializeCreatesOneInstanceAndOneDefaultRule() = runBlocking {
        val start = CountDownLatch(1)
        val kits = (0 until 8).map {
            async(Dispatchers.Default) { start.await(); initWith(StoreConfig(inMemory = true, settingsName = "r6"), approval) }
        }
        start.countDown()
        val all = kits.awaitAll()
        assertEquals(1, all.toSet().size)
        assertEquals(SignalKitState.READY, all.first().awaitReady())
        assertEquals(1, all.first().store!!.rules.allRules().size)
    }

    @Test fun processRecreationKeepsSingleDefaultRuleAndUserEdits() = runBlocking {
        val cfg = StoreConfig(databaseName = "readiness-recreate.db", settingsName = "r7")
        ctx.deleteDatabase(cfg.databaseName)
        val k1 = initWith(cfg, approval)
        assertEquals(SignalKitState.READY, k1.awaitReady())
        val saved = k1.store!!.rules.allRules().single()
        k1.store!!.rules.save(saved.copy(enabled = false)) // user edit
        SignalKit.resetForTesting() // process restart
        val k2 = initWith(cfg, approval)
        assertEquals(SignalKitState.READY, k2.awaitReady())
        val rules = k2.store!!.rules.allRules()
        assertEquals(1, rules.size)
        assertFalse(rules.single().enabled) // user edit kept
    }

    @Test fun withoutStorageReadyImmediately() = runBlocking {
        val kit = SignalKit.initialize(ctx) { defaultRules(approval) } // ignored without storage
        assertEquals(SignalKitState.READY, kit.readiness.value)
        assertEquals(SignalKitState.READY, kit.awaitReady())
        assertEquals(SignalKitState.READY, kit.retryInitialization())
    }

    @Test fun otpViaKitReachesNeitherHostSinkNorStorageAndIsCounted() = runBlocking {
        val host = mutableListOf<String>()
        val kit = SignalKit.initialize(ctx) {
            useStorage(StoreConfig(inMemory = true, settingsName = "r8"), Sha256Hasher)
            addSink { host += it.body; IngestOutcome.STORED }
            defaultRules(approval)
        }
        kit.allow(); kit.awaitReady()
        assertEquals(listOf(IngestOutcome.FILTERED_SENSITIVE), kit.submit(sms("APPROVED 인증번호 000000")))
        assertTrue(host.isEmpty())
        assertEquals(0, kit.reader!!.listEvents(EventFilter(), 10).size)
        // Counted in the log with outcome and path only, no content.
        val logs = withTimeout(5_000) { kit.store!!.recentLogsOf(IngestOutcome.FILTERED_SENSITIVE.name).first { it.isNotEmpty() } }
        assertEquals(CollectionPath.SMS_REALTIME.name, logs.single().path)
    }

    @Test fun eventsDuringLongInitShareOneWaitBudgetAndAreDiagnosed() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        SignalKit.beforeInitForTesting = { gate.await() } // setup never finishes
        SignalKit.readyWaitMs = 300
        val kit = initWith(StoreConfig(inMemory = true, settingsName = "r9"), approval)
        kit.allow()
        val started = System.nanoTime()
        val outcomes = (1..3).map { kit.submit(sms("Card APPROVED $it KRW")) }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        // One shared 300 ms budget, not 300 ms per signal.
        assertTrue("elapsed=$elapsedMs", elapsedMs < 600)
        // Processed without default rules, and each one is logged rather than dropped.
        assertEquals(List(3) { listOf(IngestOutcome.NO_RULE_MATCH) }, outcomes)
        assertEquals(3, kit.store!!.recentLogsOf(LifecycleLog.NOT_READY_TIMEOUT).first().size)
        assertEquals(SignalKitState.INITIALIZING, kit.readiness.value)
        gate.complete(Unit)
        assertEquals(SignalKitState.READY, kit.awaitReady())
        assertEquals(listOf(IngestOutcome.STORED), kit.submit(sms("Card APPROVED 4 KRW")))
    }

    @Test fun disablingCollectionWhileWaitingWinsAndIsLogged() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        SignalKit.beforeInitForTesting = { gate.await() }
        val kit = initWith(StoreConfig(inMemory = true, settingsName = "r10"), approval)
        kit.allow()
        val pending = async(Dispatchers.Default) { kit.submit(sms("Card APPROVED 5 KRW")) }
        kit.setCollectionEnabled(false) // user turns collection off while the signal waits
        gate.complete(Unit)
        // Either the collector or the store (after waiting) re-checks the policy, so the latest choice wins.
        assertEquals(listOf(IngestOutcome.COLLECTION_DISABLED), withTimeout(5_000) { pending.await() })
        assertEquals(0, kit.reader!!.listEvents(EventFilter(), 10).size)
        withTimeout(5_000) { kit.store!!.recentLogsOf(IngestOutcome.COLLECTION_DISABLED.name).first { it.isNotEmpty() } }
        Unit
    }
}
