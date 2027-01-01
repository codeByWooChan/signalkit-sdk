package com.example.signalkit.integration

import android.content.ComponentName
import android.content.Context
import io.github.codebywoochan.signalkit.SignalKit
import io.github.codebywoochan.signalkit.collector.CapabilityStatus
import io.github.codebywoochan.signalkit.collector.Feature
import io.github.codebywoochan.signalkit.collector.SignalNotificationListener
import io.github.codebywoochan.signalkit.collector.SmsHistoryReader
import io.github.codebywoochan.signalkit.collector.SmsReceiver
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SourceType
import io.github.codebywoochan.signalkit.rules.ConditionGroup
import io.github.codebywoochan.signalkit.rules.FieldSpec
import io.github.codebywoochan.signalkit.rules.FieldType
import io.github.codebywoochan.signalkit.rules.GroupOperator
import io.github.codebywoochan.signalkit.rules.MatchCondition
import io.github.codebywoochan.signalkit.rules.MatchOperator
import io.github.codebywoochan.signalkit.rules.MatchTarget
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleDefinition
import io.github.codebywoochan.signalkit.rules.RuleEngine
import io.github.codebywoochan.signalkit.rules.RuleInput
import io.github.codebywoochan.signalkit.storage.EventFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/** End-to-end scenarios that use only the public API and synthetic data. */
object Scenarios {
    data class Result(val no: Int, val name: String, val pass: Boolean, val detail: String)

    val cardRule = Rule(0, "card-approval", definition = RuleDefinition(
        condition = ConditionGroup(GroupOperator.AND, listOf(MatchCondition(value = "APPROVED"), MatchCondition(value = "AD", negate = true))),
        fields = listOf(
            FieldSpec("amount", FieldType.INTEGER, pattern = "([0-9][0-9,]*)\\s*KRW"),
            FieldSpec("merchant", pattern = "at ([A-Za-z]+)"),
        ),
    ))
    private val sender = "15880000"
    private val pkg = "com.example.pay"
    private var seq = 0L
    private fun sms(body: String) = (System.currentTimeMillis() - 60_000 + (seq++) * 1000).let {
        RawSignal(CollectionPath.SMS_REALTIME, null, null, sender, null, body, it, it)
    }
    private fun push(body: String) = (System.currentTimeMillis() - 60_000 + (seq++) * 1000).let {
        RawSignal(CollectionPath.PUSH_REALTIME, pkg, "Example Pay", null, "Example Pay", body, it, it, 1, "key-$it")
    }

    suspend fun runAll(context: Context, scope: CoroutineScope): List<Result> {
        val kit = SignalKit.get()
        val out = mutableListOf<Result>()
        suspend fun check(no: Int, name: String, block: suspend () -> String) {
            out += try { Result(no, name, true, block()) } catch (e: Throwable) { Result(no, name, false, e.javaClass.simpleName + ": " + e.message) }
        }
        val settings = kit.settings!!
        settings.setSenderAllowed(sender, true); settings.setPackageAllowed(pkg, true); settings.setCollectionEnabled(true)
        settings.setSourceEnabled(SourceType.SMS, true); settings.setSourceEnabled(SourceType.PUSH, true)

        check(1, "Rule engine alone") {
            val ev = RuleEngine().evaluateRule(RuleInput(SourceType.SMS, sender, null, null, "Card APPROVED 12,300 KRW at Cafe", 0), cardRule)
            require(ev.matched && ev.fields.first { it.name == "amount" }.number == 12300.0); "amount=12300"
        }
        check(2, "SMS collection setup") {
            context.packageManager.getReceiverInfo(ComponentName(context, SmsReceiver::class.java), 0)
            val c = kit.capabilities().first { it.feature == Feature.SMS_REALTIME }
            "receiver declared, status=${c.status}"
        }
        check(3, "Push collection setup") {
            context.packageManager.getServiceInfo(ComponentName(context, SignalNotificationListener::class.java), 0)
            "listener declared, status=${kit.capabilities().first { it.feature == Feature.PUSH_REALTIME }.status}"
        }
        check(4, "SMS history read") {
            val to = System.currentTimeMillis()
            val n = try {
                var c = 0; SmsHistoryReader(context).read(to - 86_400_000L, to, includeMms = false, senderFilter = { it == sender }) { c += it.size }; "read $c messages"
            } catch (e: SecurityException) { "no READ_SMS, SecurityException handled" }
            n
        }
        check(5, "Keyword rule registration") {
            val r = kit.store!!.rules.save(Rule(0, "keyword-delivery", definition = RuleDefinition(
                condition = ConditionGroup(GroupOperator.OR, listOf(MatchCondition(value = "DELIVERED"), MatchCondition(MatchTarget.TEXT, MatchOperator.REGEX, "TRACK[0-9]{6}"))),
                fields = listOf(FieldSpec("tracking", pattern = "TRACK([0-9]{6})")))))
            "rule id=${r.id} v${r.version}"
        }
        // Default rules are registered asynchronously during initialization.
        withTimeout(5_000) { while (kit.store!!.rules.allRules().none { it.name == "card-approval" }) delay(20) }
        check(6, "Field extraction") {
            val o = kit.submit(sms("Card APPROVED 4,500 KRW at Bakery"))
            require(IngestOutcome.STORED in o) { "outcomes=$o" }
            val e = kit.reader!!.listEvents(EventFilter(), 1).first()
            "fields=${e.fields.joinToString { it.name + "=" + it.value }}"
        }
        check(7, "Custom sink") { require(MemorySink.received.isNotEmpty()); "MemorySink received ${MemorySink.received.size}" }
        check(8, "SDK Room storage") { val n = kit.reader!!.listEvents(EventFilter(), 100).size; require(n >= 1); "stored $n" }
        check(9, "Stored event search") {
            val hits = kit.reader!!.listEvents(EventFilter(keyword = "Bakery"), 10)
            val range = kit.reader!!.listEvents(EventFilter(fieldName = "amount", minNumber = 4000.0, maxNumber = 5000.0), 10)
            require(hits.size == 1 && range.size == 1); "keyword: 1, amount range: 1"
        }
        check(10, "Live event observation") {
            val got = scope.async(Dispatchers.Default) { withTimeout(5_000) { kit.signals.first { it.signal.body.contains("Market") } } }
            yield(); delay(100)
            kit.submit(push("Card APPROVED 7,000 KRW at Market"))
            "observed outcomes=${got.await().outcomes}"
        }
        check(11, "Missing permissions") {
            val missing = kit.missingPermissions(Feature.SMS_REALTIME, Feature.SMS_HISTORY, Feature.PUSH_REALTIME)
            val unsupported = kit.capabilities().filter { it.status == CapabilityStatus.UNSUPPORTED }.map { it.feature }
            "initialized, missing permissions=${missing.size}, unsupported=${unsupported}"
        }
        check(12, "Partial source enablement") {
            settings.setSourceEnabled(SourceType.PUSH, false)
            val p = kit.submit(push("Card APPROVED 1,000 KRW at Kiosk"))
            val s = kit.submit(sms("Card APPROVED 2,000 KRW at Kiosk"))
            settings.setSourceEnabled(SourceType.PUSH, true)
            require(p.first() == IngestOutcome.COLLECTION_DISABLED && s.first() == IngestOutcome.STORED) { "push=$p sms=$s" }
            "push disabled: not stored, SMS: stored"
        }
        check(13, "Repeated initialization") {
            val again = SignalKit.initialize(context) { useStorage() }
            require(again === kit && SignalKit.isInitialized); "same instance returned"
        }
        check(14, "Full pipeline with synthetic events") {
            val dup = sms("Card APPROVED 9,900 KRW at Store")
            val r1 = kit.submit(dup).first(); val r2 = kit.submit(dup).first()
            val otp = kit.submit(sms("Your verification code is 000000")).first()
            val ad = kit.submit(sms("AD Card APPROVED 1 KRW")).first()
            val delivered = kit.submit(push("Parcel DELIVERED TRACK123456")).first()
            require(r1 == IngestOutcome.STORED && r2 == IngestOutcome.DUPLICATE && otp == IngestOutcome.FILTERED_SENSITIVE &&
                ad == IngestOutcome.NO_RULE_MATCH && delivered == IngestOutcome.STORED) { "$r1 $r2 $otp $ad $delivered" }
            "stored, duplicate, sensitive filtered, no rule match, stored by another rule"
        }
        check(15, "Sensitive messages not forwarded") {
            val before = MemorySink.received.size
            val observed = scope.async(Dispatchers.Default) { withTimeout(5_000) { kit.signals.first() } }
            yield(); delay(100)
            val otp = kit.submit(sms("Your verification code is 000000")).single()
            val ok = kit.submit(sms("Card APPROVED 1,500 KRW at Kiosk"))
            require(otp == IngestOutcome.FILTERED_SENSITIVE && MemorySink.received.size == before + 1) { "otp=$otp sink=${MemorySink.received.size - before}" }
            require(!observed.await().signal.body.contains("verification")) { "observer got OTP" }
            "OTP not delivered to sink or observers, regular message delivered ($ok)"
        }
        check(16, "Ready state") {
            val st = kit.awaitReady()
            require(st == io.github.codebywoochan.signalkit.SignalKitState.READY) { "state=$st failure=${kit.initFailure}" }
            "awaitReady=$st"
        }
        check(17, "Matched events only (same rules for live and history)") {
            val got = java.util.Collections.synchronizedList(mutableListOf<io.github.codebywoochan.signalkit.rules.MatchedEvent>())
            val sink = io.github.codebywoochan.signalkit.rules.MatchedSignalSink(listOf(cardRule.copy(id = 77)), io.github.codebywoochan.signalkit.core.Sha256Hasher) { got += it }
            val reg = kit.addSink(sink)
            kit.submit(sms("Card APPROVED 8,800 KRW at Deli"))
            kit.submit(sms("Weekly notice"))
            reg.close()
            val hist = RawSignal(CollectionPath.SMS_HISTORY, null, null, sender, null, "Card APPROVED 8,800 KRW at Deli", got.single().eventTime, System.currentTimeMillis())
            sink.accept(hist) // Reuse the same sink for history results.
            val m = got.first().matches.single()
            require(got.size == 2 && got[0].dedupKey == got[1].dedupKey && m.ruleId == 77L && m.field("amount")!!.text == "8800") { "got=$got" }
            "rule #${m.ruleId} v${m.ruleVersion}, ${m.fields.size} fields, same dedupKey for live and history"
        }
        return out
    }
}
