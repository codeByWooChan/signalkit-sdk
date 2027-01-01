package io.github.codebywoochan.signalkit.storage

import androidx.room.withTransaction
import io.github.codebywoochan.signalkit.core.SignalKitTestingApi

/** A synthetic event row for search benchmarks. Use fake data only. */
@SignalKitTestingApi
public data class SyntheticRow(val sms: Boolean, val sender: String, val eventTime: Long, val fieldName: String, val number: Long)

/**
 * Bulk-inserts synthetic rows directly, bypassing the pipeline, in transactions of 2,000 rows.
 * For search benchmarks only: rule evaluation, source checks and dedup are all skipped, so never
 * use it on a store that holds real data.
 */
@SignalKitTestingApi
public suspend fun SignalStore.insertSyntheticRows(rows: List<SyntheticRow>, ruleId: Long, keyPrefix: String) {
    rows.chunked(2000).forEachIndexed { chunk, list ->
        db.withTransaction {
            list.forEachIndexed { i, r ->
                val k = "$keyPrefix-$chunk-$i"
                val row = db.events().insert(EventEntity(
                    eventId = k, sourceType = if (r.sms) "SMS" else "PUSH", path = "SMS_HISTORY", sourcePackage = null,
                    applicationName = null, sender = r.sender, eventTime = r.eventTime, receivedAt = r.eventTime,
                    notificationId = null, notificationKey = null, eventType = "NEW", dedupKey = k, contentHash = k,
                    processingStatus = "PENDING", schemaVersion = 1, storedAt = r.eventTime,
                ))
                if (row > 0) {
                    db.events().insertMatches(listOf(EventRuleMatchEntity(row, ruleId, 1, r.eventTime)))
                    db.events().insertFields(listOf(EventFieldEntity(0, row, ruleId, r.fieldName, "INTEGER", "${r.number}", r.number.toDouble())))
                }
            }
        }
    }
}

/** Total number of stored events, for verifying benchmark setup. */
@SignalKitTestingApi
public suspend fun SignalStore.eventCountForTesting(): Int = db.events().count()
