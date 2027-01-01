package io.github.codebywoochan.signalkit.storage

import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.EventType
import io.github.codebywoochan.signalkit.core.ProcessingStatus
import io.github.codebywoochan.signalkit.core.SourceType
import io.github.codebywoochan.signalkit.rules.FieldType

/**
 * Storage configuration. The defaults are stable; keep them unless you need several independent
 * stores in one app.
 *
 * Do not change [keystoreAlias] once an app has stored data: dedup keys would be computed with a
 * different key, and new events would no longer be recognized as duplicates of existing ones.
 *
 * @throws IllegalArgumentException if any name is blank.
 */
public data class StoreConfig(
    /** Database file name, created in the app's private `databases/` directory. */
    val databaseName: String = DEFAULT_DATABASE_NAME,
    /** SharedPreferences file for storage settings such as retention and sensitive keywords. */
    val settingsName: String = DEFAULT_SETTINGS_NAME,
    /** Android Keystore alias of the HMAC key used for dedup keys. See [KeystoreHmacHasher]. */
    val keystoreAlias: String = DEFAULT_KEYSTORE_ALIAS,
    /** Use an in-memory database, e.g. for tests. [databaseName] is ignored when `true`. */
    val inMemory: Boolean = false,
) {
    init {
        require(databaseName.isNotBlank() && settingsName.isNotBlank() && keystoreAlias.isNotBlank()) { "Store names must not be blank" }
    }

    public companion object {
        public const val DEFAULT_DATABASE_NAME: String = "signalkit.db"
        public const val DEFAULT_SETTINGS_NAME: String = "signalkit_storage_settings"
        public const val DEFAULT_KEYSTORE_ALIAS: String = "signalkit_dedup_hmac_v1"
    }
}

/** A field value extracted by a rule and stored with an event. */
public data class StoredField(
    val ruleId: Long,
    val name: String,
    val type: FieldType,
    val value: String,
    /** Numeric value: the number for INTEGER/DECIMAL, epoch millis for DATETIME, 1/0 for BOOLEAN; otherwise `null`. */
    val number: Double?,
)

/**
 * A stored event. The original message body is never stored; [maskedBody] is present only when a
 * matching rule uses the MASKED storage policy. [sender] and [sourcePackage] are stored as received.
 *
 * Times are epoch millis.
 */
public data class StoredEvent(
    /** Row id within this store; pass it to [SignalReader.detail] or [SignalManager.deleteEvent]. */
    val id: Long,
    val eventId: String,
    val sourceType: SourceType,
    val path: CollectionPath,
    val sourcePackage: String?,
    val applicationName: String?,
    val sender: String?,
    val eventTime: Long,
    val receivedAt: Long,
    val storedAt: Long,
    val notificationId: Int?,
    val notificationKey: String?,
    val eventType: EventType,
    val processingStatus: ProcessingStatus,
    val maskedBody: String?,
    /** For UPDATED/REPOSTED notifications, the row id of the previous event with the same notification key. */
    val previousEventId: Long?,
    /** Row id of the event this one is probably a duplicate of. Suspects are flagged, never removed. */
    val duplicateSuspectOf: Long?,
    /** Current names of the matching rules. Deleted rules are omitted. */
    val ruleNames: List<String>,
    /** Extracted values, ordered by rule and then by field definition order. */
    val fields: List<StoredField>,
    /** Keyed HMAC values; the original content cannot be derived from them. */
    val deduplicationKey: String,
    val contentHash: String,
    val schemaVersion: Int,
)

/**
 * An event with its related events.
 *
 * @property matches rules that matched, with the version in effect at match time.
 * @property previous previous event with the same notification key, if any.
 * @property sameNotification other events with the same notification key, newest first (up to 20).
 * @property suspects events linked to this one as duplicate suspects, in either direction.
 */
public data class StoredEventDetail(
    val event: StoredEvent,
    val matches: List<RuleMatch>,
    val previous: StoredEvent?,
    val sameNotification: List<StoredEvent>,
    val suspects: List<StoredEvent>,
)

/**
 * One collection log entry. [kind] is an [io.github.codebywoochan.signalkit.core.IngestOutcome]
 * name or a [LifecycleLog] constant. Entries never contain message content.
 */
public data class ProcessingLog(val time: Long, val kind: String, val path: String?, val detail: String?)

/** A named timestamp. See [Checkpoints] for the keys SignalKit uses. */
public data class Checkpoint(val key: String, val value: Long, val updatedAt: Long)

private inline fun <reified T : Enum<T>> enumOr(name: String?, fallback: T): T =
    runCatching { enumValueOf<T>(name!!) }.getOrDefault(fallback)

internal fun EventEntity.toPublic(ruleNames: List<String> = emptyList(), fields: List<StoredField> = emptyList()) = StoredEvent(
    id = id, eventId = eventId,
    sourceType = enumOr(sourceType, SourceType.SMS),
    path = enumOr(path, CollectionPath.SMS_REALTIME),
    sourcePackage = sourcePackage, applicationName = applicationName, sender = sender,
    eventTime = eventTime, receivedAt = receivedAt, storedAt = storedAt,
    notificationId = notificationId, notificationKey = notificationKey,
    eventType = enumOr(eventType, EventType.NEW),
    processingStatus = enumOr(processingStatus, ProcessingStatus.PENDING),
    maskedBody = maskedBody, previousEventId = previousEventRowId, duplicateSuspectOf = duplicateSuspectOf,
    ruleNames = ruleNames, fields = fields,
    deduplicationKey = dedupKey, contentHash = contentHash, schemaVersion = schemaVersion,
)

internal fun EventFieldEntity.toPublic() = StoredField(ruleId, name, enumOr(type, FieldType.STRING), valueText, valueNumber)

internal fun EventRow.toPublic(): StoredEvent {
    val names = ruleNames?.split(EventQuery.RS)?.filter { it.isNotEmpty() }.orEmpty()
    val fields = fieldSummary.orEmpty().split(EventQuery.RS).filter { it.isNotEmpty() }.mapNotNull {
        val p = it.split(EventQuery.US)
        if (p.size != 5) return@mapNotNull null
        StoredField(p[3].toLongOrNull() ?: 0, p[0], enumOr(p[1], FieldType.STRING), p[2], p[4].toDoubleOrNull())
    }
    return event.toPublic(names, fields)
}

internal fun CollectionLogEntity.toPublic() = ProcessingLog(time, kind, path, detail)
internal fun CheckpointEntity.toPublic() = Checkpoint(key, value, updatedAt)
