package io.github.codebywoochan.signalkit.storage

import androidx.room.withTransaction
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.DedupKeys
import io.github.codebywoochan.signalkit.core.EVENT_SCHEMA_VERSION
import io.github.codebywoochan.signalkit.core.EventType
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.KeyHasher
import io.github.codebywoochan.signalkit.core.ProcessingStatus
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SensitiveContentDetector
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.core.SourcePolicy
import io.github.codebywoochan.signalkit.core.SourceType
import io.github.codebywoochan.signalkit.rules.BodyStorage
import io.github.codebywoochan.signalkit.rules.EngineResult
import io.github.codebywoochan.signalkit.rules.RuleEngine
import io.github.codebywoochan.signalkit.rules.RuleInput
import io.github.codebywoochan.signalkit.rules.TextMasker
import java.time.ZoneId
import java.util.UUID

/**
 * Options for a single pipeline run.
 *
 * @property ruleIds when set, only these rules are evaluated, including disabled ones. Used, for
 *   example, when the user picks specific rules for an SMS history import.
 * @property explicitUserAction `true` for runs the user started directly, such as an import.
 *   These bypass the collection on/off switches; the allowed-source and sensitive-content checks
 *   still apply.
 */
public data class RunOptions(val ruleIds: Set<Long>? = null, val explicitUserAction: Boolean = false)

/**
 * Result of a dry run through the pipeline, e.g. for a rule tester screen. Nothing is written
 * to the database.
 *
 * @property collectionEnabled whether the global collection switch is on (always `true` for an
 *   explicit user action).
 * @property sourceAllowed whether the sender or package is on the allow list.
 * @property sensitive whether the sensitive-content filter rejected the message. When `true`,
 *   rules are not evaluated and [engine] is `null`.
 * @property engine rule evaluation details, including per-rule traces.
 * @property wouldBeDuplicate whether an event with the same dedup key is already stored.
 * @property expectedOutcome the outcome a real run would most likely produce. Duplicate suspects
 *   and transient storage failures are not predicted.
 * @property eventType NEW, UPDATED or REPOSTED when the outcome is STORED, otherwise `null`.
 * @property maskedBodyPreview the body that would be stored under the MASKED policy, otherwise `null`.
 */
public data class PipelinePreview(
    val collectionEnabled: Boolean,
    val sourceAllowed: Boolean,
    val sensitive: Boolean,
    val engine: EngineResult?,
    val wouldBeDuplicate: Boolean,
    val expectedOutcome: IngestOutcome,
    val eventType: EventType?,
    val maskedBodyPreview: String?,
    /** Whether the per-source (SMS or PUSH) collection switch is off. */
    val sourceSwitchOff: Boolean = false,
)

/**
 * Runs each signal through: collection switch -> allowed source -> sensitive content -> user
 * rules -> dedup and store. The source and sensitive-content checks always run before user
 * rules, so no rule can opt a message back in.
 *
 * Idempotency: `dedup_key` is UNIQUE and match/field inserts use IGNORE, so processing the same
 * message again yields the same state. If an already stored event now matches a newly added
 * rule, only the match and fields are added and the outcome is DUPLICATE. Existing field values
 * for an (event, rule) pair are never overwritten, so they reflect the rule version that first
 * stored them.
 *
 * Serialization: the whole read-check-write sequence runs under [mutex]. Confining work to a
 * single-threaded dispatcher is not enough because the sequence suspends, and real-time delivery
 * can overlap with a history import.
 *
 * Duplicate suspects: when keys differ but the event is probably the same message (same sender
 * and content at a nearby time), it is stored and flagged via `duplicate_suspect_of` instead of
 * dropped, so a genuine event is never lost.
 */
internal class IngestPipeline internal constructor(
    private val db: SignalDatabase,
    private val policy: SourcePolicy,
    private val rules: RuleRepository,
    private val hasher: KeyHasher,
    private val detector: () -> SensitiveContentDetector = { DEFAULT_DETECTOR },
    private val engine: RuleEngine = RuleEngine(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val afterStore: suspend () -> Unit = {},
) : SignalSink {

    private val events = db.events()
    private val logs = db.logs()
    private val checkpoints = db.checkpoints()
    private val mutex = Mutex()

    override suspend fun accept(signal: RawSignal): IngestOutcome = accept(signal, RunOptions())

    public suspend fun accept(signal: RawSignal, options: RunOptions): IngestOutcome {
        var attempt = 0
        var lastError: Exception? = null
        var result: Processed? = null
        // Retry transient failures such as a locked database. The message exists only in memory,
        // so retrying is the only chance to recover it. Cancellation is rethrown, never retried.
        while (result == null && attempt < MAX_ATTEMPTS) {
            attempt++
            try {
                result = mutex.withLock { process(signal, options) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt < MAX_ATTEMPTS) kotlinx.coroutines.delay(RETRY_DELAY_MS * attempt)
            }
        }
        if (result == null) {
            safeLog(IngestOutcome.FAILED.name, signal.path, "${lastError?.javaClass?.simpleName} attempts=$attempt")
            return IngestOutcome.FAILED
        }
        val outcome = result.outcome
        val detail = listOfNotNull(
            result.detail,
            if (attempt > 1) "retried=${attempt - 1}" else null,
        ).joinToString(" ").ifEmpty { null }
        safeLog(outcome.name, signal.path, detail)
        if (outcome == IngestOutcome.STORED) {
            bestEffort {
                val now = clock()
                // Only move forward, so late arrivals and history imports don't rewind the checkpoint.
                val key = Checkpoints.lastStored(signal.path)
                val prev = checkpoints.get(key)
                if (prev == null || signal.eventTime > prev) checkpoints.put(CheckpointEntity(key, signal.eventTime, now))
                afterStore()
            }
        }
        return outcome
    }

    private fun allowed(signal: RawSignal): Boolean = when (signal.sourceType) {
        SourceType.PUSH -> signal.sourcePackage != null && policy.isPackageAllowed(signal.sourcePackage!!)
        SourceType.SMS -> signal.sender != null && policy.isSenderAllowed(signal.sender!!)
    }

    private fun input(signal: RawSignal) = RuleInput(
        signal.sourceType, signal.sender, signal.sourcePackage, signal.title, signal.body, signal.eventTime, zone(),
    )

    private suspend fun rulesFor(options: RunOptions, includeDisabled: Boolean): Pair<List<io.github.codebywoochan.signalkit.rules.Rule>, Boolean> {
        val ids = options.ruleIds
        return when {
            ids != null -> rules.allRules().filter { it.id in ids } to true
            includeDisabled -> rules.allRules() to true
            else -> rules.enabledRules() to false
        }
    }

    /** Outcome plus a content-free detail string for the collection log. */
    private class Processed(val outcome: IngestOutcome, val detail: String? = null)

    private fun noMatchOutcome(result: EngineResult): IngestOutcome =
        // Distinguish rules whose conditions matched but failed on a missing required field, for diagnostics.
        if (result.evaluations.any { !it.matched && it.trace?.result == true }) IngestOutcome.REQUIRED_FIELD_MISSING
        else IngestOutcome.NO_RULE_MATCH

    private suspend fun process(signal: RawSignal, options: RunOptions): Processed {
        if (!options.explicitUserAction &&
            (!policy.isCollectionEnabled() || !policy.isSourceEnabled(signal.sourceType))
        ) return Processed(IngestOutcome.COLLECTION_DISABLED)
        if (!allowed(signal)) return Processed(IngestOutcome.NOT_ALLOWED)
        if (detector().isSensitive(signal.title, signal.body)) return Processed(IngestOutcome.FILTERED_SENSITIVE)

        val (ruleList, withDisabled) = rulesFor(options, false)
        val result = engine.evaluate(input(signal), ruleList, includeDisabled = withDisabled)
        if (result.matches.isEmpty()) return Processed(noMatchOutcome(result))
        if (!result.shouldStore) return Processed(IngestOutcome.STORAGE_DISABLED_BY_RULE)
        val fieldErrors = result.storingMatches.sumOf { it.fieldErrors.size }

        val contentHash = DedupKeys.contentHash(hasher, signal.title, signal.body)
        val dedupKey = dedupKey(signal, contentHash)
        val now = clock()

        return db.withTransaction {
            val existing = events.idByDedupKey(dedupKey)
            if (existing != null) {
                saveMatches(existing, result, now)
                return@withTransaction Processed(IngestOutcome.DUPLICATE)
            }
            val previous = signal.notificationKey?.let { events.latestForNotification(it) }
            val type = when {
                previous == null -> EventType.NEW
                previous.contentHash == contentHash -> EventType.REPOSTED
                else -> EventType.UPDATED
            }
            val suspect = suspectOf(signal, contentHash)
            val rowId = events.insert(
                EventEntity(
                    eventId = UUID.randomUUID().toString(),
                    sourceType = signal.sourceType.name,
                    path = signal.path.name,
                    sourcePackage = signal.sourcePackage,
                    applicationName = signal.applicationName,
                    sender = signal.sender,
                    eventTime = signal.eventTime,
                    receivedAt = signal.receivedAt,
                    notificationId = signal.notificationId,
                    notificationKey = signal.notificationKey,
                    eventType = type.name,
                    dedupKey = dedupKey,
                    contentHash = contentHash,
                    processingStatus = ProcessingStatus.PENDING.name,
                    schemaVersion = EVENT_SCHEMA_VERSION,
                    maskedBody = maskedBody(signal, result),
                    storedAt = now,
                    previousEventRowId = previous?.id,
                    duplicateSuspectOf = suspect,
                ),
            )
            if (rowId == -1L) return@withTransaction Processed(IngestOutcome.DUPLICATE)
            saveMatches(rowId, result, now)
            Processed(
                IngestOutcome.STORED,
                listOfNotNull(
                    if (suspect != null) LogDetail.SUSPECT else null,
                    if (fieldErrors > 0) "${LogDetail.FIELD_ERRORS}=$fieldErrors" else null,
                ).joinToString(" ").ifEmpty { null },
            )
        }
    }

    private suspend fun saveMatches(rowId: Long, result: EngineResult, now: Long) {
        val storing = result.storingMatches
        events.insertMatches(storing.map { EventRuleMatchEntity(rowId, it.rule.id, it.rule.version, now) })
        events.insertFields(storing.flatMap { ev ->
            ev.fields.map { EventFieldEntity(0, rowId, ev.rule.id, it.name, it.type.name, it.text, it.number) }
        })
    }

    private fun dedupKey(signal: RawSignal, contentHash: String): String = when (signal.sourceType) {
        // Same formula as DedupKeys.of, so keys match MatchedEvent.dedupKey seen by host sinks.
        // Reuses the content hash already computed for PUSH.
        SourceType.SMS -> DedupKeys.sms(hasher, signal.sender!!, signal.eventTime, signal.body)
        SourceType.PUSH -> DedupKeys.push(
            hasher, signal.sourcePackage!!, signal.notificationKey ?: "id:${signal.notificationId}", signal.eventTime, contentHash,
        )
    }

    private suspend fun eventType(signal: RawSignal, contentHash: String): EventType {
        val key = signal.notificationKey ?: return EventType.NEW
        val prev = events.latestForNotification(key) ?: return EventType.NEW
        return if (prev.contentHash == contentHash) EventType.REPOSTED else EventType.UPDATED
    }

    /**
     * Finds a likely duplicate; only called when no event with the same dedup key exists.
     *
     * - SMS: same sender and content within ±[SMS_SUSPECT_WINDOW_MS]. Happens when the provider
     *   reports `date_sent = 0` and the received time is used instead, or when the same text
     *   genuinely arrives twice.
     * - PUSH: same app and content under a different notification key within
     *   ±[PUSH_SUSPECT_WINDOW_MS], e.g. when the app reissues the notification key.
     */
    private suspend fun suspectOf(signal: RawSignal, contentHash: String): Long? = when (signal.sourceType) {
        SourceType.SMS -> events.smsSuspect(signal.sender!!, contentHash, signal.eventTime, SMS_SUSPECT_WINDOW_MS)
        SourceType.PUSH -> events.pushSuspect(
            signal.sourcePackage!!, contentHash, signal.notificationKey ?: "", signal.eventTime, PUSH_SUSPECT_WINDOW_MS,
        )
    }

    private fun maskedBody(signal: RawSignal, result: EngineResult): String? =
        if (result.bodyStorage == BodyStorage.MASKED) {
            TextMasker.mask(listOfNotNull(signal.title, signal.body).joinToString("\n"))
        } else null

    /** Evaluates [signal] like [accept] but writes nothing. See [SignalStore.preview]. */
    public suspend fun preview(signal: RawSignal, includeDisabledRules: Boolean = false, options: RunOptions = RunOptions()): PipelinePreview {
        val enabled = options.explicitUserAction || policy.isCollectionEnabled()
        val switchOff = !options.explicitUserAction && !policy.isSourceEnabled(signal.sourceType)
        val allowed = allowed(signal)
        val sensitive = detector().isSensitive(signal.title, signal.body)
        if (sensitive) {
            return PipelinePreview(enabled, allowed, true, null, false, IngestOutcome.FILTERED_SENSITIVE, null, null, switchOff)
        }
        val (list, withDisabled) = rulesFor(options, includeDisabledRules)
        val result = engine.evaluate(input(signal), list, includeDisabled = withDisabled)
        val contentHash = DedupKeys.contentHash(hasher, signal.title, signal.body)
        val dup = events.idByDedupKey(dedupKey(signal, contentHash)) != null
        val outcome = when {
            !enabled || switchOff -> IngestOutcome.COLLECTION_DISABLED
            !allowed -> IngestOutcome.NOT_ALLOWED
            result.matches.isEmpty() -> noMatchOutcome(result)
            !result.shouldStore -> IngestOutcome.STORAGE_DISABLED_BY_RULE
            dup -> IngestOutcome.DUPLICATE
            else -> IngestOutcome.STORED
        }
        val type = if (outcome == IngestOutcome.STORED) eventType(signal, contentHash) else null
        return PipelinePreview(enabled, allowed, false, result, dup, outcome, type,
            if (result.shouldStore) maskedBody(signal, result) else null, switchOff)
    }

    private suspend fun safeLog(kind: String, path: CollectionPath?, detail: String?) {
        bestEffort { logs.insert(CollectionLogEntity(0, clock(), kind, path?.name, detail)) }
    }
}

/**
 * Runs diagnostic or maintenance work whose failure must not affect collection.
 * Unlike runCatching, cancellation is rethrown so a cancelled caller really stops.
 */
internal inline fun bestEffort(block: () -> Unit) {
    try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
    }
}

private val DEFAULT_DETECTOR = SensitiveContentDetector()
private const val MAX_ATTEMPTS = 3
private const val RETRY_DELAY_MS = 150L

/** Content-free markers written to the collection log `detail` column. */
internal object LogDetail {
    const val SUSPECT: String = "suspect"
    const val FIELD_ERRORS: String = "field_errors"
}
internal const val SMS_SUSPECT_WINDOW_MS: Long = 5 * 60 * 1000L
internal const val PUSH_SUSPECT_WINDOW_MS: Long = 2 * 60 * 1000L

/**
 * Keys of the checkpoints SignalKit records, readable through [SignalStore.checkpoints]. Values
 * are epoch millis. Hosts can set their own with [SignalStore.logLifecycle].
 */
public object Checkpoints {
    /** Latest event time stored through [path]. Only moves forward. */
    public fun lastStored(path: CollectionPath): String = "last_stored_event_time.${path.name}"
    public const val LISTENER_CONNECTED_AT: String = "push.listener.connected_at"
    public const val LISTENER_DISCONNECTED_AT: String = "push.listener.disconnected_at"
    public const val LAST_RECOVERY_AT: String = "push.recovery.last_at"
    public const val LAST_PURGE_AT: String = "retention.last_purge_at"
    /**
     * End of the last history import range that ran to completion without cancellation. The
     * starting point for "import since last time".
     */
    public const val IMPORT_COMPLETED_TO: String = "sms.import.completed_to"
    /** Start of the latest import. If it is newer than the completion record, the import was interrupted. */
    public const val IMPORT_STARTED_AT: String = "sms.import.started_at"
}

/**
 * Collection log kinds for lifecycle events, in addition to the [IngestOutcome] names.
 *
 * Like all collection log entries, `detail` never contains message content; at most it holds
 * class names, durations or collection paths.
 */
public object LifecycleLog {
    public const val LISTENER_CONNECTED: String = "LISTENER_CONNECTED"
    public const val LISTENER_DISCONNECTED: String = "LISTENER_DISCONNECTED"
    public const val RECOVERY: String = "PUSH_RECOVERY_RUN"
    public const val DISPATCH_FAILED: String = "DISPATCH_FAILED"
    public const val RETENTION_PURGE: String = "RETENTION_PURGE"
    public const val DATA_CLEARED: String = "DATA_CLEARED"
    /** Required initialization (opening storage, registering default rules) failed. Detail: exception class name. */
    public const val INIT_FAILED: String = "INIT_FAILED"
    /** Maintenance such as the retention purge failed. Detail: exception class name. */
    public const val MAINTENANCE_FAILED: String = "MAINTENANCE_FAILED"
    /** A host sink was slow. Detail: sink class name and elapsed time. */
    public const val SINK_SLOW: String = "SINK_SLOW"
    /**
     * A signal was processed before default rules were registered because initialization exceeded
     * its wait budget. Detail: collection path.
     */
    public const val NOT_READY_TIMEOUT: String = "NOT_READY_TIMEOUT"
}
