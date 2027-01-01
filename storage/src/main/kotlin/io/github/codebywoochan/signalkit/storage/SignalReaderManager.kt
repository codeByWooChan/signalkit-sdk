package io.github.codebywoochan.signalkit.storage

import androidx.paging.PagingData
import io.github.codebywoochan.signalkit.core.ProcessingStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Read-only access to stored events. Hand this to UI or domain code that should not be able to
 * delete data or change settings. Implemented by [SignalStore].
 *
 * Suspend functions are main-safe. Flows re-emit whenever the underlying tables change.
 * Results are ordered newest first (by event time).
 */
public interface SignalReader {
    /** Events matching [filter], paged [SignalStore.PAGE_SIZE] at a time. */
    public fun pagedEvents(filter: EventFilter): Flow<PagingData<StoredEvent>>

    /** Up to [limit] events matching [filter]. */
    public suspend fun listEvents(filter: EventFilter, limit: Int): List<StoredEvent>

    /** The [limit] most recent events. */
    public fun recentEvents(limit: Int): Flow<List<StoredEvent>>

    /** The event with row id [eventRowId] plus related events, or `null` if it does not exist. */
    public suspend fun detail(eventRowId: Long): StoredEventDetail?

    /** Extracted field values of one event. */
    public suspend fun fieldsOf(eventRowId: Long): List<StoredField>

    public fun totalEvents(): Flow<Int>

    /** Distinct names of all extracted fields, sorted. */
    public fun fieldNames(): Flow<List<String>>

    /** Outcome counts from the collection log since [since] (epoch millis). */
    public fun diagnosticSummary(since: Long): Flow<DiagnosticSummary>
}

/**
 * Management access to the store: rules, retention, deletion, sensitive keywords and processing
 * status. Implemented by [SignalStore].
 *
 * Time ranges are epoch millis, `from` inclusive and `toExclusive` exclusive. Deleting an event
 * also deletes its rule matches and extracted fields.
 */
public interface SignalManager {
    public val rules: RuleRepository

    /**
     * How long events are kept, in days, measured from the event time. `0` keeps events
     * indefinitely; negative values are stored as `0`. Default: [SignalStore.DEFAULT_RETENTION_DAYS].
     */
    public var retentionDays: Int

    /**
     * Deletes events older than [retentionDays] and collection log entries older than
     * [SignalStore.LOG_RETENTION_DAYS]. Also runs automatically after a store, at most every 6 hours.
     *
     * @return the number of deleted events.
     */
    public suspend fun purgeExpired(): Int

    /** Deletes one event. Returns the number of deleted rows (0 or 1). */
    public suspend fun deleteEvent(eventRowId: Long): Int

    /** Counts events whose event time falls in the range. */
    public suspend fun countInRange(from: Long, toExclusive: Long): Int

    /** Deletes events whose event time falls in the range. Returns the number deleted. */
    public suspend fun deleteInRange(from: Long, toExclusive: Long): Int

    /**
     * Counts events by the time they were stored rather than when they occurred. The two differ
     * for history imports.
     */
    public suspend fun countStoredInRange(from: Long, toExclusive: Long): Int

    /** Deletes events stored in the range, e.g. to undo today's import. Returns the number deleted. */
    public suspend fun deleteStoredInRange(from: Long, toExclusive: Long): Int

    /** Deletes all events, collection logs and checkpoints. Rules, rule history and settings are kept. */
    public suspend fun deleteAllEvents()

    /** User-defined keywords that mark a message as sensitive, in addition to the built-in ones. */
    public val sensitiveKeywords: StateFlow<Set<String>>

    /**
     * Replaces the user-defined sensitive keywords. Entries are trimmed and blanks dropped. Applies
     * to the next processed signal and is persisted in the settings file (see [StoreConfig.settingsName]).
     */
    public fun setSensitiveKeywords(keywords: Set<String>)

    /**
     * Records how the host's domain logic handled an event. Collection always stores events as
     * PENDING; SignalKit itself never changes the status afterwards.
     *
     * @param eventId [StoredEvent.eventId] (not the row id).
     * @return `false` if no event has that id.
     */
    public suspend fun updateProcessingStatus(eventId: String, status: ProcessingStatus): Boolean
}
