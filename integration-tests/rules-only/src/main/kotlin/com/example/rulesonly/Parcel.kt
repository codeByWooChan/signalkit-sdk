package com.example.rulesonly

import io.github.codebywoochan.signalkit.core.SourceType
import io.github.codebywoochan.signalkit.rules.ConditionGroup
import io.github.codebywoochan.signalkit.rules.FieldSpec
import io.github.codebywoochan.signalkit.rules.MatchCondition
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleDefinition
import io.github.codebywoochan.signalkit.rules.RuleEngine
import io.github.codebywoochan.signalkit.rules.RuleInput
import io.github.codebywoochan.signalkit.rules.RuleJson

val parcelRule = Rule(0, "parcel", definition = RuleDefinition(
    condition = ConditionGroup(children = listOf(MatchCondition(value = "DELIVERED"))),
    fields = listOf(FieldSpec("tracking", pattern = "TRACK([0-9]{6})")),
))

fun trackingOf(text: String): String? =
    RuleEngine().evaluateRule(RuleInput(SourceType.PUSH, null, "com.example.parcel", null, text, 0), parcelRule)
        .fields.firstOrNull()?.text

fun roundTrip(): Rule = parcelRule.copy(definition = RuleJson.decode(RuleJson.encode(parcelRule.definition)))
