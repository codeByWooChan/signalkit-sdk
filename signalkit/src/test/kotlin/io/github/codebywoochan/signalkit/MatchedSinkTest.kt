@file:OptIn(io.github.codebywoochan.signalkit.core.SignalKitTestingApi::class)

package io.github.codebywoochan.signalkit

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.KeyHasher
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.Sha256Hasher
import io.github.codebywoochan.signalkit.rules.ConditionGroup
import io.github.codebywoochan.signalkit.rules.FieldSpec
import io.github.codebywoochan.signalkit.rules.FieldType
import io.github.codebywoochan.signalkit.rules.MatchCondition
import io.github.codebywoochan.signalkit.rules.MatchedEvent
import io.github.codebywoochan.signalkit.rules.MatchedSignalSink
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleDefinition
import io.github.codebywoochan.signalkit.storage.EventFilter
import io.github.codebywoochan.signalkit.storage.RunOptions
import io.github.codebywoochan.signalkit.storage.StoreConfig
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/** Synthetic inbox: two approvals and one OTP from the allowed sender, one approval from another sender. */
class HistoryProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor =
        MatrixCursor(arrayOf("_id", "address", "body", "date", "date_sent")).apply {
            addRow(arrayOf<Any?>(1L, "1588-0000", "Card APPROVED 1,000 KRW at Cafe", 1_000L, 900L))
            addRow(arrayOf<Any?>(2L, "1588-0000", "인증번호 000000", 2_000L, 1_900L))
            addRow(arrayOf<Any?>(3L, "010-0000-0000", "Card APPROVED 9,000 KRW at Shop", 3_000L, 2_900L))
            addRow(arrayOf<Any?>(4L, "1588-0000", "Card APPROVED 2,000 KRW at Bakery", 4_000L, 3_900L))
        }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}

/** addMatchedSink and MatchedSignalSink, mostly without the SDK store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MatchedSinkTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val t = System.currentTimeMillis() - 60_000
    private val approval = Rule(7, "approval", definition = RuleDefinition(
        condition = ConditionGroup(children = listOf(MatchCondition(value = "APPROVED"))),
        fields = listOf(FieldSpec("amount", FieldType.INTEGER, pattern = "([0-9][0-9,]*) KRW"), FieldSpec("merchant", pattern = "at ([A-Za-z]+)"))))
    private fun sms(body: String, sender: String = "15880000") = RawSignal(CollectionPath.SMS_REALTIME, null, null, sender, null, body, t, t)

    /** Stands in for a host database with a UNIQUE dedupKey column. */
    private class LedgerDb {
        val rows = linkedMapOf<String, Pair<String, String>>()   // dedupKey -> (amount, merchant)
        fun upsert(e: MatchedEvent) { val m = e.matches.single(); rows.putIfAbsent(e.dedupKey, m.field("amount")!!.text to m.field("merchant")!!.text) }
    }

    @Before fun reset() = SignalKit.resetForTesting()
    @After fun after() = SignalKit.resetForTesting()
    private fun SignalKit.allow() { settings!!.setCollectionEnabled(true); settings!!.setSenderAllowed("1588-0000", true) }

    @Test fun builderMatchedSinkWithoutSdkStorage() = runBlocking {
        val db = LedgerDb()
        val kit = SignalKit.initialize(ctx) { addMatchedSink(listOf(approval), hasher = Sha256Hasher) { db.upsert(it) } }
        kit.allow()
        assertNull(kit.store)
        assertEquals(listOf(IngestOutcome.STORED), kit.submit(sms("Card APPROVED 4,500 KRW at Bakery")))
        assertEquals(listOf(IngestOutcome.NO_RULE_MATCH), kit.submit(sms("Parcel shipped")))
        assertEquals(listOf(IngestOutcome.FILTERED_SENSITIVE), kit.submit(sms("APPROVED 인증번호 000000")))
        assertEquals(listOf(IngestOutcome.NOT_ALLOWED), kit.submit(sms("Card APPROVED 9 KRW at X", sender = "0100000000")))
        assertEquals(listOf("4500" to "Bakery"), db.rows.values.toList())
    }

    @Test fun rawSinkAndMatchedSinkTogetherAndHandlerErrorIsIsolated() = runBlocking {
        val raw = Collections.synchronizedList(mutableListOf<String>())
        val matched = Collections.synchronizedList(mutableListOf<MatchedEvent>())
        val kit = SignalKit.initialize(ctx) {
            addSink { raw += it.sourceType.name; IngestOutcome.STORED }
            addMatchedSink(listOf(approval), hasher = Sha256Hasher) { error("host db down") }
            addMatchedSink(listOf(approval), hasher = Sha256Hasher) { matched += it }
        }
        kit.allow()
        assertEquals(listOf(IngestOutcome.STORED, IngestOutcome.FAILED, IngestOutcome.STORED), kit.submit(sms("Card APPROVED 1,000 KRW at Cafe")))
        assertEquals(listOf(IngestOutcome.STORED, IngestOutcome.NO_RULE_MATCH, IngestOutcome.NO_RULE_MATCH), kit.submit(sms("Hello")))
        assertEquals(2, raw.size) // the raw sink sees every signal, matched or not
        assertEquals(1, matched.size)
    }

    @Test fun unregisterAndReRegister() = runBlocking {
        val got = mutableListOf<MatchedEvent>()
        val kit = SignalKit.initialize(ctx)
        kit.allow()
        val reg = kit.addMatchedSink(listOf(approval), hasher = Sha256Hasher) { got += it }
        kit.submit(sms("Card APPROVED 1 KRW at A")); reg.close()
        kit.submit(sms("Card APPROVED 2 KRW at B"))
        val reg2 = kit.addMatchedSink(listOf(approval), hasher = Sha256Hasher) { got += it }
        assertTrue(reg2.isActive)
        kit.submit(sms("Card APPROVED 3 KRW at C"))
        assertEquals(listOf("1", "3"), got.map { it.matches.single().field("amount")!!.text })
    }

    @Test fun sameSinkForRealtimeAndHistoryWithOwnStoreDedup() = runBlocking {
        Robolectric.setupContentProvider(HistoryProvider::class.java, "sms")
        val db = LedgerDb()
        val ledger = MatchedSignalSink(listOf(approval), Sha256Hasher) { db.upsert(it) }
        val kit = SignalKit.initialize(ctx)
        kit.allow()
        kit.addSink(ledger)
        val r = kit.readHistory(0, Long.MAX_VALUE, includeMms = false) { batch -> batch.forEach { ledger.accept(it) } }
        assertEquals(1, r.skippedSensitive); assertEquals(1, r.skippedBySender)
        assertEquals(listOf("1000" to "Cafe", "2000" to "Bakery"), db.rows.values.toList())
        // The same message arriving in real time (same sent time and body) is deduplicated by the host store.
        kit.submit(RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, "Card APPROVED 1,000 KRW at Cafe", 900L, 5_000L))
        assertEquals(2, db.rows.size)
    }

    @Test fun matchedSinkAlongsideSdkStorageUsesSameDedupKeyHasher() = runBlocking {
        val got = mutableListOf<MatchedEvent>()
        val kit = SignalKit.initialize(ctx) {
            useStorage(StoreConfig(inMemory = true, settingsName = "ms"), Sha256Hasher)
            defaultRules(approval.copy(id = 0))
            addMatchedSink(listOf(approval)) { got += it } // no hasher: falls back to the store's (Sha256Hasher here)
        }
        kit.allow(); kit.awaitReady()
        assertEquals(listOf(IngestOutcome.STORED, IngestOutcome.STORED), kit.submit(sms("Card APPROVED 5 KRW at Z")))
        assertEquals(1, kit.reader!!.listEvents(EventFilter(), 10).size)
        assertEquals(1, got.size)
        assertFalse(got.single().toString().contains("Card APPROVED"))   // toString never exposes the body
    }

    @Test fun historyImportRunsWithRealtimeOffAndStoresNothingByItself() = runBlocking {
        Robolectric.setupContentProvider(HistoryProvider::class.java, "sms")
        val kit = SignalKit.initialize(ctx) {
            useStorage(StoreConfig(inMemory = true, settingsName = "hist"), Sha256Hasher)
            defaultRules(approval.copy(id = 0))
        }
        kit.awaitReady()
        kit.settings!!.setSenderAllowed("1588-0000", true)   // realtime collection stays off
        assertFalse(kit.settings!!.isCollectionEnabled())
        assertEquals(listOf(IngestOutcome.COLLECTION_DISABLED), kit.submit(sms("Card APPROVED 1,000 KRW at Cafe")))

        val got = mutableListOf<RawSignal>()
        val r = kit.readHistory(0, Long.MAX_VALUE, includeMms = false) { got += it }
        assertEquals(listOf("Card APPROVED 1,000 KRW at Cafe", "Card APPROVED 2,000 KRW at Bakery"), got.map { it.body })
        assertTrue(got.all { it.path == CollectionPath.SMS_HISTORY })
        assertEquals(1, r.skippedBySender)
        assertEquals(1, r.skippedSensitive)
        assertEquals(0, kit.reader!!.listEvents(EventFilter(), 10).size)   // reading alone stores nothing

        got.forEach { kit.store!!.accept(it, RunOptions(explicitUserAction = true)) }   // storing is a separate step
        assertEquals(2, kit.reader!!.listEvents(EventFilter(), 10).size)
    }

    @Test fun dedupKeyMatchesAcrossRealtimeHistoryAndStorageOnlyWithTheSameHasher() = runBlocking {
        val realtime = sms("Card APPROVED 1,000 KRW at Cafe")
        val history = RawSignal(CollectionPath.SMS_HISTORY, null, null, "15880000", null, realtime.body, t, t + 60_000)
        // Stand-in for KeystoreHmacHasher (AndroidKeyStore is not available on the JVM).
        val keyed = KeyHasher { Sha256Hasher.hash("device-secret|$it") }

        val key = MatchedSignalSink(listOf(approval), keyed) {}.evaluate(realtime)!!.dedupKey
        assertEquals(key, MatchedSignalSink(listOf(approval), keyed) {}.evaluate(history)!!.dedupKey)
        // Mixing hashers (e.g. the sink's default Sha256Hasher and a Keystore HMAC) yields different keys.
        assertNotEquals(key, MatchedSignalSink(listOf(approval)) {}.evaluate(history)!!.dedupKey)

        val kit = SignalKit.initialize(ctx) {
            useStorage(StoreConfig(inMemory = true, settingsName = "keys"), keyed)
            defaultRules(approval.copy(id = 0))
        }
        kit.allow(); kit.awaitReady()
        assertEquals(listOf(IngestOutcome.STORED), kit.submit(realtime))
        assertEquals(key, kit.reader!!.listEvents(EventFilter(), 10).single().deduplicationKey)
        assertEquals(IngestOutcome.DUPLICATE, kit.store!!.accept(history, RunOptions(explicitUserAction = true)))
    }

    @Test fun messageMatchingTwoRulesGivesOneRowPerRuleAndRedeliveryAddsNothing() = runBlocking {
        val cafe = Rule(8, "cafe", definition = RuleDefinition(condition = ConditionGroup(children = listOf(MatchCondition(value = "Cafe")))))
        val rows = linkedMapOf<String, String>()   // UNIQUE "dedupKey#ruleId" -> rule name, as in a host table
        val sink = MatchedSignalSink(listOf(approval, cafe), Sha256Hasher) { e ->
            e.matches.forEach { m -> rows.putIfAbsent("${e.dedupKey}#${m.ruleId}", m.ruleName) }
        }
        val msg = sms("Card APPROVED 1,000 KRW at Cafe")
        sink.accept(msg)
        sink.accept(msg)
        sink.accept(RawSignal(CollectionPath.SMS_HISTORY, null, null, "15880000", null, msg.body, t, t + 60_000))
        assertEquals(listOf("approval", "cafe"), rows.values.toList())
    }
}
