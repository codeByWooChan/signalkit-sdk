@file:OptIn(io.github.codebywoochan.signalkit.core.SignalKitTestingApi::class)

package io.github.codebywoochan.signalkit.testing

import android.content.Context
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.KeyHasher
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SourcePolicy
import io.github.codebywoochan.signalkit.core.SourceType
import io.github.codebywoochan.signalkit.rules.ConditionGroup
import io.github.codebywoochan.signalkit.rules.FieldSpec
import io.github.codebywoochan.signalkit.rules.FieldType
import io.github.codebywoochan.signalkit.rules.GroupOperator
import io.github.codebywoochan.signalkit.rules.MatchCondition
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleDefinition
import io.github.codebywoochan.signalkit.storage.EventFilter
import io.github.codebywoochan.signalkit.storage.SignalStore
import io.github.codebywoochan.signalkit.storage.StoreConfig
import io.github.codebywoochan.signalkit.storage.SyntheticRow
import io.github.codebywoochan.signalkit.storage.eventCountForTesting
import io.github.codebywoochan.signalkit.storage.insertSyntheticRows

/** Policy that allows every source. For tests and benchmarks only. */
public object AllowAllPolicy : SourcePolicy {
    override fun isCollectionEnabled(): Boolean = true
    override fun isPackageAllowed(packageName: String): Boolean = true
    override fun isSenderAllowed(normalizedSender: String): Boolean = true
}

/**
 * Benchmarks the storage pipeline with synthetic Korean-format messages.
 *
 * [config] must use a database and settings name different from the defaults so a benchmark can
 * never touch real user data; the constructor throws [IllegalArgumentException] otherwise.
 * All messages and numbers are fake, and results contain only measurements.
 */
public class SyntheticBench(context: Context, hasher: KeyHasher, config: StoreConfig) {
    init {
        require(config.databaseName != StoreConfig.DEFAULT_DATABASE_NAME || config.inMemory) { "Use a database name different from the user database" }
        require(config.settingsName != StoreConfig.DEFAULT_SETTINGS_NAME) { "Use a settings name different from the user settings" }
    }

    public val store: SignalStore = SignalStore.create(context, AllowAllPolicy, config, hasher)
    private val baseTime = System.currentTimeMillis() - 20L * 86_400_000
    private var firstRuleId = 0L
    private var bulkBatches = 0

    public data class Latency(val count: Int, val meanMs: Double, val p50: Double, val p95: Double, val p99: Double, val perSecond: Double)

    private fun latency(nanos: LongArray, totalNanos: Long): Latency {
        val s = nanos.sorted()
        fun p(q: Double) = s[((s.size - 1) * q).toInt()] / 1e6
        return Latency(s.size, s.average() / 1e6, p(0.5), p(0.95), p(0.99), s.size / (totalNanos / 1e9))
    }

    public suspend fun seedRules(n: Int) {
        val words = listOf("승인", "입금", "출금", "결제", "배송", "체결", "구독", "이체", "취소", "환불")
        repeat(n) { i ->
            val r = store.rules.save(Rule(0, "규칙$i", definition = RuleDefinition(
                condition = ConditionGroup(GroupOperator.AND, listOf(
                    ConditionGroup(GroupOperator.OR, listOf(MatchCondition(value = words[i % words.size]), MatchCondition(value = "가상키워드$i"))),
                    MatchCondition(value = "광고", negate = true),
                )),
                fields = listOf(FieldSpec("금액", FieldType.INTEGER, pattern = "([0-9][0-9,]*)원"), FieldSpec("상점", pattern = "(가상상점[0-9]+)")),
            )))
            if (i == 0) firstRuleId = r.id
        }
    }

    /** Deterministic message for [i], so re-ingesting the same index yields the same source. */
    public fun message(i: Int): RawSignal {
        val amount = ((i * 7919) % 499 + 1) * 100
        val kind = listOf("승인", "입금", "출금", "결제", "배송")[i % 5]
        val body = "[가상카드] $kind ${"%,d".format(java.util.Locale.ROOT, amount)}원 가상상점${i % 300} 누적 ${"%,d".format(java.util.Locale.ROOT, amount * 3)}원"
        val t = baseTime + i * 1000L
        return if (i % 2 == 0) RawSignal(CollectionPath.SMS_REALTIME, null, null, "1588${"%04d".format(i % 50)}", null, body, t, t)
        else RawSignal(CollectionPath.PUSH_REALTIME, "com.example.pay${i % 7}", "가상페이", null, "가상페이", body, t, t, i, "k$i")
    }

    /** Times the full pipeline (policy, sensitive check, rules, dedup, insert) for [n] messages. */
    public suspend fun ingest(n: Int): Pair<Latency, Map<IngestOutcome, Int>> {
        val nanos = LongArray(n)
        val outcomes = HashMap<IngestOutcome, Int>()
        val start = System.nanoTime()
        for (i in 0 until n) {
            val t0 = System.nanoTime()
            val o = store.accept(message(i))
            nanos[i] = System.nanoTime() - t0
            outcomes.merge(o, 1, Int::plus)
        }
        return latency(nanos, System.nanoTime() - start) to outcomes
    }

    /** Re-ingests [sample] of the first [n] messages; every outcome should be DUPLICATE. */
    public suspend fun reingest(n: Int, sample: Int): Map<IngestOutcome, Int> {
        val out = HashMap<IngestOutcome, Int>()
        for (i in 0 until sample) out.merge(store.accept(message(i * (n / sample.coerceAtLeast(1)))), 1, Int::plus)
        return out
    }

    /** Inserts [n] rows directly, bypassing the pipeline, to build a large table for search timing. */
    public suspend fun bulkInsert(n: Int) {
        val offset = eventCount()
        val rows = (0 until n).map { j ->
            val k = offset + j
            SyntheticRow(k % 2 == 0, "1588${"%04d".format(k % 50)}", baseTime + k * 500L, "금액", (k % 1000) * 100L)
        }
        store.insertSyntheticRows(rows, firstRuleId, "bulk${bulkBatches++}")
    }

    /** Mean time in ms over five runs for a set of typical search queries, keyed by label. */
    public suspend fun queries(): Map<String, Double> {
        val q = linkedMapOf(
            "first page" to EventFilter(),
            "keyword" to EventFilter(keyword = "가상상점1"),
            "amount range" to EventFilter(fieldName = "금액", minNumber = 10_000.0, maxNumber = 20_000.0),
            "by rule" to EventFilter(ruleId = firstRuleId),
            "period + source" to EventFilter(from = baseTime + 86_400_000, toExclusive = baseTime + 5 * 86_400_000, sourceType = SourceType.SMS),
            "period + source + amount + keyword" to EventFilter(from = baseTime, sourceType = SourceType.SMS, minNumber = 1000.0, keyword = "158800"),
        )
        return q.mapValues { (_, f) ->
            store.listEvents(f, SignalStore.PAGE_SIZE)
            val t0 = System.nanoTime()
            repeat(5) { store.listEvents(f, SignalStore.PAGE_SIZE) }
            (System.nanoTime() - t0) / 5 / 1e6
        }
    }

    public suspend fun eventCount(): Int = store.eventCountForTesting()

    public fun usedMemoryMb(): Double { val r = Runtime.getRuntime(); return (r.totalMemory() - r.freeMemory()) / 1024.0 / 1024.0 }

    public companion object {
        public fun format(l: Latency): String =
            "n=%d mean=%.2fms p50=%.2f p95=%.2f p99=%.2f %.0f/s".format(java.util.Locale.ROOT, l.count, l.meanMs, l.p50, l.p95, l.p99, l.perSecond)
    }
}
