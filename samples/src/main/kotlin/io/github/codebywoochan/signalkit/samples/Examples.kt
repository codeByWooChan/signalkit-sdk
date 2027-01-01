package io.github.codebywoochan.signalkit.samples

import android.app.Application
import android.content.Context
import io.github.codebywoochan.signalkit.SignalKit
import io.github.codebywoochan.signalkit.collector.CapabilityStatus
import io.github.codebywoochan.signalkit.collector.Feature
import io.github.codebywoochan.signalkit.collector.HistoryReadResult
import io.github.codebywoochan.signalkit.collector.SinkRegistration
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.core.SourceType
import io.github.codebywoochan.signalkit.rules.ConditionGroup
import io.github.codebywoochan.signalkit.rules.FieldSpec
import io.github.codebywoochan.signalkit.rules.FieldType
import io.github.codebywoochan.signalkit.rules.GroupOperator
import io.github.codebywoochan.signalkit.rules.MatchCondition
import io.github.codebywoochan.signalkit.rules.MatchedEvent
import io.github.codebywoochan.signalkit.rules.MatchedSignalSink
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleDefinition
import io.github.codebywoochan.signalkit.rules.RuleEngine
import io.github.codebywoochan.signalkit.rules.RuleInput
import io.github.codebywoochan.signalkit.storage.EventFilter
import io.github.codebywoochan.signalkit.storage.KeystoreHmacHasher
import io.github.codebywoochan.signalkit.storage.RunOptions
import io.github.codebywoochan.signalkit.storage.StoredEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/*
 * Public API examples. This file is compiled on every build and partly executed by ExamplesTest,
 * so README / docs snippets that are copied from here are known to compile. All data is synthetic.
 */

// region initialize-storage
class ExampleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SignalKit.initialize(this) {
            useStorage()                                  // optional: SDK Room storage (rules, dedup, search)
            defaultRules(cardApprovalRule())              // created once if no rule with the same name exists
        }
        // Optional: SignalKit.get().readiness (StateFlow) or awaitReady() from a coroutine.
        // Signals that arrive while default rules are being seeded wait for it; nothing is dropped.
    }
}
// endregion

// region permissions
fun permissionSummary(context: Context): String {
    val kit = SignalKit.get()
    val missing = kit.missingPermissions(Feature.SMS_REALTIME, Feature.PUSH_REALTIME)
    val needsPermission = kit.capabilities().filter { it.status == CapabilityStatus.PERMISSION_REQUIRED }
    return "missing=$missing, features needing permission=${needsPermission.map { it.feature }}"
}
// endregion

// region allow-sources
fun allowSources() {
    val settings = SignalKit.get().settings ?: return   // null when you supply your own SourcePolicy
    settings.setSenderAllowed("1588-0000", true)         // SMS sender to collect
    settings.setPackageAllowed("com.example.pay", true)  // app whose notifications to collect
    SignalKit.get().setCollectionEnabled(true)
}
// endregion

// region custom-rule
fun cardApprovalRule(): Rule = Rule(
    id = 0, name = "card-approval",
    definition = RuleDefinition(
        condition = ConditionGroup(GroupOperator.AND, listOf(
            MatchCondition(value = "APPROVED"),
            MatchCondition(value = "AD", negate = true),
        )),
        fields = listOf(FieldSpec("amount", FieldType.INTEGER, pattern = "([0-9][0-9,]*)\\s*KRW")),
    ),
)

suspend fun registerRule(): Rule? = SignalKit.get().store?.rules?.save(cardApprovalRule())
// endregion

// region observe
fun observeIncoming(scope: CoroutineScope, onSms: (RawSignal) -> Unit, onPush: (RawSignal) -> Unit) {
    scope.launch {
        SignalKit.get().signals
            .filter { IngestOutcome.STORED in it.outcomes }
            .collect { c -> if (c.signal.sourceType == SourceType.SMS) onSms(c.signal) else onPush(c.signal) }
    }
}
// endregion

// region search
suspend fun searchKeyword(keyword: String): List<StoredEvent> =
    SignalKit.get().reader?.listEvents(EventFilter(keyword = keyword), limit = 100).orEmpty()
// endregion

// region history
/** Reads past SMS/MMS only from senders allowed by the active policy; sensitive messages are skipped. */
suspend fun readRecentSms(days: Int): HistoryReadResult {
    val to = System.currentTimeMillis()
    val from = to - days * 86_400_000L
    return SignalKit.get().readHistory(from, to) { batch ->
        batch.forEach { signal -> SignalKit.get().store?.accept(signal, RunOptions(explicitUserAction = true)) }
    }
}
// endregion

// region own-storage
class MyLedgerSink(private val engine: RuleEngine, private val rules: List<Rule>) : SignalSink {
    val saved = mutableListOf<Pair<String, String>>()   // your own DB in a real app

    override suspend fun accept(signal: RawSignal): IngestOutcome {
        val input = RuleInput(signal.sourceType, signal.sender, signal.sourcePackage, signal.title, signal.body, signal.eventTime)
        val match = engine.evaluate(input, rules).matches.firstOrNull() ?: return IngestOutcome.NO_RULE_MATCH
        val amount = match.fields.firstOrNull { it.name == "amount" }?.text ?: return IngestOutcome.REQUIRED_FIELD_MISSING
        saved += match.rule.name to amount              // store extracted values, not the raw message
        return IngestOutcome.STORED
    }
}

class ExampleOwnStorageApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SignalKit.initialize(this) {
            addSink(MyLedgerSink(RuleEngine(), listOf(cardApprovalRule())))   // no useStorage(): no Room
        }
    }
}
// endregion

// region rule-engine-only
fun extractAmount(text: String): Long? = RuleEngine()
    .evaluateRule(RuleInput(SourceType.SMS, "15880000", null, null, text, System.currentTimeMillis()), cardApprovalRule())
    .fields.firstOrNull()?.number?.toLong()
// endregion

// Usage patterns. Exercised by UsagePatternsTest.

// region pattern-1-raw-sink
/** 1. Raw sink: every signal that passed the privacy gate (allowed source, collection on, not sensitive). */
class RawCounterSink : SignalSink {
    var sms = 0; var push = 0
    override suspend fun accept(signal: RawSignal): IngestOutcome {
        if (signal.sourceType == SourceType.SMS) sms++ else push++   // never log signal.body
        return IngestOutcome.STORED
    }
}
// endregion

// region pattern-2-matched-only
/** Your own persistence (Room, SQLDelight, files ...). Make dedupKey UNIQUE there. */
interface LedgerStore { suspend fun upsert(entry: LedgerEntry) }
data class LedgerEntry(val dedupKey: String, val rule: String, val amount: Long?, val merchant: String?, val at: Long, val source: String)

fun MatchedEvent.toLedgerEntries(): List<LedgerEntry> = matches.map { m ->
    LedgerEntry(dedupKey + "#" + m.ruleId, m.ruleName, m.field("amount")?.number?.toLong(), m.field("merchant")?.text, eventTime, path.name)
}

/** 2 + 3. Only rule matches, as extracted values, straight into your own store (no SDK Room). */
fun setupLedger(app: Application, store: LedgerStore): SignalKit = SignalKit.initialize(app) {
    addMatchedSink(listOf(cardApprovalRule())) { event ->
        event.toLedgerEntries().forEach { store.upsert(it) }
    }
}
// endregion

// region pattern-4-history-same-rules
/** 4. The same rules for realtime and past SMS: build the sink once, register it, and feed history into it. */
fun ledgerSink(store: LedgerStore, rules: List<Rule>): MatchedSignalSink =
    // Same Keystore key as addMatchedSink and SDK storage (default alias), so keys from either path match.
    MatchedSignalSink(rules, KeystoreHmacHasher()) { event -> event.toLedgerEntries().forEach { store.upsert(it) } }

suspend fun importPastSms(sink: MatchedSignalSink, days: Int): HistoryReadResult {
    val to = System.currentTimeMillis()
    // readHistory: allowed senders only, sensitive messages skipped. Same sink as realtime → same dedupKey.
    return SignalKit.get().readHistory(to - days * 86_400_000L, to) { batch -> batch.forEach { sink.accept(it) } }
}

fun setupLedgerWithHistory(app: Application, store: LedgerStore): MatchedSignalSink {
    val sink = ledgerSink(store, listOf(cardApprovalRule()))
    SignalKit.initialize(app).addSink(sink)
    return sink
}
// endregion

// region pattern-5-sdk-storage
/** 5. SDK Room storage: rules are applied, matches are stored and searchable. */
fun setupWithSdkStorage(app: Application): SignalKit = SignalKit.initialize(app) {
    useStorage()
    defaultRules(cardApprovalRule())
}

suspend fun approvalsOver(amount: Double): List<StoredEvent> =
    SignalKit.get().reader?.listEvents(EventFilter(fieldName = "amount", minNumber = amount), limit = 100).orEmpty()
// endregion
