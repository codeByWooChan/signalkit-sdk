package io.github.codebywoochan.signalkit.rules

import io.github.codebywoochan.signalkit.core.SourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.ZoneId

// All messages below are synthetic.
class RuleEngineTest {
    private val engine = RuleEngine()
    private val seoul = ZoneId.of("Asia/Seoul")
    private val t2026 = 1_798_000_000_000L // 2026-12-23

    private fun sms(body: String, sender: String = "15880000") =
        RuleInput(SourceType.SMS, sender, null, null, body, t2026, seoul)

    private fun push(title: String, body: String, pkg: String = "com.example.pay") =
        RuleInput(SourceType.PUSH, null, pkg, title, body, t2026, seoul)

    private fun contains(v: String, target: MatchTarget = MatchTarget.TEXT, negate: Boolean = false) =
        MatchCondition(target, MatchOperator.CONTAINS, v, negate = negate)

    private fun rule(id: Long, cond: ConditionGroup, fields: List<FieldSpec> = emptyList(),
                     sources: SourceFilter = SourceFilter(), policy: StoragePolicy = StoragePolicy.EXTRACTED_ONLY, enabled: Boolean = true) =
        Rule(id, "r$id", enabled, 1, policy, RuleDefinition(sources, cond, fields))

    private val cardRule = rule(
        1,
        ConditionGroup(GroupOperator.AND, listOf(
            ConditionGroup(GroupOperator.OR, listOf(contains("승인"), contains("취소"))),
            contains("광고", negate = true),
        )),
        listOf(
            FieldSpec("구분", FieldType.ENUM, ExtractionMethod.KEYWORD_MAP, keywords = listOf(KeywordMapping("취소", "CANCEL"), KeywordMapping("승인", "APPROVAL"))),
            FieldSpec("금액", FieldType.INTEGER, pattern = "([0-9][0-9,]*)\\s*원", required = true),
            FieldSpec("일시", FieldType.DATETIME, pattern = "(\\d{2}/\\d{2} \\d{2}:\\d{2})", dateFormat = "MM/dd HH:mm"),
            FieldSpec("누적", FieldType.INTEGER, pattern = "누적\\s*([0-9,]+)"),
        ),
    )

    @Test fun andOrNotNested() {
        assertTrue(engine.evaluateRule(sms("[가상카드] 승인 10,000원 12/31 10:00 가상상점"), cardRule).matched)
        assertTrue(engine.evaluateRule(sms("[가상카드] 취소 10,000원"), cardRule).matched)
        assertFalse(engine.evaluateRule(sms("(광고) 승인 이벤트 1,000원"), cardRule).matched)
        assertFalse(engine.evaluateRule(sms("배송 완료"), cardRule).matched)
    }

    @Test fun extractsTypedFields() {
        val ev = engine.evaluateRule(sms("[가상카드] 승인 1,234,500원 12/31 10:05 가상상점 누적 2,000,000원"), cardRule)
        val f = ev.fields.associateBy { it.name }
        assertEquals("APPROVAL", f["구분"]!!.text)
        assertEquals("1234500", f["금액"]!!.text)
        assertEquals(1234500.0, f["금액"]!!.number!!, 0.0)
        assertEquals("2026-12-31T10:05", f["일시"]!!.text)
        assertEquals("2000000", f["누적"]!!.text)
    }

    @Test fun requiredFieldMissingMeansNoMatch() {
        val ev = engine.evaluateRule(sms("[가상카드] 승인 안내"), cardRule)
        assertFalse(ev.matched)
        assertEquals("금액", ev.fieldErrors.single().name)
    }

    @Test fun multipleRulesCanMatchOneEvent() {
        val any = rule(2, ConditionGroup(GroupOperator.AND, listOf(contains("가상상점"))))
        val r = engine.evaluate(sms("승인 1,000원 가상상점"), listOf(cardRule, any))
        assertEquals(listOf(1L, 2L), r.matches.map { it.rule.id })
    }

    @Test fun disabledRulesSkippedUnlessRequested() {
        val off = cardRule.copy(enabled = false)
        assertTrue(engine.evaluate(sms("승인 1,000원"), listOf(off)).evaluations.isEmpty())
        assertTrue(engine.evaluate(sms("승인 1,000원"), listOf(off), includeDisabled = true).matches.isNotEmpty())
    }

    @Test fun exactCaseAndWhitespace() {
        val exact = MatchCondition(MatchTarget.BODY, MatchOperator.EXACT, "Payment  DONE")
        assertTrue(engine.evaluateRule(push("t", "payment\n done "), rule(3, ConditionGroup(children = listOf(exact)))).matched)
        val cs = exact.copy(caseSensitive = true)
        assertFalse(engine.evaluateRule(push("t", "payment done"), rule(3, ConditionGroup(children = listOf(cs)))).matched)
        val noWs = exact.copy(normalizeWhitespace = false)
        assertFalse(engine.evaluateRule(push("t", "payment done"), rule(3, ConditionGroup(children = listOf(noWs)))).matched)
    }

    @Test fun regexCondition() {
        val c = MatchCondition(MatchTarget.TEXT, MatchOperator.REGEX, "결제\\s+\\d+")
        assertTrue(engine.evaluateRule(push("가상페이", "결제 \n 500"), rule(4, ConditionGroup(children = listOf(c)))).matched)
    }

    @Test fun sourceFilterNarrowsBySourceTypePackageAndSender() {
        val onlyPush = rule(5, ConditionGroup(), sources = SourceFilter(setOf(SourceType.PUSH), packages = setOf("com.example.pay")))
        assertTrue(engine.evaluateRule(push("t", "b"), onlyPush).matched)
        assertFalse(engine.evaluateRule(push("t", "b", pkg = "com.example.other"), onlyPush).matched)
        assertFalse(engine.evaluateRule(sms("b"), onlyPush).sourceMatched)
        val onlySender = rule(6, ConditionGroup(), sources = SourceFilter(senders = setOf("15880000")))
        assertTrue(engine.evaluateRule(sms("b"), onlySender).matched)
        assertFalse(engine.evaluateRule(sms("b", sender = "0100000000"), onlySender).matched)
    }

    @Test fun emptyAndIsTrueEmptyOrIsFalse() {
        // Empty groups inside a rule that has at least one real condition.
        val x = MatchCondition(value = "x")
        assertTrue(engine.evaluateRule(sms("x"), rule(7, ConditionGroup(GroupOperator.AND, listOf(x, ConditionGroup(GroupOperator.AND))))).matched)
        assertFalse(engine.evaluateRule(sms("x"), rule(7, ConditionGroup(GroupOperator.AND, listOf(x, ConditionGroup(GroupOperator.OR))))).matched)
    }

    @Test fun traceShowsFailedLeaves() {
        val ev = engine.evaluateRule(sms("(광고) 승인 1,000원"), cardRule)
        val notAd = ev.trace!!.children[1]
        assertFalse(notAd.result)
        assertTrue(ev.trace.children[0].result)
    }

    @Test fun catastrophicRegexIsBoundedInTime() {
        // Newer JDKs optimize some backtracking patterns, so only assert that evaluation finishes quickly,
        // not whether it timed out or simply failed to match.
        val evil = MatchCondition(MatchTarget.BODY, MatchOperator.REGEX, "^(\\w+\\s?)*$")
        val start = System.nanoTime()
        val ev = engine.evaluateRule(sms("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa!"), rule(8, ConditionGroup(children = listOf(evil))))
        val ms = (System.nanoTime() - start) / 1_000_000
        assertFalse(ev.matched)
        assertTrue("took ${ms}ms", ms < 2000)
    }

    @Test fun deadlineAbortsLongRunningMatch() {
        val safe = SafeRegex(timeoutMillis = 0)
        try {
            safe.find(safe.compile("(x+x+)+y", true), "x".repeat(5000))
            fail("Expected RegexTimeoutException")
        } catch (e: RegexTimeoutException) {
            assertNotNull(e.message)
        }
    }

    @Test fun storagePolicyDecision() {
        val anyX = ConditionGroup(children = listOf(MatchCondition(value = "x")))
        val masked = rule(9, anyX, policy = StoragePolicy.MASKED)
        val disabled = rule(10, anyX, policy = StoragePolicy.DISABLED)
        assertFalse(engine.evaluate(sms("x"), listOf(disabled)).shouldStore)
        val both = engine.evaluate(sms("x"), listOf(disabled, masked))
        assertTrue(both.shouldStore)
        assertEquals(BodyStorage.MASKED, both.bodyStorage)
        assertEquals(BodyStorage.NONE, engine.evaluate(sms("x"), listOf(cardRule.copy(definition = RuleDefinition()))).bodyStorage)
    }

    @Test fun decimalBooleanEnumConversions() {
        val r = rule(11, ConditionGroup(children = listOf(MatchCondition(value = "상태"))), listOf(
            FieldSpec("환율", FieldType.DECIMAL, pattern = "환율 ([0-9.,]+)"),
            FieldSpec("해외", FieldType.BOOLEAN, ExtractionMethod.KEYWORD_MAP, keywords = listOf(KeywordMapping("해외", "true"))),
            FieldSpec("상태", FieldType.ENUM, pattern = "상태:(\\S+)", keywords = listOf(KeywordMapping("배송중", "배송중"), KeywordMapping("완료", "완료"))),
        ))
        val f = engine.evaluateRule(sms("해외 결제 환율 1,350.50 상태:배송중"), r).fields.associateBy { it.name }
        assertEquals("1350.5", f["환율"]!!.text)
        assertEquals("true", f["해외"]!!.text)
        assertEquals("배송중", f["상태"]!!.text)
        val bad = engine.evaluateRule(sms("상태:분실"), r)
        assertNull(bad.fields.find { it.name == "상태" })
        assertEquals("상태", bad.fieldErrors.single().name)
    }
}

class FieldGuardTest {
    private val engine = RuleEngine()
    private fun input(body: String) = RuleInput(SourceType.SMS, "15880000", null, null, body, 0)

    @Test fun regexCopyingWholeBodyIsRejected() {
        val r = Rule(1, "x", definition = RuleDefinition(condition = ConditionGroup(children = listOf(MatchCondition(value = "승인"))), fields = listOf(FieldSpec("전체", pattern = "(.*)"))))
        val ev = engine.evaluateRule(input("[가상카드] 승인 10,000원 12/31 10:00 가상상점 누적 50,000원"), r)
        assertTrue(ev.matched)
        assertTrue(ev.fields.isEmpty())
        assertEquals("전체", ev.fieldErrors.single().name)
    }

    @Test fun normalShortFieldAllowed() {
        val r = Rule(1, "x", definition = RuleDefinition(condition = ConditionGroup(children = listOf(MatchCondition(value = "승인"))), fields = listOf(FieldSpec("상점", pattern = "\\d{2}:\\d{2} (\\S+)"))))
        val ev = engine.evaluateRule(input("[가상카드] 승인 10,000원 12/31 10:00 가상상점 누적 50,000원"), r)
        assertEquals("가상상점", ev.fields.single().text)
    }
}

class RuleValidatorAndJsonTest {
    @Test fun rejectsBadRegexAndEncrypted() {
        val r = Rule(1, "x", storagePolicy = StoragePolicy.ENCRYPTED, definition = RuleDefinition(
            condition = ConditionGroup(children = listOf(MatchCondition(operator = MatchOperator.REGEX, value = "(unclosed"))),
            fields = listOf(FieldSpec("a b", pattern = "(x)", group = 3), FieldSpec("d", FieldType.DATETIME, pattern = "(x)")),
        ))
        val paths = RuleValidator.validate(r).map { it.path }
        assertTrue(paths.toString(), "storagePolicy" in paths)
        assertTrue(paths.toString(), "condition.0" in paths)
        assertTrue(paths.toString(), paths.count { it.startsWith("fields.0") } >= 2)
        assertTrue(paths.toString(), paths.any { it.startsWith("fields.1") })
    }

    @Test fun rejectsTooDeepTree() {
        var c = ConditionGroup()
        repeat(10) { c = ConditionGroup(children = listOf(c)) }
        assertTrue(RuleValidator.validate(Rule(1, "x", definition = RuleDefinition(condition = c))).any { it.message.contains("nested") })
    }

    @Test fun validRulePasses() {
        val r = Rule(1, "가상 카드", definition = RuleDefinition(
            condition = ConditionGroup(children = listOf(MatchCondition(value = "승인"))),
            fields = listOf(FieldSpec("금액", FieldType.INTEGER, pattern = "([0-9,]+)원")),
        ))
        assertEquals(emptyList<ValidationIssue>(), RuleValidator.validate(r))
    }

    @Test fun jsonRoundTripWithNestedConditions() {
        val d = RuleDefinition(
            SourceFilter(setOf(SourceType.PUSH), packages = setOf("com.example.pay")),
            ConditionGroup(GroupOperator.OR, listOf(
                MatchCondition(value = "결제"),
                ConditionGroup(GroupOperator.AND, listOf(MatchCondition(MatchTarget.TITLE, MatchOperator.REGEX, "^가상")), negate = true),
            )),
            listOf(FieldSpec("금액", FieldType.INTEGER, pattern = "([0-9,]+)원")),
        )
        val text = RuleJson.encode(d)
        assertEquals(d, RuleJson.decode(text))
        assertTrue(text.contains("\"kind\":\"group\""))
        // Unknown keys are ignored so newer rule JSON still decodes.
        assertEquals(RuleDefinition(), RuleJson.decode("{\"future\":1}"))
    }

    @Test fun masker() {
        assertEquals("카드 ****-**** 승인 35,000원 잔액 *****원", TextMasker.mask("카드 1234-5678 승인 35,000원 잔액 12000원"))
        assertEquals("문의 ***-****-**** 계좌 ***-***-****** 메일 ***@***",
            TextMasker.mask("문의 010-0000-0000 계좌 110-000-000000 메일 test@example.com"))
        assertEquals("카드 ****-****-****-****", TextMasker.mask("카드 1111-2222-3333-4444"))
        assertEquals("금액 1,234,567원", TextMasker.mask("금액 1,234,567원"))
    }
}

/** A rule saved without any condition must not match every message. */
class EmptyConditionRuleTest {
    private val engine = RuleEngine()
    private fun input(body: String, sender: String? = "15880000", pkg: String? = null) =
        RuleInput(if (pkg == null) SourceType.SMS else SourceType.PUSH, sender, pkg, null, body, 0)

    @Test fun emptyConditionWithoutTargetIsRejectedAndNeverMatches() {
        val r = Rule(0, "은행 입금") // e.g. saved from a simple editor before any keyword was entered
        assertTrue(RuleValidator.validate(r).any { it.path == "condition" })
        assertFalse(engine.evaluateRule(input("가상 안내 문구"), r).matched)
        val nested = Rule(0, "n", definition = RuleDefinition(condition = ConditionGroup(children = listOf(ConditionGroup()))))
        assertFalse(engine.evaluateRule(input("x"), nested).matched)
    }

    @Test fun emptyConditionLimitedToSenderOrAppIsAllowed() {
        val bySender = Rule(0, "이 번호 전부", definition = RuleDefinition(sources = SourceFilter(senders = setOf("15880000"))))
        val byApp = Rule(0, "이 앱 전부", definition = RuleDefinition(sources = SourceFilter(packages = setOf("com.example.pay"))))
        assertTrue(RuleValidator.validate(bySender).isEmpty())
        assertTrue(engine.evaluateRule(input("아무 문구"), bySender).matched)
        assertFalse(engine.evaluateRule(input("아무 문구", sender = "0100000000"), bySender).matched)
        assertTrue(engine.evaluateRule(input("아무 문구", sender = null, pkg = "com.example.pay"), byApp).matched)
    }
}
