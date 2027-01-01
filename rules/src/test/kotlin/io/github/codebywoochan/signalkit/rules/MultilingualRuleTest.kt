package io.github.codebywoochan.signalkit.rules

import io.github.codebywoochan.signalkit.core.SenderNormalizer
import io.github.codebywoochan.signalkit.core.SourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** Rule evaluation with English, Korean and Japanese synthetic messages. */
class MultilingualRuleTest {
    private val engine = RuleEngine()
    private val utc = ZoneId.of("UTC")
    private fun input(body: String, type: SourceType = SourceType.SMS) =
        RuleInput(type, "15880000", if (type == SourceType.PUSH) "com.example.pay" else null, null, body, 1_700_000_000_000, utc)
    private fun rule(keyword: String, vararg fields: FieldSpec) = Rule(1, "r", definition = RuleDefinition(
        condition = ConditionGroup(children = listOf(MatchCondition(value = keyword))), fields = fields.toList()))

    @Test fun englishKeywordIsCaseInsensitiveByDefault() {
        val r = rule("approved", FieldSpec("amount", FieldType.DECIMAL, pattern = "([0-9][0-9,]*\\.[0-9]{2}) USD"))
        val ev = engine.evaluateRule(input("Card APPROVED 1,234.50 USD at Cafe"), r)
        assertTrue(ev.matched)
        assertEquals(1234.5, ev.fields.single().number!!, 0.0)
    }

    @Test fun nonAsciiCaseInsensitiveContains() {
        assertTrue(engine.evaluateRule(input("PAIEMENT ÉTÉ 10 EUR"), rule("été")).matched)
    }

    @Test fun nonAsciiCaseInsensitiveRegex() {
        val r = Rule(1, "r", definition = RuleDefinition(condition = ConditionGroup(children = listOf(
            MatchCondition(MatchTarget.TEXT, MatchOperator.REGEX, "paiement été")))))
        assertTrue(engine.evaluateRule(input("PAIEMENT ÉTÉ 10 EUR"), r).matched)
    }

    @Test fun japaneseMessageAndYenAmount() {
        val r = rule("承認", FieldSpec("amount", FieldType.INTEGER, pattern = "([0-9][0-9,]*)円"), FieldSpec("shop", pattern = "円 (\\S+)"))
        val ev = engine.evaluateRule(input("[サンプルカード] 承認 12,300円 サンプルカフェ"), r)
        assertTrue(ev.matched)
        assertEquals("12300", ev.fields.first { it.name == "amount" }.text)
        assertEquals("サンプルカフェ", ev.fields.first { it.name == "shop" }.text)
    }

    @Test fun fullWidthDigitsAreNotMatchedByAsciiDigitClasses_knownLimitation() {
        val r = rule("承認", FieldSpec("amount", FieldType.INTEGER, pattern = "([0-9][0-9,]*)円"))
        val ev = engine.evaluateRule(input("承認 １２，３００円"), r)
        assertTrue(ev.matched)
        assertTrue(ev.fields.isEmpty())
    }

    @Test fun europeanDecimalCommaIsNotUnderstood_knownLimitation() {
        val r = rule("paid", FieldSpec("amount", FieldType.DECIMAL, pattern = "([0-9][0-9.,]*) EUR"))
        val ev = engine.evaluateRule(input("paid 1.234,50 EUR"), r)
        // Commas are treated as grouping separators, so 1.234,50 is read as 1.23450.
        assertEquals(1.2345, ev.fields.single().number!!, 0.0)
    }

    @Test fun nonLatinFieldNamesAreValid() {
        listOf("amount", "금액", "金額", "montant_total").forEach { name ->
            assertTrue(name, RuleValidator.validate(rule("x", FieldSpec(name, pattern = "(x)"))).isEmpty())
        }
        assertFalse(RuleValidator.validate(rule("x", FieldSpec("has space", pattern = "(x)"))).isEmpty())
    }

    @Test fun numericDateFormatIsLocaleIndependent() {
        val r = rule("at", FieldSpec("time", FieldType.DATETIME, pattern = "at ([0-9/]+ [0-9:]+)", dateFormat = "MM/dd HH:mm"))
        val ev = engine.evaluateRule(input("paid at 12/31 10:05"), r)
        assertEquals("2023-12-31T10:05", ev.fields.single().text)
    }

    @Test fun keywordMapWorksForAnyScript() {
        val r = rule("カード", FieldSpec("kind", FieldType.ENUM, ExtractionMethod.KEYWORD_MAP,
            keywords = listOf(KeywordMapping("取消", "cancel"), KeywordMapping("承認", "approval"))))
        assertEquals("cancel", engine.evaluateRule(input("カード 取消 500円"), r).fields.single().text)
        assertNull(engine.evaluateRule(input("カード ご案内"), r).fields.firstOrNull())
    }
}

class RuleSenderFilterTest {
    @Test fun ruleLimitedToOneAlphanumericIdIgnoresOthersWithTheSameDigits() {
        val rule = Rule(1, "bank", definition = RuleDefinition(
            sources = SourceFilter(sourceTypes = setOf(SourceType.SMS), senders = setOf(SenderNormalizer.normalize("BANK123"))),
            condition = ConditionGroup(children = listOf(MatchCondition(value = "paid"))),
        ))
        fun matches(raw: String) = RuleEngine().evaluateRule(
            RuleInput(SourceType.SMS, SenderNormalizer.normalize(raw), null, null, "paid 10", 0L, ZoneId.of("UTC")), rule,
        ).matched
        assertTrue(matches("BANK123"))
        assertFalse(matches("SHOP123"))
        assertFalse(matches("123"))
    }
}
