package io.github.codebywoochan.signalkit.rules

import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MatchedSignalSinkTest {
    private val t = 1_700_000_000_000L
    private fun sms(body: String, path: CollectionPath = CollectionPath.SMS_REALTIME) = RawSignal(path, null, null, "15880000", null, body, t, t + 1)
    private fun push(body: String) = RawSignal(CollectionPath.PUSH_REALTIME, "com.example.pay", "Example Pay", null, "Example Pay", body, t, t + 1, 1, "k1")
    private fun rule(id: Long, name: String, word: String, fields: List<FieldSpec> = emptyList(), policy: StoragePolicy = StoragePolicy.EXTRACTED_ONLY, enabled: Boolean = true) =
        Rule(id, name, enabled, 3, policy, RuleDefinition(condition = ConditionGroup(children = listOf(MatchCondition(value = word))), fields = fields))
    private val amount = FieldSpec("amount", FieldType.INTEGER, pattern = "([0-9][0-9,]*) KRW")
    private val approval = rule(1, "approval", "APPROVED", listOf(amount))
    private val anyCard = rule(2, "card", "Card", listOf(FieldSpec("merchant", pattern = "at ([A-Za-z]+)")))

    private fun sinkOf(vararg rules: Rule) = mutableListOf<MatchedEvent>().let { got -> got to MatchedSignalSink(rules.toList()) { got += it } }

    @Test fun singleRuleMatchCarriesValuesMetadataAndNoBody() = runBlocking {
        val (got, sink) = sinkOf(approval)
        assertEquals(IngestOutcome.STORED, sink.accept(sms("Card APPROVED 12,300 KRW at Cafe")))
        val e = got.single()
        assertEquals(listOf(MatchedRule(1, "approval", 3, listOf(ExtractedField("amount", FieldType.INTEGER, "12300", 12300.0)), emptyList())), e.matches)
        assertEquals(CollectionPath.SMS_REALTIME, e.path); assertEquals(t, e.eventTime); assertEquals(t + 1, e.receivedAt)
        assertEquals("15880000", e.sender)
        assertFalse(e.toString().contains("Cafe")); assertFalse(e.toString().contains("15880000"))
    }

    @Test fun multipleRulesAreSeparated() = runBlocking {
        val (got, sink) = sinkOf(approval, anyCard)
        sink.accept(sms("Card APPROVED 4,500 KRW at Bakery"))
        val m = got.single().matches.associateBy { it.ruleId }
        assertEquals("4500", m.getValue(1).field("amount")!!.text)
        assertEquals("Bakery", m.getValue(2).field("merchant")!!.text)
        assertNull(m.getValue(1).field("merchant"))
    }

    @Test fun noMatchRequiredMissingDisabledRuleAndDisabledPolicyAreNotDelivered() = runBlocking {
        val required = rule(3, "required", "REFUND", listOf(amount.copy(required = true)))
        val off = rule(4, "off", "Parcel", enabled = false)
        val noStore = rule(5, "nostore", "Weekly", policy = StoragePolicy.DISABLED)
        val (got, sink) = sinkOf(approval, required, off, noStore)
        assertEquals(IngestOutcome.NO_RULE_MATCH, sink.accept(sms("Hello")))
        assertEquals(IngestOutcome.REQUIRED_FIELD_MISSING, sink.accept(sms("REFUND processed")))
        assertEquals(IngestOutcome.NO_RULE_MATCH, sink.accept(sms("Parcel shipped")))
        assertEquals(IngestOutcome.STORAGE_DISABLED_BY_RULE, sink.accept(sms("Weekly news")))
        assertTrue(got.isEmpty())
    }

    @Test fun sameSourceViaRealtimeAndHistoryHasSameDedupKeyAndResult() {
        val sink = MatchedSignalSink(listOf(approval)) {}
        val live = sink.evaluate(sms("Card APPROVED 1,000 KRW"))!!
        val hist = sink.evaluate(sms("Card APPROVED 1,000 KRW", CollectionPath.SMS_HISTORY))!!
        assertEquals(live.dedupKey, hist.dedupKey) // collection path is not part of the key
        assertEquals(live.matches, hist.matches)
        val other = sink.evaluate(sms("Card APPROVED 2,000 KRW"))!!
        assertFalse(live.dedupKey == other.dedupKey)
        assertTrue(sink.evaluate(push("Card APPROVED 1,000 KRW"))!!.dedupKey != live.dedupKey)
    }

    @Test fun handlerErrorPropagatesForCollectorToRecordFailure() = runBlocking {
        val sink = MatchedSignalSink(listOf(approval)) { error("host db down") }
        try { sink.accept(sms("Card APPROVED 1 KRW")); fail() } catch (e: IllegalStateException) { assertEquals("host db down", e.message) }
    }

    @Test fun invalidRulesRejectedUpFrontAndDynamicRulesApplyImmediately() = runBlocking {
        try { MatchedSignalSink(listOf(Rule(0, "empty"))) {}; fail() } catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("empty")) }
        var current = listOf(approval)
        val got = mutableListOf<MatchedEvent>()
        val sink = MatchedSignalSink({ current }) { got += it }
        sink.accept(sms("Card at Shop")); current = listOf(anyCard); sink.accept(sms("Card at Shop"))
        assertEquals(listOf("card"), got.flatMap { e -> e.matches.map { it.ruleName } })
    }
}
