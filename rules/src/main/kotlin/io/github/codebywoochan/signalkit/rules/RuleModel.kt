package io.github.codebywoochan.signalkit.rules

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import io.github.codebywoochan.signalkit.core.SourceType

/**
 * Text a condition or field reads from. [TEXT] is the title and body joined by a newline
 * (just the body when there is no title).
 */
@Serializable
public enum class MatchTarget { TITLE, BODY, TEXT, SENDER, PACKAGE }

@Serializable
public enum class MatchOperator { EXACT, CONTAINS, REGEX }

@Serializable
public enum class GroupOperator { AND, OR }

/** Node of a rule's condition tree. NOT is expressed by setting [negate] on any node, including groups. */
@Serializable
public sealed interface Condition {
    public val negate: Boolean
}

/** AND/OR group of conditions. An empty AND is true; an empty OR is false. */
@Serializable
@SerialName("group")
public data class ConditionGroup(
    val operator: GroupOperator = GroupOperator.AND,
    val children: List<Condition> = emptyList(),
    override val negate: Boolean = false,
) : Condition

/** Leaf condition that compares [target] text against [value]. */
@Serializable
@SerialName("match")
public data class MatchCondition(
    val target: MatchTarget = MatchTarget.TEXT,
    val operator: MatchOperator = MatchOperator.CONTAINS,
    val value: String,
    val caseSensitive: Boolean = false,
    /** Collapse whitespace and line breaks in the target text (and in [value], unless it is a regex) before comparing. */
    val normalizeWhitespace: Boolean = true,
    override val negate: Boolean = false,
) : Condition

/**
 * Sources a rule applies to. Empty [senders] or [packages] means every allowed source of that type.
 * A rule can only narrow the global allow-list (`SourcePolicy`), never widen it.
 */
@Serializable
public data class SourceFilter(
    val sourceTypes: Set<SourceType> = setOf(SourceType.SMS, SourceType.PUSH),
    /** Normalized senders, as produced by `SenderNormalizer`. */
    val senders: Set<String> = emptySet(),
    val packages: Set<String> = emptySet(),
)

@Serializable
public enum class FieldType { STRING, INTEGER, DECIMAL, DATETIME, BOOLEAN, ENUM }

@Serializable
public enum class ExtractionMethod { REGEX, KEYWORD_MAP }

@Serializable
public data class KeywordMapping(val keyword: String, val value: String)

/**
 * How to extract one named value from a matching message.
 *
 * - `REGEX`: the value is capture group [group] of [pattern], or the whole match if the pattern
 *   has no groups.
 * - `KEYWORD_MAP`: the value is the [KeywordMapping.value] of the first entry in [keywords] whose
 *   keyword occurs in the text.
 *
 * Type conversion:
 * - `INTEGER` and `DECIMAL` strip `,` and spaces before parsing, so `.` is always the decimal
 *   separator.
 * - `ENUM` accepts only the `value`s listed in [keywords].
 * - `BOOLEAN` accepts true/false, yes/no, y/n and 1/0.
 * - `DATETIME` parses with [dateFormat] (a `java.time` pattern). Missing parts default to the
 *   event's year and midnight, in the input's time zone.
 */
@Serializable
public data class FieldSpec(
    val name: String,
    val type: FieldType = FieldType.STRING,
    val method: ExtractionMethod = ExtractionMethod.REGEX,
    val target: MatchTarget = MatchTarget.TEXT,
    val pattern: String = "",
    val group: Int = 1,
    val keywords: List<KeywordMapping> = emptyList(),
    val dateFormat: String? = null,
    val caseSensitive: Boolean = false,
    val normalizeWhitespace: Boolean = true,
    /** If `true`, the rule does not match when this field cannot be extracted. */
    val required: Boolean = false,
)

/**
 * What is stored when a rule matches.
 *
 * - [EXTRACTED_ONLY] (default): event metadata and extracted fields.
 * - [MASKED]: as above, plus the body passed through [TextMasker].
 * - [ENCRYPTED]: reserved for storing the encrypted original. Not available yet:
 *   [RuleValidator] rejects it, and rules that already carry it behave like [EXTRACTED_ONLY].
 * - [DISABLED]: the rule still matches (useful for testing) but nothing is stored or delivered.
 */
@Serializable
public enum class StoragePolicy { EXTRACTED_ONLY, MASKED, ENCRYPTED, DISABLED }

/** The editable part of a rule. Serialized as one JSON document ([RuleJson]) and replaced as a whole on each new version. */
@Serializable
public data class RuleDefinition(
    val sources: SourceFilter = SourceFilter(),
    val condition: ConditionGroup = ConditionGroup(),
    val fields: List<FieldSpec> = emptyList(),
)

/** A user-defined rule. Validate with [RuleValidator] before saving or evaluating it. */
public data class Rule(
    val id: Long,
    val name: String,
    val enabled: Boolean = true,
    /** Incremented on every edit and recorded with each match, so stored events point to the exact rule version. */
    val version: Int = 1,
    val storagePolicy: StoragePolicy = StoragePolicy.EXTRACTED_ONLY,
    val definition: RuleDefinition = RuleDefinition(),
)
