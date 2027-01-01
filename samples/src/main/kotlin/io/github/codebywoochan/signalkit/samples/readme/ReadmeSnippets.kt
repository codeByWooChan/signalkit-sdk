@file:Suppress("unused")

package io.github.codebywoochan.signalkit.samples.readme

// Every Kotlin block in README.md / README_KO.md is copied from this file, so the README code compiles.
// Data is synthetic (sender 1588-0000, packages com.example.*).

import android.app.Application
import android.content.Context
import io.github.codebywoochan.signalkit.SignalKit
import io.github.codebywoochan.signalkit.collector.CollectorPermissions
import io.github.codebywoochan.signalkit.collector.Feature
import io.github.codebywoochan.signalkit.collector.HistoryReadResult
import io.github.codebywoochan.signalkit.collector.SignalNotificationListener
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.core.SourceType
import io.github.codebywoochan.signalkit.rules.ConditionGroup
import io.github.codebywoochan.signalkit.rules.FieldSpec
import io.github.codebywoochan.signalkit.rules.FieldType
import io.github.codebywoochan.signalkit.rules.GroupOperator
import io.github.codebywoochan.signalkit.rules.MatchCondition
import io.github.codebywoochan.signalkit.rules.MatchedSignalSink
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleDefinition
import io.github.codebywoochan.signalkit.rules.RuleEngine
import io.github.codebywoochan.signalkit.rules.RuleInput
import io.github.codebywoochan.signalkit.rules.SourceFilter
import io.github.codebywoochan.signalkit.storage.EventFilter
import io.github.codebywoochan.signalkit.storage.KeystoreHmacHasher
import io.github.codebywoochan.signalkit.storage.StoredEvent
import java.util.Collections

// [rule]
fun cardApprovalRule(): Rule = Rule(
    id = 1, name = "card-approval",
    definition = RuleDefinition(
        sources = SourceFilter(sourceTypes = setOf(SourceType.SMS, SourceType.PUSH)),
        condition = ConditionGroup(GroupOperator.AND, listOf(
            MatchCondition(value = "APPROVED"),
            MatchCondition(value = "AD", negate = true),          // exclude ads
        )),
        fields = listOf(
            FieldSpec("amount", FieldType.INTEGER, pattern = "([0-9][0-9,]*)\\s*KRW", required = true),
            FieldSpec("merchant", pattern = "at ([A-Za-z]+)"),
        ),
    ),
)

fun previewAmount(text: String): Long? = RuleEngine()
    .evaluateRule(RuleInput(SourceType.SMS, "15880000", null, null, text, System.currentTimeMillis()), cardApprovalRule())
    .fields.firstOrNull { it.name == "amount" }?.number?.toLong()
// [/rule]

// [minimal]
class LedgerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SignalKit.initialize(this) {
            // only rule matches arrive: extracted values + metadata, never the message body
            addMatchedSink(listOf(cardApprovalRule())) { event ->
                val m = event.matches.first()
                save(key = event.dedupKey, amount = m.field("amount")?.number, at = event.eventTime)
            }
        }
    }
    private fun save(key: String, amount: Double?, at: Long) { /* your database */ }
}
// [/minimal]

// [quickstart]
class MyApp : Application() {
    val ledger: MutableList<String> = Collections.synchronizedList(mutableListOf())   // your own store in a real app

    override fun onCreate() {
        super.onCreate()
        SignalKit.initialize(this) {
            addMatchedSink(listOf(cardApprovalRule())) { event ->
                event.matches.forEach { m -> ledger += "${m.ruleName}: ${m.field("amount")?.text}" }
            }
        }
    }
}

fun allowSources(kit: SignalKit = SignalKit.get()) {
    val settings = kit.settings ?: return                  // null if you supply your own SourcePolicy
    settings.setSenderAllowed("1588-0000", true)           // SMS sender to collect
    settings.setPackageAllowed("com.example.pay", true)    // app whose notifications to collect
    kit.setCollectionEnabled(true)
}
// [/quickstart]

// [sms]
fun smsReady(kit: SignalKit): Boolean = kit.missingPermissions(Feature.SMS_REALTIME).isEmpty()
// [/sms]

// [push]
fun openNotificationAccess(context: Context) {
    // pass the listener class you declared in your manifest
    context.startActivity(CollectorPermissions.notificationAccessSettings(context, SignalNotificationListener::class.java))
}
// [/push]

// [matched]
interface LedgerDao { suspend fun upsert(row: LedgerRow) }   // e.g. a Room @Dao with @Insert(onConflict = IGNORE)
data class LedgerRow(val key: String, val rule: String, val amount: Long?, val at: Long, val path: String)

// One sink for realtime and history. KeystoreHmacHasher() uses the same key as addMatchedSink and SDK storage.
fun ledgerSink(dao: LedgerDao): MatchedSignalSink = MatchedSignalSink(listOf(cardApprovalRule()), KeystoreHmacHasher()) { event ->
    event.matches.forEach { m ->
        dao.upsert(LedgerRow(
            key = "${event.dedupKey}#${m.ruleId}",             // UNIQUE: same source message → one row
            rule = m.ruleName,
            amount = m.field("amount")?.number?.toLong(),
            at = event.eventTime,
            path = event.path.name,
        ))
    }
}

fun registerLedger(dao: LedgerDao): MatchedSignalSink = ledgerSink(dao).also { SignalKit.get().addSink(it) }
// [/matched]

// [history]
suspend fun importLastMonth(sink: MatchedSignalSink): HistoryReadResult {
    val to = System.currentTimeMillis()
    // pass the sink registered for realtime: same rules, same dedupKey. Runs even if realtime collection is off.
    return SignalKit.get().readHistory(to - 30 * 86_400_000L, to) { batch -> batch.forEach { sink.accept(it) } }
}
// [/history]

// [raw]
class CountingSink : SignalSink {
    @Volatile var count: Int = 0
    override suspend fun accept(signal: RawSignal): IngestOutcome {
        count++                                              // never log signal.body
        return IngestOutcome.STORED
    }
}
// [/raw]

// [storage]
fun setupSdkStorage(app: Application) {
    SignalKit.initialize(app) {
        useStorage()                                         // Room: rules, dedup, search, retention
        defaultRules(cardApprovalRule())                     // created once, by name
    }
}

suspend fun bigApprovals(): List<StoredEvent> {
    val kit = SignalKit.get()
    kit.awaitReady()                                         // READY or FAILED
    return kit.reader?.listEvents(EventFilter(fieldName = "amount", minNumber = 50_000.0), limit = 50).orEmpty()
}
// [/storage]
