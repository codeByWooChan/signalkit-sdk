package io.github.codebywoochan.signalkit.core

/** Schema version stamped on every [SignalEvent]. Bumped when the meaning of a field changes. */
public const val EVENT_SCHEMA_VERSION: Int = 1

/** Where a signal came from. */
public enum class SourceType { SMS, PUSH }

/**
 * How a signal reached the SDK. Recorded for diagnostics only; it is not part of the dedup key,
 * so the same message arriving by two paths is still stored once.
 */
public enum class CollectionPath(public val sourceType: SourceType) {
    SMS_REALTIME(SourceType.SMS),
    SMS_HISTORY(SourceType.SMS),
    PUSH_REALTIME(SourceType.PUSH),
    PUSH_RECOVERY(SourceType.PUSH),
}

/**
 * Relationship of a stored event to earlier events with the same notification key.
 *
 * - [NEW]: first time this source message is seen.
 * - [UPDATED]: same notification key, different content.
 * - [REPOSTED]: same notification key and content, posted at a different time. Kept rather than
 *   dropped, because it may be a genuinely repeated event (for example two identical purchases).
 */
public enum class EventType { NEW, UPDATED, REPOSTED }

/** Downstream (host app) processing state. The SDK always stores new events as [PENDING]. */
public enum class ProcessingStatus { PENDING, PROCESSED, IGNORED, FAILED }

/**
 * A message as collected, before any filtering. Lives in memory only and is never persisted as is.
 *
 * Intentionally not a data class: [toString] reports lengths and flags instead of the sender,
 * title and body, so logging a signal by accident does not leak message content.
 */
public class RawSignal(
    public val path: CollectionPath,
    /** Posting app's package name for push; `null` for SMS. */
    public val sourcePackage: String?,
    public val applicationName: String?,
    /** Normalized sender ([SenderNormalizer]) for SMS; `null` for push. */
    public val sender: String?,
    public val title: String?,
    public val body: String,
    /** Epoch millis of the original event: SMS service-center timestamp, or `StatusBarNotification.postTime`. */
    public val eventTime: Long,
    /** Epoch millis at which the SDK received the signal. */
    public val receivedAt: Long,
    public val notificationId: Int? = null,
    public val notificationKey: String? = null,
) {
    public val sourceType: SourceType get() = path.sourceType

    override fun toString(): String =
        "RawSignal(path=$path, pkg=$sourcePackage, hasSender=${sender != null}, " +
            "titleLen=${title?.length ?: 0}, bodyLen=${body.length}, eventTime=$eventTime)"
}

/** Persisted event metadata. Holds neither the message text nor any domain-specific fields. */
public data class SignalEvent(
    val eventId: String,
    val sourceType: SourceType,
    val path: CollectionPath,
    val sourcePackage: String?,
    val applicationName: String?,
    val sender: String?,
    val eventTime: Long,
    val receivedAt: Long,
    val notificationId: Int?,
    val notificationKey: String?,
    val eventType: EventType,
    val deduplicationKey: String,
    val contentHash: String,
    val processingStatus: ProcessingStatus = ProcessingStatus.PENDING,
    val schemaVersion: Int = EVENT_SCHEMA_VERSION,
)

/** Result of passing one signal through the pipeline. Safe to log: it carries no message content. */
public enum class IngestOutcome {
    STORED,
    DUPLICATE,
    NO_RULE_MATCH,
    /** A rule matched, but a required field could not be extracted, so nothing was stored. */
    REQUIRED_FIELD_MISSING,
    STORAGE_DISABLED_BY_RULE,
    FILTERED_SENSITIVE,
    NOT_ALLOWED,
    COLLECTION_DISABLED,
    FAILED,
}

/**
 * Decides which sources may be collected at all. Checked before any user rule runs.
 * Implementations should deny by default: nothing is collected until the user allows it.
 */
public interface SourcePolicy {
    public fun isCollectionEnabled(): Boolean
    /** Per-source switch for realtime collection. Not applied to imports the user starts explicitly. */
    public fun isSourceEnabled(type: SourceType): Boolean = true
    public fun isPackageAllowed(packageName: String): Boolean
    /** @param normalizedSender output of [SenderNormalizer.normalize]. */
    public fun isSenderAllowed(normalizedSender: String): Boolean
}

/**
 * Single entry point through which collectors hand over signals. Filtering, storage and any
 * domain handling are up to the implementation.
 */
public fun interface SignalSink {
    public suspend fun accept(signal: RawSignal): IngestOutcome
}
