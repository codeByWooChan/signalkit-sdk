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
import io.github.codebywoochan.signalkit.core.SourceType
import io.github.codebywoochan.signalkit.rules.ConditionGroup
import io.github.codebywoochan.signalkit.rules.FieldSpec
import io.github.codebywoochan.signalkit.rules.FieldType
import io.github.codebywoochan.signalkit.rules.GroupOperator
import io.github.codebywoochan.signalkit.rules.MatchCondition
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleDefinition
import io.github.codebywoochan.signalkit.rules.StoragePolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

// All numbers, packages and message texts are synthetic.
private class FakePolicy(
    var enabled: Boolean = true,
    val packages: MutableSet<String> = mutableSetOf("com.example.pay"),
    val senders: MutableSet<String> = mutableSetOf("15880000"),
) : SourcePolicy {
    override fun isCollectionEnabled() = enabled
    override fun isPackageAllowed(packageName: String) = packageName in packages
    override fun isSenderAllowed(normalizedSender: String) = normalizedSender in senders
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IngestPipelineTest {
    private lateinit var context: Context
    private lateinit var db: SignalDatabase
    private lateinit var store: SignalStore
    private val policy = FakePolicy()
    private var now = 1_800_000_000_000L
    private var hasher: KeyHasher = Sha256Hasher
    /** A base time well inside the default 365-day retention window. */
    private val t = now - 24L * 60 * 60 * 1000

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, SignalDatabase::class.java).allowMainThreadQueries().build()
        store = SignalStore(context, db, policy, { hasher.hash(it) }, clock = { now })
    }

    @After fun tearDown() = db.close()

    private fun sms(body: String, sentAt: Long = 1_799_000_000_000L, path: CollectionPath = CollectionPath.SMS_REALTIME, sender: String = "15880000") =
        RawSignal(path, null, null, sender, null, body, sentAt, now)

    private fun push(body: String, postTime: Long = 1_799_000_000_000L, key: String = "0|com.example.pay|7|null|10001",
                     path: CollectionPath = CollectionPath.PUSH_REALTIME, pkg: String = "com.example.pay") =
        RawSignal(path, pkg, "가상페이", null, "가상페이", body, postTime, now, 7, key)

    private suspend fun approvalRule(policy: StoragePolicy = StoragePolicy.EXTRACTED_ONLY, name: String = "카드 승인") = store.rules.save(
        Rule(0, name, storagePolicy = policy, definition = RuleDefinition(
            condition = ConditionGroup(GroupOperator.OR, listOf(MatchCondition(value = "승인"), MatchCondition(value = "결제"))),
            fields = listOf(FieldSpec("금액", FieldType.INTEGER, pattern = "([0-9][0-9,]*)원")),
        )),
    )

    private suspend fun eventCount() = db.events().count()

    @Test fun storesOnlyMatchedEventsWithoutRawBody() = runBlocking {
        approvalRule()
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("[가상카드] 승인 10,000원 가상상점")))
        assertEquals(IngestOutcome.NO_RULE_MATCH, store.pipeline.accept(sms("배송이 시작되었습니다", sentAt = 1)))
        val item = store.listEvents(EventFilter(), 10).single()
        assertNull(item.maskedBody)
        assertEquals(listOf("카드 승인"), item.ruleNames)
        assertEquals("10000", item.fields.single().value)
        assertEquals(io.github.codebywoochan.signalkit.core.ProcessingStatus.PENDING, item.processingStatus)
        // The body must not appear anywhere in the database; only hashes are stored.
        val dump = db.query("SELECT * FROM events", null).use { c ->
            c.moveToFirst(); (0 until c.columnCount).joinToString("|") { c.getString(it) ?: "" }
        }
        assertFalse(dump.contains("가상상점"))
    }

    @Test fun preFiltersRunBeforeRules() = runBlocking {
        approvalRule()
        assertEquals(IngestOutcome.FILTERED_SENSITIVE, store.pipeline.accept(sms("[가상카드] 결제 인증번호 000000 1,000원")))
        assertEquals(IngestOutcome.NOT_ALLOWED, store.pipeline.accept(sms("승인 1,000원", sender = "01000000000")))
        assertEquals(IngestOutcome.NOT_ALLOWED, store.pipeline.accept(push("결제 1,000원", pkg = "com.example.other")))
        policy.enabled = false
        assertEquals(IngestOutcome.COLLECTION_DISABLED, store.pipeline.accept(sms("승인 1,000원")))
        assertEquals(0, eventCount())
        val today = db.logs().countsSince(0).associate { it.kind to it.count }
        assertEquals(1, today["FILTERED_SENSITIVE"])
        assertEquals(2, today["NOT_ALLOWED"])
    }

    @Test fun samePhysicalSmsViaRealtimeAndHistoryStoredOnce() = runBlocking {
        approvalRule()
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 10,000원", sentAt = 1_799_000_000_123)))
        // History import: date_sent truncated to whole seconds still maps to the same event.
        assertEquals(IngestOutcome.DUPLICATE, store.pipeline.accept(sms("승인 10,000원", sentAt = 1_799_000_000_000, path = CollectionPath.SMS_HISTORY)))
        assertEquals(IngestOutcome.DUPLICATE, store.pipeline.accept(sms("승인 10,000원", sentAt = 1_799_000_000_123)))
        assertEquals(1, eventCount())
    }

    @Test fun sameAmountConsecutivePaymentsKeptSeparately() = runBlocking {
        approvalRule()
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 4,500원 가상카페", sentAt = 1_799_000_000_000)))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 4,500원 가상카페", sentAt = 1_799_000_030_000)))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(push("결제 4,500원 가상카페", postTime = 1_799_000_000_000, key = "k1")))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(push("결제 4,500원 가상카페", postTime = 1_799_000_030_000, key = "k2")))
        // An SMS and a PUSH for the same payment are separate source events; linking them is the domain's job.
        assertEquals(4, eventCount())
    }

    @Test fun pushRecoveryDedupAndUpdateClassification() = runBlocking {
        approvalRule()
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(push("결제 10,000원", postTime = t + 1000)))
        assertEquals(IngestOutcome.DUPLICATE, store.pipeline.accept(push("결제 10,000원", postTime = t + 1000, path = CollectionPath.PUSH_RECOVERY)))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(push("결제 10,000원 완료", postTime = t + 2000)))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(push("결제 10,000원 완료", postTime = t + 3000)))
        val types = store.listEvents(EventFilter(), 10).map { it.eventType.name }
        assertEquals(listOf(EventType.REPOSTED.name, EventType.UPDATED.name, EventType.NEW.name), types)
    }

    @Test fun keepsMoreThan100EventsAndPagesQuery() = runBlocking {
        approvalRule()
        repeat(250) { i -> assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 ${i + 1}원", sentAt = 1_799_000_000_000L + i * 1000L))) }
        assertEquals(250, eventCount())
        assertEquals(100, store.listEvents(EventFilter(), SignalStore.PAGE_SIZE).size)
        assertEquals(250, store.listEvents(EventFilter(), 1000).size)
    }

    @Test fun oneEventManyRulesAndIdempotentReprocessing() = runBlocking {
        approvalRule()
        val signal = sms("승인 10,000원 가상상점")
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(signal))
        // A rule added later: reprocessing keeps the event and only adds the new match.
        store.rules.save(Rule(0, "가상상점", definition = RuleDefinition(condition = ConditionGroup(children = listOf(MatchCondition(value = "가상상점"))))))
        assertEquals(IngestOutcome.DUPLICATE, store.pipeline.accept(signal))
        assertEquals(IngestOutcome.DUPLICATE, store.pipeline.accept(signal))
        assertEquals(1, eventCount())
        val matches = db.query("SELECT COUNT(*) FROM event_rule_matches", null).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(2, matches)
        val fields = db.query("SELECT COUNT(*) FROM event_fields", null).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(1, fields)
    }

    @Test fun ruleChangesApplyWithoutRestartAndVersionIncrements() = runBlocking {
        val r = approvalRule()
        assertEquals(1, r.version)
        assertEquals(IngestOutcome.NO_RULE_MATCH, store.pipeline.accept(sms("입금 5,000원", sentAt = t + 1)))
        val r2 = store.rules.save(r.copy(definition = r.definition.copy(condition = ConditionGroup(children = listOf(MatchCondition(value = "입금"))))))
        assertEquals(2, r2.version)
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("입금 5,000원", sentAt = t + 2000)))
        store.rules.setEnabled(r.id, false)
        assertEquals(IngestOutcome.NO_RULE_MATCH, store.pipeline.accept(sms("입금 6,000원", sentAt = t + 3000)))
        val version = db.query("SELECT rule_version FROM event_rule_matches", null).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(2, version)
    }

    @Test fun storageFailureReportsFailedAndDoesNotCrash() = runBlocking {
        approvalRule()
        hasher = KeyHasher { throw IllegalStateException("keystore unavailable") }
        assertEquals(IngestOutcome.FAILED, store.pipeline.accept(sms("승인 1,000원")))
        assertEquals(0, eventCount())
        assertEquals(1, db.logs().countsSince(0).associate { it.kind to it.count }["FAILED"])
        hasher = Sha256Hasher
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(sms("승인 1,000원")))
    }

    @Test fun storagePolicies() = runBlocking {
        approvalRule(StoragePolicy.MASKED)
        store.pipeline.accept(sms("승인 12,000원 카드 1234-5678"))
        assertEquals("승인 12,000원 카드 ****-****", store.listEvents(EventFilter(), 1).single().maskedBody)
        store.rules.save(Rule(0, "보관안함", storagePolicy = StoragePolicy.DISABLED, definition = RuleDefinition(condition = ConditionGroup(children = listOf(MatchCondition(value = "환불"))))))
        assertEquals(IngestOutcome.STORAGE_DISABLED_BY_RULE, store.pipeline.accept(sms("환불 안내", sentAt = 5)))
    }

    @Test fun encryptedPolicyRejectedUntilImplemented() = runBlocking {
        try {
            approvalRule(StoragePolicy.ENCRYPTED); org.junit.Assert.fail()
        } catch (e: RuleValidationException) {
            assertTrue(e.issues.any { it.path == "storagePolicy" })
        }
    }

    @Test fun previewDoesNotWrite() = runBlocking {
        approvalRule()
        val p = store.pipeline.preview(sms("승인 3,000원"))
        assertEquals(IngestOutcome.STORED, p.expectedOutcome)
        assertEquals("3000", p.engine!!.matches.single().fields.single().text)
        assertEquals(0, eventCount())
        assertEquals(0, db.logs().countsSince(0).size)
        store.pipeline.accept(sms("승인 3,000원"))
        assertEquals(IngestOutcome.DUPLICATE, store.pipeline.preview(sms("승인 3,000원")).expectedOutcome)
        assertTrue(store.pipeline.preview(sms("인증번호 000000")).sensitive)
    }

    @Test fun searchFilters() = runBlocking {
        val rule = approvalRule()
        store.rules.save(Rule(0, "입금", definition = RuleDefinition(
            condition = ConditionGroup(children = listOf(MatchCondition(value = "입금"))),
            fields = listOf(FieldSpec("구분", pattern = "(입금)")),
        )))
        store.pipeline.accept(sms("승인 1,000원", sentAt = t + 1_000_000))
        store.pipeline.accept(sms("입금 2,000원", sentAt = t + 2_000_000))
        store.pipeline.accept(push("결제 3,000원", postTime = t + 3_000_000))
        assertEquals(1, store.listEvents(EventFilter(sourceType = SourceType.PUSH), 10).size)
        assertEquals(2, store.listEvents(EventFilter(ruleId = rule.id), 10).size) // the "입금" message does not match the approval/payment rule
        assertEquals(1, store.listEvents(EventFilter(fieldName = "구분", fieldValue = "입금"), 10).size)
        assertEquals(1, store.listEvents(EventFilter(keyword = "가상페"), 10).size)
        assertEquals(1, store.listEvents(EventFilter(keyword = "3000"), 10).size)
        assertEquals(2, store.listEvents(EventFilter(from = t + 1_500_000, toExclusive = t + 4_000_000), 10).size)
        assertEquals(0, store.listEvents(EventFilter(keyword = "%"), 10).size)
        assertEquals(1, store.listEvents(EventFilter(path = CollectionPath.PUSH_REALTIME), 10).size)
    }

    @Test fun retentionAndDeleteAll() = runBlocking {
        approvalRule()
        val day = 24L * 60 * 60 * 1000
        store.pipeline.accept(sms("승인 1,000원", sentAt = now - 40 * day))
        store.pipeline.accept(sms("승인 2,000원", sentAt = now - 10 * day))
        store.retentionDays = 30
        assertEquals(1, store.purgeExpired())
        assertEquals(1, eventCount())
        store.retentionDays = 0
        assertEquals(0, store.purgeExpired())
        store.deleteAllEvents()
        assertEquals(0, eventCount())
        assertEquals(0, db.query("SELECT COUNT(*) FROM event_fields", null).use { it.moveToFirst(); it.getInt(0) })
        assertEquals(1, store.rules.allRules().size) // rules are kept
    }

    @Test fun deletingRuleCascadesMatchesButKeepsEvents() = runBlocking {
        val r = approvalRule()
        store.pipeline.accept(sms("승인 1,000원"))
        store.rules.delete(r.id)
        assertEquals(1, eventCount())
        assertTrue(store.listEvents(EventFilter(), 1).single().ruleNames.isEmpty())
    }

    @Test fun dashboardFlows() = runBlocking {
        approvalRule()
        store.pipeline.accept(sms("승인 1,000원"))
        store.pipeline.accept(sms("승인 1,000원"))
        assertEquals(1, store.totalEvents().first())
        assertNotNull(store.lastReceivedAt().first())
        val counts = db.logs().countsSince(0).associate { it.kind to it.count }
        assertEquals(1, counts["STORED"]); assertEquals(1, counts["DUPLICATE"])
    }
}


@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HistoryImportOptionsTest {
    private lateinit var db: SignalDatabase
    private lateinit var store: SignalStore
    private val policy = FakePolicy(enabled = false)
    private val now = 1_800_000_000_000L
    private val t = now - 24L * 60 * 60 * 1000

    @Before fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, SignalDatabase::class.java).allowMainThreadQueries().build()
        store = SignalStore(context, db, policy, Sha256Hasher, clock = { now })
    }

    @After fun tearDown() = db.close()

    private fun hist(body: String, at: Long, sender: String = "15880000") =
        RawSignal(CollectionPath.SMS_HISTORY, null, null, sender, null, body, at, now)

    private suspend fun rule(name: String, word: String, enabled: Boolean = true) = store.rules.save(
        Rule(0, name, enabled = enabled, definition = RuleDefinition(condition = ConditionGroup(children = listOf(MatchCondition(value = word))))),
    )

    @Test fun explicitImportIgnoresCollectionSwitchButKeepsAllowAndSensitiveChecks() = runBlocking {
        val r = rule("승인", "승인")
        val opt = RunOptions(ruleIds = setOf(r.id), explicitUserAction = true)
        assertEquals(IngestOutcome.COLLECTION_DISABLED, store.pipeline.accept(hist("승인 1,000원", t)))
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(hist("승인 1,000원", t), opt))
        assertEquals(IngestOutcome.NOT_ALLOWED, store.pipeline.accept(hist("승인 2,000원", t + 1000, sender = "01000000000"), opt))
        assertEquals(IngestOutcome.FILTERED_SENSITIVE, store.pipeline.accept(hist("승인 인증번호 000000", t + 2000), opt))
    }

    @Test fun onlySelectedRulesApplyIncludingDisabledOnes() = runBlocking {
        val a = rule("승인", "승인")
        val b = rule("입금(비활성)", "입금", enabled = false)
        val onlyB = RunOptions(ruleIds = setOf(b.id), explicitUserAction = true)
        assertEquals(IngestOutcome.NO_RULE_MATCH, store.pipeline.preview(hist("승인 1,000원", t), options = onlyB).expectedOutcome)
        assertEquals(IngestOutcome.STORED, store.pipeline.accept(hist("입금 1,000원", t), onlyB))
        val names = store.listEvents(EventFilter(), 10).single().ruleNames
        assertEquals(listOf("입금(비활성)"), names)
        assertEquals(1, store.listEvents(EventFilter(ruleId = b.id), 10).size)
        assertEquals(0, store.listEvents(EventFilter(ruleId = a.id), 10).size)
    }

    @Test fun checkpointNeverMovesBackward() = runBlocking {
        val r = rule("승인", "승인")
        policy.enabled = true
        store.pipeline.accept(RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, "승인 1원", t + 50_000, now))
        store.pipeline.accept(hist("승인 2원", t), RunOptions(setOf(r.id), true))
        assertEquals(t + 50_000, store.lastSmsEventTime())
        store.pipeline.accept(hist("승인 3원", t + 90_000), RunOptions(setOf(r.id), true))
        assertEquals(t + 90_000, store.lastSmsEventTime())
    }

    @Test fun domainCanUpdateProcessingStatus() = runBlocking {
        val r = rule("승인", "승인")
        store.pipeline.accept(hist("승인 1원", t), RunOptions(setOf(r.id), true))
        val e = store.listEvents(EventFilter(), 1).single()
        assertEquals(io.github.codebywoochan.signalkit.core.ProcessingStatus.PENDING, e.processingStatus)
        assertTrue(store.updateProcessingStatus(e.eventId, io.github.codebywoochan.signalkit.core.ProcessingStatus.PROCESSED))
        assertEquals(io.github.codebywoochan.signalkit.core.ProcessingStatus.PROCESSED, store.listEvents(EventFilter(), 1).single().processingStatus)
    }

    @Test fun deleteSingleEvent() = runBlocking {
        val r = rule("승인", "승인")
        store.pipeline.accept(hist("승인 1원", t), RunOptions(setOf(r.id), true))
        store.pipeline.accept(hist("승인 2원", t + 1000), RunOptions(setOf(r.id), true))
        val first = store.listEvents(EventFilter(), 10).first()
        assertEquals(1, store.deleteEvent(first.id))
        assertEquals(1, db.events().count())
        assertEquals(1, db.query("SELECT COUNT(*) FROM event_rule_matches", null).use { it.moveToFirst(); it.getInt(0) })
    }
}

class SchemaExportTest {
    @Test fun currentSchemaVersionIsExported() {
        val f = File("schemas/io.github.codebywoochan.signalkit.storage.SignalDatabase/2.json")
        assertTrue("Schema file not found: ${f.absolutePath}", f.exists())
    }
}

class EventQueryTest {
    @Test fun escapesLikeWildcards() {
        assertEquals("a\\%b\\_c\\\\", EventQuery.escapeLike("a%b_c\\"))
    }

    @Test fun usesBoundArgs() {
        val q = EventQuery.build(EventFilter(keyword = "x'; DROP TABLE events; --"))
        assertFalse(q.sql.contains("DROP"))
        assertEquals(5, q.argCount)
    }
}
