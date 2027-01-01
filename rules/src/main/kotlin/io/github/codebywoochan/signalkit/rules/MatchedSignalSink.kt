package io.github.codebywoochan.signalkit.rules

import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.DedupKeys
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.KeyHasher
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.Sha256Hasher
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.core.SourceType
import java.time.ZoneId

/**
 * Converts a collected signal into rule-engine input. The body stays in memory for evaluation only.
 *
 * @param zone time zone used by time-based rule conditions.
 */
public fun RawSignal.toRuleInput(zone: ZoneId = ZoneId.systemDefault()): RuleInput =
    RuleInput(sourceType, sender, sourcePackage, title, body, eventTime, zone)

/** One rule that matched an event, with the fields it extracted. */
public data class MatchedRule(
    val ruleId: Long,
    val ruleName: String,
    val ruleVersion: Int,
    /** Extracted fields, in the order the rule defines them. */
    val fields: List<ExtractedField>,
    /** Optional fields that could not be extracted. For diagnostics only. */
    val fieldErrors: List<FieldError>,
) {
    /** Returns the extracted field called [name], or `null`. */
    public fun field(name: String): ExtractedField? = fields.firstOrNull { it.name == name }
}

/**
 * An event that matched at least one rule.
 *
 * Carries metadata and extracted values only, **never the original title or body**.
 * [matches] holds one entry per matching rule; several rules can match the same event.
 */
public class MatchedEvent(
    public val sourceType: SourceType,
    public val path: CollectionPath,
    /** Normalized sender for SMS; `null` for push. */
    public val sender: String?,
    /** Posting app's package for push; `null` for SMS. */
    public val sourcePackage: String?,
    public val applicationName: String?,
    /** Epoch millis of the original event: SMS send time or notification post time. */
    public val eventTime: Long,
    /** Epoch millis at which the SDK received the signal. */
    public val receivedAt: Long,
    public val notificationKey: String?,
    /**
     * Technical dedup key ([DedupKeys.of]). Identical whether the source message arrived in
     * realtime, from a history import or from recovery, so it works as a UNIQUE column in the
     * host's database. It does not detect an SMS and a push notification describing the same
     * real-world event.
     */
    public val dedupKey: String,
    public val matches: List<MatchedRule>,
) {
    override fun toString(): String =
        "MatchedEvent($sourceType, $path, pkg=$sourcePackage, at=$eventTime, rules=${matches.map { it.ruleName }})"
}

/**
 * A [SignalSink] that runs the rule engine and passes matching events to [onMatched].
 * Pure Kotlin; needs neither the SDK storage module nor Room.
 *
 * - Registered with the collection hub, it only sees signals that already passed the common
 *   checks (collection enabled, allowed source, sensitive-content filter).
 * - The same instance can process history:
 *   `kit.readHistory(...) { batch -> batch.forEach { sink.accept(it) } }`.
 *   `readHistory` applies the sender allow-list and sensitive-content filter itself.
 * - Calling [accept] directly with signals from elsewhere bypasses every check; filter them first.
 * - Disabled rules are skipped. A match on a rule whose storage policy is `DISABLED` is not delivered.
 * - Exceptions from [onMatched] propagate. The collection hub records them as `FAILED` and keeps
 *   running the other sinks.
 * - No storage, retries or deduplication happen here. Make [MatchedEvent.dedupKey] UNIQUE in the
 *   host database to store each source message once.
 *
 * @param rules supplies the rules to evaluate. Called for every signal, so rule changes apply
 *   immediately. Give rules distinct ids or names if you need to tell matches apart.
 * @param hasher dedup key hasher. The default [Sha256Hasher] is unkeyed and differs from the default of
 *   `SignalKit.addMatchedSink` and SDK storage (Keystore HMAC), so keys from the two do not match. On
 *   Android, pass the storage module's `KeystoreHmacHasher()` and use the same instance of this sink for
 *   realtime and history.
 * @param onMatched called with each matching event, on the caller's coroutine.
 */
public class MatchedSignalSink(
    private val rules: () -> List<Rule>,
    private val hasher: KeyHasher = Sha256Hasher,
    private val engine: RuleEngine = RuleEngine(),
    private val onMatched: suspend (MatchedEvent) -> Unit,
) : SignalSink {

    /**
     * Uses a fixed rule list, validated with [RuleValidator] up front.
     *
     * @throws IllegalArgumentException if any rule is invalid.
     */
    public constructor(
        rules: List<Rule>,
        hasher: KeyHasher = Sha256Hasher,
        engine: RuleEngine = RuleEngine(),
        onMatched: suspend (MatchedEvent) -> Unit,
    ) : this(validated(rules), hasher, engine, onMatched)

    override suspend fun accept(signal: RawSignal): IngestOutcome {
        val (event, outcome) = evaluateInternal(signal)
        if (event != null) onMatched(event)
        return outcome
    }

    /** Evaluates [signal] without calling `onMatched`, for previews and tests. Returns `null` if nothing would be delivered. */
    public fun evaluate(signal: RawSignal): MatchedEvent? = evaluateInternal(signal).first

    private fun evaluateInternal(signal: RawSignal): Pair<MatchedEvent?, IngestOutcome> {
        val result = engine.evaluate(signal.toRuleInput(), rules())
        if (result.matches.isEmpty()) {
            val requiredMissing = result.evaluations.any { !it.matched && it.trace?.result == true }
            return null to if (requiredMissing) IngestOutcome.REQUIRED_FIELD_MISSING else IngestOutcome.NO_RULE_MATCH
        }
        if (!result.shouldStore) return null to IngestOutcome.STORAGE_DISABLED_BY_RULE
        val matches = result.storingMatches.map { MatchedRule(it.rule.id, it.rule.name, it.rule.version, it.fields, it.fieldErrors) }
        val event = MatchedEvent(
            signal.sourceType, signal.path, signal.sender, signal.sourcePackage, signal.applicationName,
            signal.eventTime, signal.receivedAt, signal.notificationKey, DedupKeys.of(hasher, signal), matches,
        )
        return event to IngestOutcome.STORED
    }

    private companion object {
        fun validated(rules: List<Rule>): () -> List<Rule> {
            rules.forEach { r ->
                val issues = RuleValidator.validate(r)
                require(issues.isEmpty()) { "Invalid rule '${r.name}': ${issues.joinToString { it.path }}" }
            }
            val copy = rules.toList()
            return { copy }
        }
    }
}
