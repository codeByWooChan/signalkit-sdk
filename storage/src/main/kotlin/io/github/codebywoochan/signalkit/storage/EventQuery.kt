package io.github.codebywoochan.signalkit.storage

import androidx.sqlite.db.SimpleSQLiteQuery
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.SourceType

/**
 * Event search criteria. Every property is optional; non-null properties are combined with AND.
 *
 * Times are epoch millis. [from] and [toExclusive] apply to the event time.
 */
public data class EventFilter(
    val from: Long? = null,
    val toExclusive: Long? = null,
    val sourceType: SourceType? = null,
    val path: CollectionPath? = null,
    val ruleId: Long? = null,
    /** Substring match on app name, package, sender, extracted field values and masked body. */
    val keyword: String? = null,
    val fieldName: String? = null,
    val fieldValue: String? = null,
    /**
     * Inclusive numeric range on [fieldName]. Without a [fieldName], any numeric field may match.
     * When a range is set, [fieldValue] is ignored.
     */
    val minNumber: Double? = null,
    val maxNumber: Double? = null,
    val sender: String? = null,
    val sourcePackage: String? = null,
    /** Lower bound on the time the event was stored, e.g. "stored today". */
    val storedFrom: Long? = null,
) {
    /**
     * Number of active criteria, for a filter badge. The date range, [keyword] and [fieldValue]
     * are not counted.
     */
    val activeCount: Int
        get() = listOfNotNull(sourceType, path, ruleId, fieldName, minNumber, maxNumber, sender, sourcePackage, storedFrom).size
}

/**
 * Builds the event search SQL. All user input is passed as bind arguments, never concatenated.
 *
 * Field filters use `e.id IN (SELECT ...)` instead of a correlated EXISTS: EXISTS re-scans the
 * field index for every event row, and a numeric range search over 100k events took about 27 s.
 * The rule filter is the exception (see below).
 */
internal object EventQuery {
    private const val SELECT = """
        SELECT e.*,
          (SELECT group_concat(r.name, char(30)) FROM event_rule_matches m JOIN collection_rules r ON r.id = m.rule_id
             WHERE m.event_row_id = e.id) AS rule_names,
          (SELECT group_concat(x, char(30)) FROM (SELECT f.name || char(31) || f.type || char(31) || f.value_text || char(31) ||
             f.rule_id || char(31) || IFNULL(f.value_number, '') AS x
             FROM event_fields f WHERE f.event_row_id = e.id ORDER BY f.rule_id, f.id)) AS field_summary
        FROM events e"""

    fun build(filter: EventFilter, limit: Int? = null): SimpleSQLiteQuery {
        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()
        filter.from?.let { where += "e.event_time >= ?"; args += it }
        filter.toExclusive?.let { where += "e.event_time < ?"; args += it }
        filter.sourceType?.let { where += "e.source_type = ?"; args += it.name }
        filter.path?.let { where += "e.path = ?"; args += it.name }
        filter.ruleId?.let {
            // EXISTS is fine here: each row is a primary-key lookup on (event_row_id, rule_id) and the
            // scan stops at LIMIT. IN would materialize the whole set, which for a rule matching most
            // events took about 2 s on 100k rows.
            where += "EXISTS (SELECT 1 FROM event_rule_matches m WHERE m.event_row_id = e.id AND m.rule_id = ?)"; args += it
        }
        filter.keyword?.trim()?.takeIf { it.isNotEmpty() }?.let {
            val like = "%" + escapeLike(it) + "%"
            where += "(e.application_name LIKE ? ESCAPE '\\' OR e.source_package LIKE ? ESCAPE '\\' OR e.sender LIKE ? ESCAPE '\\'" +
                " OR e.masked_body LIKE ? ESCAPE '\\'" +
                " OR e.id IN (SELECT f.event_row_id FROM event_fields f WHERE f.value_text LIKE ? ESCAPE '\\'))"
            repeat(5) { args += like }
        }
        filter.sender?.let { where += "e.sender = ?"; args += it }
        filter.sourcePackage?.let { where += "e.source_package = ?"; args += it }
        filter.storedFrom?.let { where += "e.stored_at >= ?"; args += it }
        val fieldName = filter.fieldName?.trim()?.takeIf { it.isNotEmpty() }
        if (filter.minNumber != null || filter.maxNumber != null) {
            val cond = StringBuilder("e.id IN (SELECT f.event_row_id FROM event_fields f WHERE f.value_number IS NOT NULL")
            if (fieldName != null) { cond.append(" AND f.name = ?"); args += fieldName }
            filter.minNumber?.let { cond.append(" AND f.value_number >= ?"); args += it }
            filter.maxNumber?.let { cond.append(" AND f.value_number <= ?"); args += it }
            where += cond.append(")").toString()
        } else if (fieldName != null) {
            val value = filter.fieldValue?.trim()?.takeIf { it.isNotEmpty() }
            if (value != null) {
                where += "e.id IN (SELECT f.event_row_id FROM event_fields f WHERE f.name = ? AND f.value_text = ?)"
                args += fieldName; args += value
            } else {
                where += "e.id IN (SELECT f.event_row_id FROM event_fields f WHERE f.name = ?)"
                args += fieldName
            }
        }
        val sql = buildString {
            append(SELECT)
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY e.event_time DESC, e.id DESC")
            if (limit != null) append(" LIMIT ").append(limit)
        }
        return SimpleSQLiteQuery(sql, args.toTypedArray())
    }

    const val RS = "\u001E"
    const val US = "\u001F"

    fun escapeLike(s: String) = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}
