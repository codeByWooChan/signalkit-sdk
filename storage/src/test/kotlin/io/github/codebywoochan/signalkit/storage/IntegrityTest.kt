package io.github.codebywoochan.signalkit.storage

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.EventType
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SenderNormalizer
import io.github.codebywoochan.signalkit.core.Sha256Hasher
import io.github.codebywoochan.signalkit.core.SourcePolicy
import io.github.codebywoochan.signalkit.core.SourceType
import io.github.codebywoochan.signalkit.rules.ConditionGroup
import io.github.codebywoochan.signalkit.rules.FieldSpec
import io.github.codebywoochan.signalkit.rules.FieldType
import io.github.codebywoochan.signalkit.rules.MatchCondition
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleDefinition
import io.github.codebywoochan.signalkit.rules.StoragePolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule as JRule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// All numbers, packages and message texts are synthetic.
private class Policy(
    var enabled: Boolean = true,
    var sms: Boolean = true,
    var push: Boolean = true,
) : SourcePolicy {
    override fun isCollectionEnabled() = enabled
    override fun isSourceEnabled(type: SourceType) = if (type == SourceType.SMS) sms else push
    override fun isPackageAllowed(packageName: String) = packageName == "com.example.pay"
    override fun isSenderAllowed(normalizedSender: String) = normalizedSender == "15880000" || normalizedSender == "01000000000"
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IntegrityTest {
    private lateinit var db: SignalDatabase
    private lateinit var store: SignalStore
    private val policy = Policy()
    private val now = 1_800_000_000_000L
    private val t = now - 24L * 60 * 60 * 1000

    @Before fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, SignalDatabase::class.java).build()
        store = SignalStore(context, db, policy, Sha256Hasher, clock = { now })
    }

    @After fun tearDown() = db.close()

    private fun sms(body: String, at: Long, path: CollectionPath = CollectionPath.SMS_REALTIME, sender: String = "15880000") =
        RawSignal(path, null, null, sender, null, body, at, now)

    private fun push(body: String, at: Long, key: String = "k1", path: CollectionPath = CollectionPath.PUSH_REALTIME) =
        RawSignal(path, "com.example.pay", "가상페이", null, "가상페이", body, at, now, 1, key)

    private suspend fun rule(word: String = "승인", policy: StoragePolicy = StoragePolicy.EXTRACTED_ONLY, fields: List<FieldSpec> = emptyList(), name: String = word) =
        store.rules.save(Rule(0, name, storagePolicy = policy, definition = RuleDefinition(
            condition = ConditionGroup(children = listOf(MatchCondition(value = word))), fields = fields)))

    private val amount = FieldSpec("금액", FieldType.INTEGER, pattern = "([0-9][0-9,]*)원")
    private fun count() = runBlocking { db.events().count() }

    @Test fun historyWithDateSentZeroFallsBackToReceivedTimeAndIsFlaggedNotDropped() = runBlocking {
        rule()
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 1,000원", t)))           // real time: SMSC timestamp
        // The history query reports date_sent = 0, so the received time (t + 2.5 s) is used and the
        // whole-second key differs.
        val r = store.pipeline.accept(sms("승인 1,000원", t + 2_500, CollectionPath.SMS_HISTORY), RunOptions(explicitUserAction = true))
        assertEquals(IngestOutcome.STORED, r)
        val list = store.listEvents(EventFilter(), 10)
        assertEquals(2, list.size)
        val history = list.first { it.path == CollectionPath.SMS_HISTORY }
        assertNotNull("should be flagged as a duplicate suspect", history.duplicateSuspectOf)
    }

    @Test fun sameSecondSameBodyIsTreatedAsOneKnownLimitation() = runBlocking {
        rule()
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 1,000원", t + 100)))
        assertEquals(IngestOutcome.DUPLICATE, store.pipeline.accept(sms("승인 1,000원", t + 900)))
        assertEquals(1, count())
    }

    @Test fun multipartRealtimeAndHistoryWholeBodyAreSameEvent() = runBlocking {
        rule()
        val realtime = listOf("[가상카드] 승인 ", "10,000원 가상상점").joinToString("") // joined the same way as SmsAssembler
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms(realtime, t + 400)))
        assertEquals(IngestOutcome.DUPLICATE,
            store.pipeline.accept(sms("[가상카드] 승인 10,000원 가상상점", t, CollectionPath.SMS_HISTORY), RunOptions(explicitUserAction = true)))
    }

    @Test fun countryCodeDifferencesNormalizeToSameSender() = runBlocking {
        rule()
        val a = SenderNormalizer.normalize("+82 10-0000-0000")
        val b = SenderNormalizer.normalize("010-0000-0000")
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 1원", t, sender = a)))
        assertEquals(IngestOutcome.DUPLICATE, store.pipeline.accept(sms("승인 1원", t, CollectionPath.SMS_HISTORY, sender = b), RunOptions(explicitUserAction = true)))
    }

    @Test fun repeatedImportIsIdempotent() = runBlocking {
        val r = rule()
        val opt = RunOptions(setOf(r.id), true)
        repeat(3) { round ->
            (0 until 20).forEach { i ->
                val o = store.pipeline.accept(sms("승인 ${i}원", t + i * 60_000L, CollectionPath.SMS_HISTORY), opt)
                assertEquals(if (round == 0) IngestOutcome.STORED else IngestOutcome.DUPLICATE, o)
            }
        }
        assertEquals(20, count())
    }

    @Test fun updatedNotificationLinksPreviousEvent() = runBlocking {
        rule()
        store.pipeline.accept(push("승인 1,000원", t))
        store.pipeline.accept(push("승인 1,000원 (완료)", t + 1000))
        val latest = store.listEvents(EventFilter(), 1).single()
        assertEquals(EventType.UPDATED, latest.eventType)
        val d = store.detail(latest.id)!!
        assertNotNull(d.previous)
        assertEquals(1, d.sameNotification.size)
    }

    @Test fun sameContentWithNewNotificationKeyIsSuspectNotDropped() = runBlocking {
        rule()
        store.pipeline.accept(push("승인 1,000원", t, key = "k1"))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(push("승인 1,000원", t + 30_000, key = "k2")))
        assertEquals(2, count())
        assertNotNull(store.listEvents(EventFilter(), 1).single().duplicateSuspectOf)
        // Same amount under a new key 10 minutes later is not a suspect (e.g. two consecutive payments).
        store.pipeline.accept(push("승인 1,000원", t + 600_000, key = "k3"))
        assertNull(store.listEvents(EventFilter(), 1).single().duplicateSuspectOf)
    }

    @Test fun concurrentSameSignalStoredOnce() = runBlocking {
        rule()
        val results = (0 until 40).map { i ->
            async(Dispatchers.IO) {
                // The same message arrives concurrently, half via real time and half via history import.
                if (i % 2 == 0) store.pipeline.accept(sms("승인 7,000원", t))
                else store.pipeline.accept(sms("승인 7,000원", t, CollectionPath.SMS_HISTORY), RunOptions(explicitUserAction = true))
            }
        }.awaitAll()
        assertEquals(1, results.count { it == IngestOutcome.STORED })
        assertEquals(39, results.count { it == IngestOutcome.DUPLICATE })
        assertEquals(1, count())
    }

    @Test fun concurrentDistinctSignalsAllStored() = runBlocking {
        rule()
        (0 until 100).map { i -> async(Dispatchers.IO) { store.pipeline.accept(sms("승인 ${i}원", t + i * 1000L)) } }.awaitAll()
        assertEquals(100, count())
    }

    @Test fun ruleVersionHistoryKeptAndFieldsNotOverwrittenByLaterVersion() = runBlocking {
        val v1 = rule(fields = listOf(amount))
        store.pipeline.accept(sms("승인 1,000원", t))
        val v2 = store.rules.save(v1.copy(definition = v1.definition.copy(fields = listOf(FieldSpec("금액", FieldType.STRING, pattern = "(승인)")))))
        assertEquals(2, v2.version)
        // Reprocessing: the event is a duplicate and keeps the value extracted by v1.
        assertEquals(IngestOutcome.DUPLICATE, store.pipeline.accept(sms("승인 1,000원", t)))
        val e = store.listEvents(EventFilter(), 1).single()
        assertEquals("1000", e.fields.single().value)
        val d = store.detail(e.id)!!
        assertEquals(1, d.matches.single().ruleVersion)
        assertEquals("(승인)", store.rules.version(v1.id, 2)!!.rule.definition.fields.single().pattern)
        assertEquals("([0-9][0-9,]*)원", store.rules.version(v1.id, 1)!!.rule.definition.fields.single().pattern)
        // History survives rule deletion.
        store.rules.delete(v1.id)
        assertNotNull(store.rules.version(v1.id, 1))
    }

    @Test fun restoreOldVersionCreatesNewVersion() = runBlocking {
        val v1 = rule("승인")
        store.rules.save(v1.copy(definition = v1.definition.copy(condition = ConditionGroup(children = listOf(MatchCondition(value = "입금"))))))
        val restored = store.rules.restore(v1.id, 1)!!
        assertEquals(3, restored.version)
        assertEquals("승인", (restored.definition.condition.children.single() as MatchCondition).value)
    }

    @Test fun duplicateRuleIsDisabledCopy() = runBlocking {
        val r = rule()
        val copy = store.rules.duplicate(r.id)!!
        assertTrue(copy.id != r.id)
        assertEquals(false, copy.enabled)
        assertEquals("승인 (copy)", copy.name)
    }

    @Test fun disabledRuleFieldsNeverStoredEvenWhenAnotherRuleStores() = runBlocking {
        rule("승인", StoragePolicy.EXTRACTED_ONLY, name = "저장 규칙")
        rule("승인", StoragePolicy.DISABLED, fields = listOf(FieldSpec("비밀필드", pattern = "(승인)")), name = "저장 안 함 규칙")
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 1원", t)))
        val e = store.listEvents(EventFilter(), 1).single()
        assertEquals(listOf("저장 규칙"), e.ruleNames)
        assertTrue(e.fields.isEmpty())
    }

    @Test fun maskedWinsOverExtractedOnlyAndExtractedOnlyStoresNoBody() = runBlocking {
        rule("승인", StoragePolicy.EXTRACTED_ONLY, name = "a")
        rule("승인", StoragePolicy.MASKED, name = "b")
        store.pipeline.accept(sms("승인 1원 문의 010-0000-0000", t))
        assertEquals("승인 1원 문의 ***-****-****", store.listEvents(EventFilter(), 1).single().maskedBody)
    }

    @Test fun userSensitiveKeywordsApplyImmediately() = runBlocking {
        rule()
        store.setSensitiveKeywords(setOf("가상보안"))
        assertEquals(IngestOutcome.FILTERED_SENSITIVE, store.pipeline.accept(sms("승인 가상보안 안내", t)))
        store.setSensitiveKeywords(emptySet())
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 가상보안 안내", t)))
    }

    @Test fun sourceSwitchOffBlocksRealtimeButNotExplicitImport() = runBlocking {
        val r = rule()
        policy.sms = false
        assertEquals(IngestOutcome.COLLECTION_DISABLED, store.pipeline.accept(sms("승인 1원", t)))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(push("승인 1원", t)))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 1원", t, CollectionPath.SMS_HISTORY), RunOptions(setOf(r.id), true)))
    }

    @Test fun numericRangeSearch() = runBlocking {
        rule(fields = listOf(amount))
        listOf(500, 5_000, 50_000, 500_000).forEachIndexed { i, a -> store.pipeline.accept(sms("승인 ${a}원", t + i * 60_000L)) }
        assertEquals(2, store.listEvents(EventFilter(fieldName = "금액", minNumber = 1_000.0, maxNumber = 100_000.0), 10).size)
        assertEquals(1, store.listEvents(EventFilter(minNumber = 100_000.0), 10).size)
        assertEquals(1, store.listEvents(EventFilter(maxNumber = 500.0), 10).size)
    }

    @Test fun rangeDelete() = runBlocking {
        rule()
        (0 until 5).forEach { store.pipeline.accept(sms("승인 ${it}원", t + it * 60_000L)) }
        assertEquals(2, store.countInRange(t + 60_000, t + 180_000))
        assertEquals(2, store.deleteInRange(t + 60_000, t + 180_000))
        assertEquals(3, count())
    }

    /**
     * Messages imported today can be months old, so an event-time range doesn't reach them.
     * Deleting by stored time does.
     */
    @Test fun storedRangeDeleteRemovesImportedEventsByImportTime() = runBlocking {
        rule()
        val day = 86_400_000L
        store.pipeline.accept(sms("승인 1원", t))                                                              // real time
        store.pipeline.accept(sms("승인 2원", t - 60 * day, CollectionPath.SMS_HISTORY), RunOptions(explicitUserAction = true))  // two-month-old message imported today
        store.pipeline.accept(sms("승인 3원", t - 50 * day, CollectionPath.SMS_HISTORY), RunOptions(explicitUserAction = true))
        val todayStart = now - (now % day)
        assertEquals(1, store.countInRange(todayStart - day, now + day))              // by event time: only the real-time one
        assertEquals(3, store.countStoredInRange(todayStart - day, now + day))        // by stored time: all three
        assertEquals(3, store.deleteStoredInRange(todayStart - day, now + day))
        assertEquals(0, count())
    }

    @Test fun importCheckpointOnlyAdvancesOnCompletionWithOverlap() = runBlocking {
        assertNull(store.importResumeFrom())
        store.markImportCompleted(t)
        store.markImportCompleted(t - 1000) // must not move backwards
        assertEquals(t - SignalStore.IMPORT_OVERLAP_MS, store.importResumeFrom())
    }

    @Test fun dailyStatsAndRuleStats() = runBlocking {
        val r = rule()
        store.pipeline.accept(sms("승인 1원", t))
        store.pipeline.accept(push("승인 2원", t))
        val days = store.daily(7, java.time.ZoneOffset.UTC).first()
        assertEquals(2, days.sumOf { it.count })
        assertEquals(setOf("SMS", "PUSH"), days.map { it.sourceType }.toSet())
        val stats = store.rules.observeStats(0).first()
        assertEquals(2, stats.single { it.ruleId == r.id }.today)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MigrationTest {
    @get:JRule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), SignalDatabase::class.java)

    @Test fun migrate1To2KeepsDataAndBackfills() {
        helper.createDatabase("mig.db", 1).apply {
            execSQL("INSERT INTO collection_rules (id, name, enabled, version, storage_policy, definition_json, format_version, created_at, updated_at) VALUES (1, '가상 규칙', 1, 3, 'EXTRACTED_ONLY', '{}', 1, 10, 20)")
            execSQL("INSERT INTO events (id, event_id, source_type, path, source_package, application_name, sender, event_time, received_at, notification_id, notification_key, event_type, dedup_key, content_hash, processing_status, schema_version, masked_body) VALUES (1, 'e1', 'SMS', 'SMS_REALTIME', NULL, NULL, '15880000', 100, 200, NULL, NULL, 'NEW', 'k', 'h', 'PENDING', 1, NULL)")
            execSQL("INSERT INTO event_rule_matches (event_row_id, rule_id, rule_version, matched_at) VALUES (1, 1, 3, 200)")
            close()
        }
        val db = helper.runMigrationsAndValidate("mig.db", 2, true, SignalDatabase.MIGRATION_1_2)
        db.query("SELECT stored_at, previous_event_row_id, duplicate_suspect_of FROM events WHERE id = 1").use {
            it.moveToFirst(); assertEquals(200, it.getLong(0)); assertTrue(it.isNull(1)); assertTrue(it.isNull(2))
        }
        db.query("SELECT version, name FROM rule_versions WHERE rule_id = 1").use {
            it.moveToFirst(); assertEquals(3, it.getInt(0)); assertEquals("가상 규칙", it.getString(1))
        }
        db.query("SELECT COUNT(*) FROM event_rule_matches").use { it.moveToFirst(); assertEquals(1, it.getInt(0)) }
    }
}
