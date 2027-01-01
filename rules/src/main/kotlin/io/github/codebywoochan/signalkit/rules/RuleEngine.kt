package io.github.codebywoochan.signalkit.rules

import io.github.codebywoochan.signalkit.core.SourceType
import io.github.codebywoochan.signalkit.core.TextNormalizer
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField

/**
 * Input to the rule engine. Create it only for signals that already passed the source allow-list
 * and sensitive-content checks. [toString] omits the sender, title and body.
 *
 * @param zone time zone for `DATETIME` fields.
 */
public data class RuleInput(
    val sourceType: SourceType,
    val sender: String?,
    val packageName: String?,
    val title: String?,
    val body: String,
    val eventTime: Long,
    val zone: ZoneId = ZoneId.systemDefault(),
) {
    override fun toString(): String = "RuleInput($sourceType, pkg=$packageName, bodyLen=${body.length})"
}

/** Per-node result of evaluating a condition tree; lets a rule editor show which conditions failed. [error] is set on timeout or an invalid regex. */
public data class ConditionTrace(
    val condition: Condition,
    val result: Boolean,
    val children: List<ConditionTrace> = emptyList(),
    val error: String? = null,
)

/** A value extracted by a [FieldSpec]. [text] is the normalized string form. */
public data class ExtractedField(
    val name: String,
    val type: FieldType,
    val text: String,
    /** Numeric form: the number for INTEGER/DECIMAL, epoch millis for DATETIME, 1/0 for BOOLEAN; otherwise `null`. */
    val number: Double? = null,
)

/** Why a field could not be extracted or converted. [message] never contains message text. */
public data class FieldError(val name: String, val message: String)

/** Full evaluation of one rule against one input. [trace] is `null` when the source filter did not match or the rule has no conditions. */
public data class RuleEvaluation(
    val rule: Rule,
    val sourceMatched: Boolean,
    val trace: ConditionTrace?,
    val fields: List<ExtractedField>,
    val fieldErrors: List<FieldError>,
    val matched: Boolean,
)

/** Whether any form of the body should be stored for a result. */
public enum class BodyStorage { NONE, MASKED }

/** Evaluations of all considered rules for one input. */
public data class EngineResult(
    val evaluations: List<RuleEvaluation>,
) {
    val matches: List<RuleEvaluation> get() = evaluations.filter { it.matched }
    /** Matches whose storage policy is not `DISABLED`. */
    val storingMatches: List<RuleEvaluation> get() = matches.filter { it.rule.storagePolicy != StoragePolicy.DISABLED }
    val shouldStore: Boolean get() = storingMatches.isNotEmpty()
    /** [BodyStorage.MASKED] if any storing match uses `MASKED`. `ENCRYPTED` is not implemented and maps to [BodyStorage.NONE]. */
    val bodyStorage: BodyStorage
        get() = if (storingMatches.any { it.rule.storagePolicy == StoragePolicy.MASKED }) BodyStorage.MASKED else BodyStorage.NONE
}

/**
 * Evaluates user-defined rules against a single input. Pure Kotlin and independent of storage.
 *
 * Several rules can match the same input. Regex timeouts and conversion failures never throw;
 * they show up as a non-matching [ConditionTrace] or as a [FieldError]. An instance holds only a
 * thread-safe regex cache and can be shared.
 */
public class RuleEngine(private val regex: SafeRegex = SafeRegex()) {

    /**
     * Evaluates [rules] against [input].
     *
     * @param includeDisabled also evaluate disabled rules, e.g. for a rule tester.
     */
    public fun evaluate(input: RuleInput, rules: List<Rule>, includeDisabled: Boolean = false): EngineResult =
        EngineResult(rules.filter { includeDisabled || it.enabled }.map { evaluateRule(input, it) })

    public fun evaluateRule(input: RuleInput, rule: Rule): RuleEvaluation {
        val d = rule.definition
        val sourceMatched = sourceMatches(input, d.sources)
        if (!sourceMatched) return RuleEvaluation(rule, false, null, emptyList(), emptyList(), false)
        // An empty rule would match everything; never let one through, even if it bypassed validation.
        if (d.matchesEverything()) return RuleEvaluation(rule, true, null, emptyList(), emptyList(), false)
        val trace = evalCondition(input, d.condition)
        if (!trace.result) return RuleEvaluation(rule, true, trace, emptyList(), emptyList(), false)
        val fields = mutableListOf<ExtractedField>()
        val errors = mutableListOf<FieldError>()
        for (spec in d.fields) {
            try {
                val value = extract(input, spec)
                if (value != null) fields += value
                else if (spec.required) errors += FieldError(spec.name, "Required field not found")
            } catch (e: RegexTimeoutException) {
                errors += FieldError(spec.name, e.message ?: "Timed out")
            } catch (e: IllegalArgumentException) {
                errors += FieldError(spec.name, e.message ?: "Conversion failed")
            }
        }
        val requiredMissing = d.fields.any { it.required && fields.none { f -> f.name == it.name } }
        return RuleEvaluation(rule, true, trace, fields, errors, matched = !requiredMissing)
    }

    private fun sourceMatches(input: RuleInput, s: SourceFilter): Boolean {
        if (input.sourceType !in s.sourceTypes) return false
        return when (input.sourceType) {
            SourceType.SMS -> s.senders.isEmpty() || (input.sender != null && input.sender in s.senders)
            SourceType.PUSH -> s.packages.isEmpty() || (input.packageName != null && input.packageName in s.packages)
        }
    }

    private fun targetText(input: RuleInput, target: MatchTarget): String = when (target) {
        MatchTarget.TITLE -> input.title.orEmpty()
        MatchTarget.BODY -> input.body
        MatchTarget.TEXT -> if (input.title.isNullOrBlank()) input.body else input.title + "\n" + input.body
        MatchTarget.SENDER -> input.sender.orEmpty()
        MatchTarget.PACKAGE -> input.packageName.orEmpty()
    }

    private fun evalCondition(input: RuleInput, c: Condition): ConditionTrace = when (c) {
        is ConditionGroup -> {
            val children = c.children.map { evalCondition(input, it) }
            val raw = when (c.operator) {
                GroupOperator.AND -> children.all { it.result }
                GroupOperator.OR -> children.any { it.result }
            }
            ConditionTrace(c, raw != c.negate, children)
        }
        is MatchCondition -> {
            try {
                val raw = matchLeaf(input, c)
                ConditionTrace(c, raw != c.negate)
            } catch (e: RegexTimeoutException) {
                // A timeout is a non-match even under negate, so a slow regex can never cause a match.
                ConditionTrace(c, false, error = e.message)
            } catch (e: IllegalArgumentException) {
                ConditionTrace(c, false, error = e.message)
            }
        }
    }

    private fun matchLeaf(input: RuleInput, c: MatchCondition): Boolean {
        var hay = targetText(input, c.target)
        var needle = c.value
        if (c.normalizeWhitespace) {
            hay = TextNormalizer.collapseWhitespace(hay)
            if (c.operator != MatchOperator.REGEX) needle = TextNormalizer.collapseWhitespace(needle)
        }
        return when (c.operator) {
            MatchOperator.EXACT -> hay.equals(needle, ignoreCase = !c.caseSensitive)
            MatchOperator.CONTAINS -> hay.contains(needle, ignoreCase = !c.caseSensitive)
            MatchOperator.REGEX -> regex.find(regex.compile(needle, c.caseSensitive), hay) != null
        }
    }

    private fun extract(input: RuleInput, f: FieldSpec): ExtractedField? {
        var text = targetText(input, f.target)
        if (f.normalizeWhitespace) text = TextNormalizer.collapseWhitespace(text)
        val raw: String = when (f.method) {
            ExtractionMethod.REGEX -> {
                val m = regex.find(regex.compile(f.pattern, f.caseSensitive), text) ?: return null
                val g = if (m.groups.size > 1) f.group else 0
                m.groups[g]?.value ?: return null
            }
            ExtractionMethod.KEYWORD_MAP ->
                f.keywords.firstOrNull { text.contains(it.keyword, ignoreCase = !f.caseSensitive) }?.value ?: return null
        }.trim()
        if (raw.isEmpty()) return null
        guardAgainstBodyCopy(f, raw, text)
        return convert(f, raw, input)
    }

    /**
     * Stops a regex field from copying most of the message, which would store the original text
     * under the `EXTRACTED_ONLY` policy.
     */
    private fun guardAgainstBodyCopy(f: FieldSpec, value: String, source: String) {
        if (f.method != ExtractionMethod.REGEX) return
        if (value.length > MAX_FIELD_TEXT) throw IllegalArgumentException("Value is longer than $MAX_FIELD_TEXT characters")
        if (source.length >= 30 && value.length >= source.length * 0.8) {
            throw IllegalArgumentException("Field captures most of the message; not stored")
        }
    }

    public companion object {
        /** Longest value a regex field may extract. */
        public const val MAX_FIELD_TEXT: Int = 120
    }

    private fun convert(f: FieldSpec, raw: String, input: RuleInput): ExtractedField = when (f.type) {
        FieldType.STRING -> ExtractedField(f.name, f.type, raw)
        FieldType.INTEGER -> {
            val v = raw.replace(",", "").replace(" ", "").toLongOrNull()
                ?: throw IllegalArgumentException("Not an integer")
            ExtractedField(f.name, f.type, v.toString(), v.toDouble())
        }
        FieldType.DECIMAL -> {
            val v = raw.replace(",", "").replace(" ", "").toBigDecimalOrNull()
                ?: throw IllegalArgumentException("Not a decimal number")
            val canonical = if (v.signum() == 0) "0" else v.stripTrailingZeros().toPlainString()
            ExtractedField(f.name, f.type, canonical, v.toDouble())
        }
        FieldType.BOOLEAN -> {
            val b = when (raw.lowercase()) {
                "true", "y", "yes", "1" -> true
                "false", "n", "no", "0" -> false
                else -> throw IllegalArgumentException("Not true or false")
            }
            ExtractedField(f.name, f.type, b.toString(), if (b) 1.0 else 0.0)
        }
        FieldType.ENUM -> {
            val allowed = f.keywords.map { it.value }.toSet()
            if (raw !in allowed) throw IllegalArgumentException("Not an allowed value")
            ExtractedField(f.name, f.type, raw)
        }
        FieldType.DATETIME -> {
            val eventYear = Instant.ofEpochMilli(input.eventTime).atZone(input.zone).year
            val fmt = DateTimeFormatterBuilder()
                .appendPattern(f.dateFormat ?: throw IllegalArgumentException("Date format missing"))
                .parseDefaulting(ChronoField.YEAR_OF_ERA, eventYear.toLong())
                .parseDefaulting(ChronoField.HOUR_OF_DAY, 0)
                .parseDefaulting(ChronoField.MINUTE_OF_HOUR, 0)
                .parseDefaulting(ChronoField.SECOND_OF_MINUTE, 0)
                .toFormatter()
            val dt = try { LocalDateTime.parse(raw, fmt) } catch (e: Exception) {
                throw IllegalArgumentException("Does not match date format ${f.dateFormat}")
            }
            ExtractedField(f.name, f.type, dt.toString(), dt.atZone(input.zone).toInstant().toEpochMilli().toDouble())
        }
    }
}
