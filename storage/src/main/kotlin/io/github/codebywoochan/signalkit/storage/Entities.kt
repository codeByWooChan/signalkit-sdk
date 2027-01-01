package io.github.codebywoochan.signalkit.storage

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Source-independent event metadata. The original body is never stored; only a masked body is
 * kept, and only when a matching rule uses the MASKED policy.
 *
 * The unique `dedup_key` ensures the same source message is stored once regardless of which
 * collection path delivered it.
 */
@Entity(
    tableName = "events",
    indices = [
        Index(value = ["event_id"], unique = true),
        Index(value = ["dedup_key"], unique = true),
        Index(value = ["event_time"]),
        Index(value = ["received_at"]),
        Index(value = ["source_type", "event_time"]),
        Index(value = ["notification_key"]),
        Index(value = ["content_hash"]),
        Index(value = ["stored_at"]),
    ],
)
internal data class EventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "event_id") val eventId: String,
    @ColumnInfo(name = "source_type") val sourceType: String,
    @ColumnInfo(name = "path") val path: String,
    @ColumnInfo(name = "source_package") val sourcePackage: String?,
    @ColumnInfo(name = "application_name") val applicationName: String?,
    @ColumnInfo(name = "sender") val sender: String?,
    @ColumnInfo(name = "event_time") val eventTime: Long,
    @ColumnInfo(name = "received_at") val receivedAt: Long,
    @ColumnInfo(name = "notification_id") val notificationId: Int?,
    @ColumnInfo(name = "notification_key") val notificationKey: String?,
    @ColumnInfo(name = "event_type") val eventType: String,
    @ColumnInfo(name = "dedup_key") val dedupKey: String,
    @ColumnInfo(name = "content_hash") val contentHash: String,
    @ColumnInfo(name = "processing_status") val processingStatus: String,
    @ColumnInfo(name = "schema_version") val schemaVersion: Int,
    /** Set only under the MASKED policy. Plain-text bodies are never stored. */
    @ColumnInfo(name = "masked_body") val maskedBody: String? = null,
    /** Time the row was written. Rows migrated from schema 1 are backfilled with received_at. */
    @ColumnInfo(name = "stored_at", defaultValue = "0") val storedAt: Long = 0,
    /** For UPDATED/REPOSTED events, the previous event with the same notification key. */
    @ColumnInfo(name = "previous_event_row_id") val previousEventRowId: Long? = null,
    /**
     * An earlier event that probably came from the same source message but has a different dedup
     * key, e.g. the same SMS seen in real time and in a history scan with different timestamps.
     * Suspects are flagged, never deleted automatically.
     */
    @ColumnInfo(name = "duplicate_suspect_of") val duplicateSuspectOf: Long? = null,
)

/**
 * A user-defined collection rule. The condition tree and field extractors are stored together
 * in `definition_json` rather than normalized into separate tables; see docs/DESIGN.md.
 */
@Entity(tableName = "collection_rules")
internal data class RuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val enabled: Boolean,
    val version: Int,
    @ColumnInfo(name = "storage_policy") val storagePolicy: String,
    @ColumnInfo(name = "definition_json") val definitionJson: String,
    @ColumnInfo(name = "format_version") val formatVersion: Int,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

/**
 * Rule version history, one row per saved version. There is deliberately no foreign key: history
 * outlives rule deletion so you can still see which definition matched an event.
 */
@Entity(tableName = "rule_versions", primaryKeys = ["rule_id", "version"])
internal data class RuleVersionEntity(
    @ColumnInfo(name = "rule_id") val ruleId: Long,
    val version: Int,
    val name: String,
    @ColumnInfo(name = "storage_policy") val storagePolicy: String,
    @ColumnInfo(name = "definition_json") val definitionJson: String,
    @ColumnInfo(name = "format_version") val formatVersion: Int,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

/** Event-to-rule matches. One row per (event, rule) pair, so reprocessing is idempotent. */
@Entity(
    tableName = "event_rule_matches",
    primaryKeys = ["event_row_id", "rule_id"],
    foreignKeys = [
        ForeignKey(entity = EventEntity::class, parentColumns = ["id"], childColumns = ["event_row_id"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = RuleEntity::class, parentColumns = ["id"], childColumns = ["rule_id"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("rule_id")],
)
internal data class EventRuleMatchEntity(
    @ColumnInfo(name = "event_row_id") val eventRowId: Long,
    @ColumnInfo(name = "rule_id") val ruleId: Long,
    @ColumnInfo(name = "rule_version") val ruleVersion: Int,
    @ColumnInfo(name = "matched_at") val matchedAt: Long,
)

/** Field values extracted by each rule, kept apart from the generic event columns. */
@Entity(
    tableName = "event_fields",
    foreignKeys = [
        ForeignKey(entity = EventEntity::class, parentColumns = ["id"], childColumns = ["event_row_id"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = RuleEntity::class, parentColumns = ["id"], childColumns = ["rule_id"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [
        Index(value = ["event_row_id", "rule_id", "name"], unique = true),
        Index(value = ["rule_id"]),
        Index(value = ["name", "value_text"]),
        Index(value = ["name", "value_number"]),
    ],
)
internal data class EventFieldEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "event_row_id") val eventRowId: Long,
    @ColumnInfo(name = "rule_id") val ruleId: Long,
    val name: String,
    val type: String,
    @ColumnInfo(name = "value_text") val valueText: String,
    @ColumnInfo(name = "value_number") val valueNumber: Double?,
)

/** Checkpoints such as the last seen time per collection path, used as the recovery baseline. */
@Entity(tableName = "collection_checkpoints")
internal data class CheckpointEntity(
    @PrimaryKey val key: String,
    val value: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

/** Collection outcome log. Never holds message content such as bodies, titles or senders. */
@Entity(
    tableName = "collection_logs",
    indices = [Index("time"), Index(value = ["kind", "time"])],
)
internal data class CollectionLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val time: Long,
    val kind: String,
    val path: String?,
    val detail: String?,
)
