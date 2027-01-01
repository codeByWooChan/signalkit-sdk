package io.github.codebywoochan.signalkit.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.EventType
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.KeyHasher
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.Sha256Hasher
import io.github.codebywoochan.signalkit.core.SourcePolicy
import io.github.codebywoochan.signalkit.rules.ConditionGroup
import io.github.codebywoochan.signalkit.rules.FieldSpec
import io.github.codebywoochan.signalkit.rules.FieldType
import io.github.codebywoochan.signalkit.rules.MatchCondition
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleDefinition
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** Dedup edge cases, transient failures and diagnostic counts. All data is synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StabilityTest {
    private lateinit var db: SignalDatabase
    private lateinit var store: SignalStore
    private val now = 1_800_000_000_000L
    private val t = now - 3_600_000L
    private var hasher: KeyHasher = Sha256Hasher
    private val policy = object : SourcePolicy {
        override fun isCollectionEnabled() = true
        override fun isPackageAllowed(packageName: String) = true
        override fun isSenderAllowed(normalizedSender: String) = true
    }

    @Before fun setUp() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, SignalDatabase::class.java).build()
        store = SignalStore(ctx, db, policy, { hasher.hash(it) }, clock = { now })
        runBlocking {
            store.rules.save(Rule(0, "승인", definition = RuleDefinition(
                condition = ConditionGroup(children = listOf(MatchCondition(value = "승인"))),
                fields = listOf(FieldSpec("금액", FieldType.INTEGER, pattern = "([0-9][0-9,]*)원"),
                    FieldSpec("상점", pattern = "상점:(\\S+)")),
            )))
        }
    }

    @After fun tearDown() = db.close()

    private fun sms(body: String, at: Long) = RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, body, at, now)
    private fun push(body: String, at: Long, key: String, path: CollectionPath = CollectionPath.PUSH_REALTIME) =
        RawSignal(path, "com.example.msg", "가상메시지", null, "가상카드", body, at, now, 3, key)
    private suspend fun count() = db.events().count()

    @Test fun differentSmsInSameSecondAreBothStored() = runBlocking {
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 1,000원 상점:가", t + 100)))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 2,000원 상점:나", t + 200)))
        assertEquals(2, count())
    }

    @Test fun reusedNotificationKeyForNewPaymentIsKept() = runBlocking {
        // The app reposts a new payment under the same notification key with identical text.
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(push("승인 4,500원 상점:카페", t, "fixed")))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(push("승인 4,500원 상점:카페", t + 30 * 60_000, "fixed")))
        val events = store.listEvents(EventFilter(), 10)
        assertEquals(2, events.size)
        assertEquals(EventType.REPOSTED, events.first().eventType)
    }

    @Test fun messagingStyleAccumulationStoresEachMessageOnce() = runBlocking {
        // First post: one message.
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(push("승인 1,000원", t + 1_000, "conv#m1000")))
        // Update: the conversation notification now carries two messages, repeating the first.
        assertEquals(IngestOutcome.DUPLICATE, store.pipeline.accept(push("승인 1,000원", t + 1_000, "conv#m1000")))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(push("승인 1,000원", t + 2_000, "conv#m2000"))) // second payment of the same amount
        // Recovery after a listener reconnect delivers both again.
        assertEquals(IngestOutcome.DUPLICATE, store.pipeline.accept(push("승인 1,000원", t + 1_000, "conv#m1000", CollectionPath.PUSH_RECOVERY)))
        assertEquals(IngestOutcome.DUPLICATE, store.pipeline.accept(push("승인 1,000원", t + 2_000, "conv#m2000", CollectionPath.PUSH_RECOVERY)))
        assertEquals(2, count())
    }

    @Test fun transientFailureIsRetriedAndStored() = runBlocking {
        val calls = AtomicInteger()
        hasher = KeyHasher { if (calls.getAndIncrement() == 0) throw android.database.sqlite.SQLiteException("busy") else Sha256Hasher.hash(it) }
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 1,000원", t)))
        val s = store.diagnosticSummary(0).first()
        assertEquals(1, s.stored); assertEquals(1, s.retried); assertEquals(0, s.failed)
    }

    @Test fun persistentFailureEndsAsFailedAfterRetries() = runBlocking {
        hasher = KeyHasher { throw android.database.sqlite.SQLiteException("disk") }
        assertEquals(IngestOutcome.FAILED, store.pipeline.accept(sms("승인 1,000원", t)))
        assertEquals(0, count())
        val log = db.logs().observeRecent(1).first().single()
        assertEquals("FAILED", log.kind)
        assertTrue(log.detail!!.contains("attempts=3"))
        assertTrue("only the exception class name may be logged", !log.detail!!.contains("disk"))
    }

    @Test fun requiredFieldMissingIsDistinguishedFromNoMatch() = runBlocking {
        store.rules.save(Rule(0, "입금", definition = RuleDefinition(
            condition = ConditionGroup(children = listOf(MatchCondition(value = "입금"))),
            fields = listOf(FieldSpec("금액", FieldType.INTEGER, pattern = "([0-9][0-9,]*)원", required = true)),
        )))
        assertEquals(IngestOutcome.REQUIRED_FIELD_MISSING, store.pipeline.accept(sms("입금 안내", t)))
        assertEquals(IngestOutcome.NO_RULE_MATCH, store.pipeline.accept(sms("배송 안내", t + 5000)))
        val s = store.diagnosticSummary(0).first()
        assertEquals(1, s.requiredFieldMissing); assertEquals(1, s.noRuleMatch); assertEquals(2, s.received)
    }

    @Test fun summaryCountsPartialFieldsAndSuspects() = runBlocking {
        store.pipeline.accept(sms("승인 1,000원", t))                         // no 상점 (store) field in the body
        store.pipeline.accept(sms("승인 1,000원", t + 3_000).let {          // same sender and body 3 s later: duplicate suspect
            RawSignal(CollectionPath.SMS_HISTORY, null, null, it.sender, null, it.body, it.eventTime, now)
        }, RunOptions(explicitUserAction = true))
        store.pipeline.accept(sms("승인 1,000원", t))                         // exact duplicate
        val s = store.diagnosticSummary(0).first()
        assertEquals(2, s.stored); assertEquals(1, s.storedSuspect); assertEquals(1, s.duplicate)
        assertEquals(0, s.storedWithFieldErrors) // optional field with no regex match is absent, not an error
        assertTrue(s.lastStoredAt != null && s.lastReceivedAt != null)
    }

    @Test fun fieldConversionErrorIsCountedAsPartial() = runBlocking {
        store.rules.save(Rule(0, "날짜", definition = RuleDefinition(
            condition = ConditionGroup(children = listOf(MatchCondition(value = "일시"))),
            fields = listOf(FieldSpec("일시", FieldType.DATETIME, pattern = "일시 (\\S+)", dateFormat = "MM/dd")),
        )))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("일시 99/99 안내", t)))
        assertEquals(1, store.diagnosticSummary(0).first().storedWithFieldErrors)
    }
}
