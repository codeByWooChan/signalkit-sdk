package io.github.codebywoochan.signalkit.storage

import androidx.paging.PagingSource
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

/** An event row joined with its matched rule names and a summary of extracted fields. */
internal data class EventRow(
    @Embedded val event: EventEntity,
    @ColumnInfo(name = "rule_names") val ruleNames: String?,
    @ColumnInfo(name = "field_summary") val fieldSummary: String?,
)

internal data class EventRef(val id: Long, @ColumnInfo(name = "content_hash") val contentHash: String)

// Public aggregate results. They carry no Room annotations, so query column aliases must match
// the property names exactly.

/** Number of collection log entries of a given [LifecycleLog] [kind]. */
public data class KindCount(val kind: String, val count: Int)

/** Number of collection log entries per [LifecycleLog] [kind] and collection [path] (`null` if unrecorded). */
public data class KindPathCount(val kind: String, val path: String?, val count: Int)

/**
 * Number of events stored per day and source type.
 *
 * @property day local-date epoch day (days since 1970-01-01 in the device time zone).
 * @property sourceType `SMS` or `PUSH`.
 */
public data class DayCount(val day: Long, val sourceType: String, val count: Int)

/**
 * Match statistics for one rule.
 *
 * @property today matches since the start of the current local day.
 * @property lastAt epoch millis of the most recent match, or `null` if the rule never matched.
 */
public data class RuleStat(val ruleId: Long, val today: Int, val lastAt: Long?)

/**
 * A rule that matched an event, with the rule version in effect at match time.
 *
 * [ruleName] is the name from that version, falling back to the current rule name; `null` if
 * both the rule and its version history have been deleted.
 */
public data class RuleMatch(val ruleId: Long, val ruleVersion: Int, val matchedAt: Long, val ruleName: String?)

/**
 * Aggregated collection outcomes over a time window, built from the collection log only.
 * Contains counts and timestamps, never message content.
 */
public data class DiagnosticSummary(
    val received: Int = 0,
    val stored: Int = 0,
    val storedSuspect: Int = 0,
    val storedWithFieldErrors: Int = 0,
    val duplicate: Int = 0,
    val noRuleMatch: Int = 0,
    val requiredFieldMissing: Int = 0,
    val storageDisabled: Int = 0,
    val sensitive: Int = 0,
    val failed: Int = 0,
    val retried: Int = 0,
    val lastReceivedAt: Long? = null,
    val lastStoredAt: Long? = null,
)

@Dao
internal interface EventDao {
    /** Returns -1 when the dedup_key or event_id already exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(event: EventEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMatches(matches: List<EventRuleMatchEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFields(fields: List<EventFieldEntity>)

    @Query("SELECT id FROM events WHERE dedup_key = :key LIMIT 1")
    suspend fun idByDedupKey(key: String): Long?

    @Query("SELECT id, content_hash FROM events WHERE notification_key = :key ORDER BY event_time DESC, id DESC LIMIT 1")
    suspend fun latestForNotification(key: String): EventRef?

    /** Closest SMS event with the same sender and content within the window (duplicate-suspect candidate). */
    @Query(
        "SELECT id FROM events WHERE source_type = 'SMS' AND sender = :sender AND content_hash = :hash " +
            "AND ABS(event_time - :time) <= :windowMs ORDER BY ABS(event_time - :time) LIMIT 1",
    )
    suspend fun smsSuspect(sender: String, hash: String, time: Long, windowMs: Long): Long?

    /**
     * Closest PUSH event from the same app with the same content but a different notification key,
     * within the window (duplicate-suspect candidate).
     */
    @Query(
        "SELECT id FROM events WHERE source_type = 'PUSH' AND source_package = :pkg AND content_hash = :hash " +
            "AND (notification_key IS NULL OR notification_key != :notificationKey) " +
            "AND ABS(event_time - :time) <= :windowMs ORDER BY ABS(event_time - :time) LIMIT 1",
    )
    suspend fun pushSuspect(pkg: String, hash: String, notificationKey: String, time: Long, windowMs: Long): Long?

    @RawQuery(observedEntities = [EventEntity::class, EventRuleMatchEntity::class, EventFieldEntity::class, RuleEntity::class])
    fun page(query: SupportSQLiteQuery): PagingSource<Int, EventRow>

    @RawQuery
    suspend fun list(query: SupportSQLiteQuery): List<EventRow>

    @RawQuery(observedEntities = [EventEntity::class, EventRuleMatchEntity::class, EventFieldEntity::class, RuleEntity::class])
    fun observeList(query: SupportSQLiteQuery): Flow<List<EventRow>>

    @Query("SELECT * FROM events WHERE id = :id")
    suspend fun get(id: Long): EventEntity?

    @Query("SELECT * FROM event_fields WHERE event_row_id = :eventRowId ORDER BY rule_id, id")
    suspend fun fieldsOf(eventRowId: Long): List<EventFieldEntity>

    @Query(
        "SELECT m.rule_id AS ruleId, m.rule_version AS ruleVersion, m.matched_at AS matchedAt, COALESCE(v.name, r.name) AS ruleName FROM event_rule_matches m " +
            "LEFT JOIN rule_versions v ON v.rule_id = m.rule_id AND v.version = m.rule_version " +
            "LEFT JOIN collection_rules r ON r.id = m.rule_id WHERE m.event_row_id = :eventRowId ORDER BY m.rule_id",
    )
    suspend fun matchesOf(eventRowId: Long): List<RuleMatch>

    @Query("SELECT * FROM events WHERE notification_key = :key AND id != :excludeId ORDER BY event_time DESC LIMIT 20")
    suspend fun sameNotification(key: String, excludeId: Long): List<EventEntity>

    @Query("SELECT * FROM events WHERE duplicate_suspect_of = :id OR id = (SELECT duplicate_suspect_of FROM events WHERE id = :id)")
    suspend fun suspectsAround(id: Long): List<EventEntity>

    @Query("SELECT COUNT(*) FROM events")
    fun observeCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM events")
    suspend fun count(): Int

    @Query("SELECT MAX(received_at) FROM events")
    fun observeLastReceivedAt(): Flow<Long?>

    @Query("SELECT MAX(stored_at) FROM events")
    fun observeLastStoredAt(): Flow<Long?>

    @Query("DELETE FROM events WHERE event_time < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long): Int

    @Query("SELECT COUNT(*) FROM events WHERE event_time >= :from AND event_time < :to")
    suspend fun countInRange(from: Long, to: Long): Int

    @Query("DELETE FROM events WHERE event_time >= :from AND event_time < :to")
    suspend fun deleteInRange(from: Long, to: Long): Int

    @Query("SELECT COUNT(*) FROM events WHERE stored_at >= :from AND stored_at < :to")
    suspend fun countStoredInRange(from: Long, to: Long): Int

    @Query("DELETE FROM events WHERE stored_at >= :from AND stored_at < :to")
    suspend fun deleteStoredInRange(from: Long, to: Long): Int

    @Query("DELETE FROM events")
    suspend fun deleteAll(): Int

    @Query("DELETE FROM events WHERE id = :id")
    suspend fun deleteById(id: Long): Int

    @Query("UPDATE events SET processing_status = :status WHERE event_id = :eventId")
    suspend fun updateStatus(eventId: String, status: String): Int

    @Query("SELECT DISTINCT name FROM event_fields ORDER BY name")
    fun observeFieldNames(): Flow<List<String>>

    @Query("SELECT DISTINCT name FROM event_fields WHERE value_number IS NOT NULL ORDER BY name")
    fun observeNumericFieldNames(): Flow<List<String>>

    @Query("SELECT DISTINCT source_package FROM events WHERE source_package IS NOT NULL ORDER BY source_package")
    fun observePackages(): Flow<List<String>>

    @Query("SELECT DISTINCT sender FROM events WHERE sender IS NOT NULL ORDER BY sender")
    fun observeSenders(): Flow<List<String>>

    /** Stored events per local day; [offsetMs] is the device time zone offset. */
    @Query(
        "SELECT (stored_at + :offsetMs) / 86400000 AS day, source_type AS sourceType, COUNT(*) AS count FROM events " +
            "WHERE stored_at >= :from GROUP BY day, source_type ORDER BY day",
    )
    fun observeDaily(from: Long, offsetMs: Long): Flow<List<DayCount>>
}

@Dao
internal interface RuleDao {
    @Query("SELECT * FROM collection_rules ORDER BY id")
    fun observeAll(): Flow<List<RuleEntity>>

    @Query("SELECT * FROM collection_rules ORDER BY id")
    suspend fun all(): List<RuleEntity>

    @Query("SELECT * FROM collection_rules WHERE enabled = 1 ORDER BY id")
    suspend fun enabled(): List<RuleEntity>

    @Query("SELECT * FROM collection_rules WHERE id = :id")
    suspend fun get(id: Long): RuleEntity?

    @Insert
    suspend fun insert(rule: RuleEntity): Long

    @androidx.room.Update
    suspend fun update(rule: RuleEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertVersion(version: RuleVersionEntity)

    @Query("SELECT * FROM rule_versions WHERE rule_id = :ruleId ORDER BY version DESC")
    fun observeVersions(ruleId: Long): Flow<List<RuleVersionEntity>>

    @Query("SELECT * FROM rule_versions WHERE rule_id = :ruleId AND version = :version")
    suspend fun version(ruleId: Long, version: Int): RuleVersionEntity?

    @Query("UPDATE collection_rules SET enabled = :enabled, updated_at = :now WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean, now: Long)

    @Query("DELETE FROM collection_rules WHERE id = :id")
    suspend fun delete(id: Long)

    /** Per-rule match count since [todayStart] and the last match time. */
    @Query(
        "SELECT rule_id AS ruleId, SUM(CASE WHEN matched_at >= :todayStart THEN 1 ELSE 0 END) AS today, MAX(matched_at) AS lastAt " +
            "FROM event_rule_matches GROUP BY rule_id",
    )
    fun observeStats(todayStart: Long): Flow<List<RuleStat>>
}

@Dao
internal interface LogDao {
    @Insert
    suspend fun insert(log: CollectionLogEntity)

    @Query("SELECT kind, COUNT(*) AS count FROM collection_logs WHERE time >= :since GROUP BY kind")
    fun observeCountsSince(since: Long): Flow<List<KindCount>>

    @Query("SELECT kind, COUNT(*) AS count FROM collection_logs WHERE time >= :since GROUP BY kind")
    suspend fun countsSince(since: Long): List<KindCount>

    @Query("SELECT kind, path, COUNT(*) AS count FROM collection_logs WHERE time >= :since GROUP BY kind, path")
    fun observeCountsByPath(since: Long): Flow<List<KindPathCount>>

    @Query("SELECT * FROM collection_logs ORDER BY time DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<CollectionLogEntity>>

    @Query(
        "SELECT " +
            "SUM(CASE WHEN kind IN ('STORED','DUPLICATE','NO_RULE_MATCH','REQUIRED_FIELD_MISSING','STORAGE_DISABLED_BY_RULE','FILTERED_SENSITIVE','FAILED') THEN 1 ELSE 0 END) AS `received`, " +
            "SUM(CASE WHEN kind = 'STORED' THEN 1 ELSE 0 END) AS `stored`, " +
            "SUM(CASE WHEN kind = 'STORED' AND detail LIKE '%suspect%' THEN 1 ELSE 0 END) AS `storedSuspect`, " +
            "SUM(CASE WHEN kind = 'STORED' AND detail LIKE '%field_errors%' THEN 1 ELSE 0 END) AS `storedWithFieldErrors`, " +
            "SUM(CASE WHEN kind = 'DUPLICATE' THEN 1 ELSE 0 END) AS `duplicate`, " +
            "SUM(CASE WHEN kind = 'NO_RULE_MATCH' THEN 1 ELSE 0 END) AS `noRuleMatch`, " +
            "SUM(CASE WHEN kind = 'REQUIRED_FIELD_MISSING' THEN 1 ELSE 0 END) AS `requiredFieldMissing`, " +
            "SUM(CASE WHEN kind = 'STORAGE_DISABLED_BY_RULE' THEN 1 ELSE 0 END) AS `storageDisabled`, " +
            "SUM(CASE WHEN kind = 'FILTERED_SENSITIVE' THEN 1 ELSE 0 END) AS `sensitive`, " +
            "SUM(CASE WHEN kind IN ('FAILED','DISPATCH_FAILED') THEN 1 ELSE 0 END) AS `failed`, " +
            "SUM(CASE WHEN detail LIKE '%retried%' THEN 1 ELSE 0 END) AS `retried`, " +
            "MAX(CASE WHEN kind IN ('STORED','DUPLICATE','NO_RULE_MATCH','REQUIRED_FIELD_MISSING','STORAGE_DISABLED_BY_RULE','FILTERED_SENSITIVE','FAILED') THEN time ELSE NULL END) AS `lastReceivedAt`, " +
            "MAX(CASE WHEN kind = 'STORED' THEN time ELSE NULL END) AS `lastStoredAt` " +
            "FROM collection_logs WHERE time >= :since",
    )
    fun observeSummary(since: Long): Flow<DiagnosticSummary>

    @Query("SELECT * FROM collection_logs WHERE kind IN (:kinds) ORDER BY time DESC, id DESC LIMIT :limit")
    fun observeRecentOfKinds(kinds: List<String>, limit: Int): Flow<List<CollectionLogEntity>>

    @Query("SELECT * FROM collection_logs WHERE kind = :kind ORDER BY time DESC, id DESC LIMIT :limit")
    fun observeRecentOf(kind: String, limit: Int): Flow<List<CollectionLogEntity>>

    @Query("SELECT MAX(time) FROM collection_logs WHERE kind IN (:kinds)")
    fun observeLastTimeOf(kinds: List<String>): Flow<Long?>

    @Query("DELETE FROM collection_logs WHERE time < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long): Int

    @Query("DELETE FROM collection_logs")
    suspend fun deleteAll()
}

@Dao
internal interface CheckpointDao {
    @Upsert
    suspend fun put(checkpoint: CheckpointEntity)

    @Query("SELECT value FROM collection_checkpoints WHERE `key` = :key")
    suspend fun get(key: String): Long?

    @Query("SELECT * FROM collection_checkpoints")
    fun observeAll(): Flow<List<CheckpointEntity>>

    @Query("DELETE FROM collection_checkpoints")
    suspend fun deleteAll()
}
