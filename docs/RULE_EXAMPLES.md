# Rule examples

All examples use synthetic text. A rule = **source filter** + **condition tree** + **fields**. Rules are data; they can be stored, versioned, exported as JSON (`RuleJson.encode(definition)`) and validated (`RuleValidator`).

## Card approval (amount + merchant, exclude ads)
```kotlin
Rule(0, "card-approval", definition = RuleDefinition(
    sources = SourceFilter(sourceTypes = setOf(SourceType.SMS), senders = setOf("15880000")),
    condition = ConditionGroup(GroupOperator.AND, listOf(
        MatchCondition(value = "APPROVED"),
        MatchCondition(value = "AD", negate = true),
    )),
    fields = listOf(
        FieldSpec("amount", FieldType.INTEGER, pattern = "([0-9][0-9,]*)\\s*KRW", required = true),
        FieldSpec("merchant", pattern = "at ([A-Za-z]+)"),
    ),
))
```
`"Card APPROVED 12,300 KRW at Cafe"` → `amount=12300`, `merchant=Cafe`. With `required = true`, a match without an amount yields `REQUIRED_FIELD_MISSING` instead of a half-empty event.

## Parcel tracking (push, OR, regex)
```kotlin
Rule(0, "parcel", definition = RuleDefinition(
    sources = SourceFilter(sourceTypes = setOf(SourceType.PUSH), packages = setOf("com.example.parcel")),
    condition = ConditionGroup(GroupOperator.OR, listOf(
        MatchCondition(value = "DELIVERED"),
        MatchCondition(MatchTarget.TEXT, MatchOperator.REGEX, "TRACK[0-9]{6}"),
    )),
    fields = listOf(FieldSpec("tracking", pattern = "TRACK([0-9]{6})")),
))
```

## Status mapped from keywords
```kotlin
FieldSpec("status", FieldType.ENUM, method = ExtractionMethod.KEYWORD_MAP,
    keywords = listOf(KeywordMapping("APPROVED", "approved"), KeywordMapping("CANCELED", "canceled")))
```

## Subscription renewal (title match)
```kotlin
MatchCondition(MatchTarget.TITLE, MatchOperator.CONTAINS, "Subscription")
```

## Storage policy per rule
`EXTRACTED_ONLY` (default: metadata + fields), `MASKED` (+ body with digits masked), `DISABLED` (match but don't store).
`ENCRYPTED` is rejected by `RuleValidator` until encryption and deletion are verified.

## Rule engine without Android
```kotlin
fun extractAmount(text: String): Long? = RuleEngine()
    .evaluateRule(RuleInput(SourceType.SMS, "15880000", null, null, text, System.currentTimeMillis()), cardApprovalRule())
    .fields.firstOrNull()?.number?.toLong()
```
Regex evaluation is time-limited (`SafeRegex`) so a pathological user pattern cannot hang collection.
