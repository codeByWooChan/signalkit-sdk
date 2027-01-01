package io.github.codebywoochan.signalkit.rules

import java.time.format.DateTimeFormatter

/** A problem found by [RuleValidator]. [path] locates the offending part, e.g. `condition.0.1` or `fields.2(amount)`. */
public data class ValidationIssue(val path: String, val message: String)

/**
 * Checks a rule before it is saved or used. A rule is valid only when [validate] returns an empty list.
 *
 * Besides structural limits, it rejects rules that would match every allowed message (no
 * conditions and no sender or package filter), regexes that do not compile, and the not yet
 * supported `ENCRYPTED` storage policy.
 */
public object RuleValidator {
    public const val MAX_DEPTH: Int = 8
    public const val MAX_NODES: Int = 100
    public const val MAX_FIELDS: Int = 30
    private val fieldName = Regex("^[\\p{L}\\p{N}_]{1,40}$")
    private val booleanValues = setOf("true", "false")

    public fun validate(rule: Rule): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        if (rule.name.isBlank()) issues += ValidationIssue("name", "Rule name is required")
        if (rule.storagePolicy == StoragePolicy.ENCRYPTED) {
            issues += ValidationIssue("storagePolicy", "ENCRYPTED storage is not available yet")
        }
        val d = rule.definition
        if (d.sources.sourceTypes.isEmpty()) issues += ValidationIssue("sources", "Select SMS, PUSH or both")
        var nodes = 0
        fun walk(c: Condition, path: String, depth: Int) {
            nodes++
            if (depth > MAX_DEPTH) {
                issues += ValidationIssue(path, "Conditions can be nested at most $MAX_DEPTH levels"); return
            }
            when (c) {
                is ConditionGroup -> c.children.forEachIndexed { i, child -> walk(child, "$path.$i", depth + 1) }
                is MatchCondition -> {
                    if (c.value.isEmpty()) issues += ValidationIssue(path, "Condition value is empty")
                    else if (c.operator == MatchOperator.REGEX) SafeRegex.validate(c.value)?.let { issues += ValidationIssue(path, it) }
                }
            }
        }
        walk(d.condition, "condition", 1)
        if (d.matchesEverything()) {
            issues += ValidationIssue("condition", "Add at least one condition, or limit the rule to specific senders or apps")
        }
        if (nodes > MAX_NODES) issues += ValidationIssue("condition", "At most $MAX_NODES conditions are allowed")

        if (d.fields.size > MAX_FIELDS) issues += ValidationIssue("fields", "At most $MAX_FIELDS fields are allowed")
        val seen = mutableSetOf<String>()
        d.fields.forEachIndexed { i, f ->
            val p = "fields.$i(${f.name})"
            if (!fieldName.matches(f.name)) issues += ValidationIssue(p, "Field name must be 1-40 letters, digits or underscores")
            if (!seen.add(f.name)) issues += ValidationIssue(p, "Duplicate field name")
            when (f.method) {
                ExtractionMethod.REGEX -> {
                    val err = SafeRegex.validate(f.pattern)
                    if (err != null) issues += ValidationIssue(p, err)
                    else {
                        val groups = SafeRegex.groupCount(f.pattern)
                        if (f.group < 0 || (groups > 0 && f.group > groups)) issues += ValidationIssue(p, "Group number is outside the $groups groups of the regex")
                    }
                }
                ExtractionMethod.KEYWORD_MAP -> {
                    if (f.keywords.isEmpty()) issues += ValidationIssue(p, "Add at least one keyword mapping")
                    if (f.keywords.any { it.keyword.isEmpty() }) issues += ValidationIssue(p, "Keyword is empty")
                }
            }
            if (f.type == FieldType.ENUM && f.keywords.isEmpty()) issues += ValidationIssue(p, "ENUM fields need keyword mappings for allowed values")
            if (f.type == FieldType.BOOLEAN && f.method == ExtractionMethod.KEYWORD_MAP &&
                f.keywords.any { it.value.lowercase() !in booleanValues }
            ) issues += ValidationIssue(p, "BOOLEAN mapping values must be true or false")
            if (f.type == FieldType.DATETIME) {
                if (f.dateFormat.isNullOrBlank()) issues += ValidationIssue(p, "DATETIME fields need a date format (e.g. MM/dd HH:mm)")
                else try { DateTimeFormatter.ofPattern(f.dateFormat) } catch (e: IllegalArgumentException) {
                    issues += ValidationIssue(p, "Invalid date format: ${e.message}")
                }
            }
        }
        return issues
    }
}

/** `true` if the tree contains no [MatchCondition] at all. */
internal fun Condition.hasNoLeaf(): Boolean = when (this) {
    is MatchCondition -> false
    is ConditionGroup -> children.all { it.hasNoLeaf() }
}

/**
 * A rule with no conditions and no sender or package filter would match every allowed message.
 * That is almost always a rule saved before its keywords were filled in, so the validator rejects
 * it and the engine never treats it as a match, even if one was stored anyway.
 */
internal fun RuleDefinition.matchesEverything(): Boolean =
    condition.hasNoLeaf() && sources.senders.isEmpty() && sources.packages.isEmpty()
