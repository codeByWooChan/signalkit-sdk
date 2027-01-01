package io.github.codebywoochan.signalkit.samples

import io.github.codebywoochan.signalkit.SignalKit
import io.github.codebywoochan.signalkit.collector.SinkRegistration
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.storage.EventFilter
import io.github.codebywoochan.signalkit.storage.RuleVersion
import io.github.codebywoochan.signalkit.storage.SignalStore
import io.github.codebywoochan.signalkit.storage.StoredEvent
import io.github.codebywoochan.signalkit.storage.StoredEventDetail
import io.github.codebywoochan.signalkit.storage.StoredField

/**
 * Compile-time guard for the return types of public suspend functions. Never called.
 *
 * The JVM ABI dump records every suspend function as returning `Object`, so a changed return type
 * would pass the ABI check. Assigning each result to an explicitly typed value makes this module
 * fail to compile instead.
 */
@Suppress("unused", "UNUSED_VARIABLE")
internal suspend fun apiSurfaceCheck(kit: SignalKit, store: SignalStore, signal: RawSignal, rule: Rule) {
    val a: List<IngestOutcome> = kit.submit(signal)
    val b: SinkRegistration = kit.addSink { IngestOutcome.STORED }
    val c: IngestOutcome = store.accept(signal)
    val d: List<StoredEvent> = store.listEvents(EventFilter(), 10)
    val e: StoredEventDetail? = store.detail(1)
    val f: List<StoredField> = store.fieldsOf(1)
    val g: Int = store.deleteEvent(1)
    val h: Int = store.deleteInRange(0, 1)
    val i: Int = store.countInRange(0, 1)
    val j: Int = store.purgeExpired()
    val k: Boolean = store.updateProcessingStatus("id", io.github.codebywoochan.signalkit.core.ProcessingStatus.PROCESSED)
    val l: Rule = store.rules.save(rule)
    val m: Rule? = store.rules.get(1)
    val n: List<Rule> = store.rules.allRules()
    val o: RuleVersion? = store.rules.version(1, 1)
    val p: Rule? = store.rules.restore(1, 1)
    val q: Rule? = store.rules.duplicate(1)
    val r: Long? = store.importResumeFrom()
    val s: IngestOutcome = store.accept(signal, io.github.codebywoochan.signalkit.storage.RunOptions(explicitUserAction = true))
    val t: io.github.codebywoochan.signalkit.storage.PipelinePreview = store.preview(signal)
    val u: Rule? = store.rules.saveIfAbsent(rule)
    val v: io.github.codebywoochan.signalkit.SignalKitState = kit.awaitReady()
    val w: io.github.codebywoochan.signalkit.SignalKitState = kit.retryInitialization()
    val x: io.github.codebywoochan.signalkit.collector.HistoryReadResult = kit.readHistory(0, 1) { }
    val y: Unit = store.recordFilteredOutcome(IngestOutcome.FILTERED_SENSITIVE, io.github.codebywoochan.signalkit.core.CollectionPath.SMS_REALTIME)
}
