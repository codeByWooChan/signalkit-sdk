package io.github.codebywoochan.signalkit.collector

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SensitiveContentDetector
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.core.SourcePolicy
import io.github.codebywoochan.signalkit.core.SourceType
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Lifecycle and diagnostic callbacks from [SignalCollector]. None of them carry message content.
 * Every method has an empty default. Callbacks can arrive on any thread; keep them short and don't throw.
 */
public interface CollectorEvents {
    public fun onListenerConnected(at: Long) {}
    public fun onListenerDisconnected(at: Long) {}
    public fun onRecoveryFinished(at: Long, scanned: Int, dispatched: Int) {}
    /**
     * A sink failed; the remaining sinks still run. [error] is the sink's exception, a CancellationException
     * if the sink cancelled itself, or [DeadlineExceededException] if SMS processing ran out of time.
     */
    public fun onDispatchFailed(at: Long, error: Throwable) {}
    /**
     * A signal was rejected by the common checks (collection off, source not allowed, sensitive content)
     * and reached no sink or observer. For diagnostic counts; neither content nor sender is included.
     */
    public fun onSignalFiltered(at: Long, path: CollectionPath, outcome: IngestOutcome) {}
    /** A sink took at least [SignalCollector.SLOW_SINK_WARN_MS]. Sinks run serially, so later signals were delayed as well. */
    public fun onSlowSink(at: Long, sinkClass: String, durationMs: Long) {}
}

/** Notification listener connection as observed in this process. [UNKNOWN] until the first connect or disconnect. */
public enum class ListenerConnection { UNKNOWN, CONNECTED, DISCONNECTED }

/** Whether [SignalCollector.initialize] has been called in this process. */
public enum class CollectorState {
    /** Not initialized yet. System callbacks are dropped without reading their content. */
    NOT_INITIALIZED,
    READY,
}

/**
 * A processed signal as seen by [SignalCollector.signals] observers, with each sink's outcome in registration order.
 * [signal] contains the message body (the host app's own data); don't log it.
 */
public class CollectedSignal(public val signal: RawSignal, public val outcomes: List<IngestOutcome>) {
    override fun toString(): String = "CollectedSignal($signal, outcomes=$outcomes)"
}

/** Passed to [CollectorEvents.onDispatchFailed] when SMS processing exceeds [SmsReceiver.DEADLINE_MS] and the rest is cancelled. */
public class DeadlineExceededException : RuntimeException("processing deadline exceeded")

/**
 * Handle returned by [SignalCollector.addSink]. [close] removes only the registration this handle created
 * and is safe to call more than once. Adding a sink that is already registered returns an inactive handle
 * ([isActive] is false) whose [close] does nothing.
 */
public interface SinkRegistration : Closeable {
    /** True while this handle owns a registration that hasn't been closed. */
    public val isActive: Boolean
}

/**
 * Entry point that routes collected signals to sinks and observers.
 *
 * - [SignalSink]: storage or other host processing. Any number can be registered. They run one at a time
 *   in registration order, and an exception in one sink doesn't affect the others. For SMS the receiver
 *   waits for all sinks to finish, within an 8-second deadline (see [SmsReceiver]).
 * - [signals]: a hot stream for live observation such as UI. No replay; the 64-event buffer drops the
 *   oldest event when full, so a slow observer never blocks collection. Don't use it for storage.
 * - Reading stored events is up to the storage module (`SignalStore`) or the host's own storage.
 *
 * Each signal is processed once and never retried; sinks are not a durable queue. Signals that arrive
 * before [initialize], or while there is no sink and no observer, are dropped and counted in [droppedCount].
 *
 * Every signal first passes the common privacy gate, in this order: collection and source switches,
 * allowed sender or package, sensitive content. Rejected signals reach no sink or observer.
 *
 * Call [initialize] from `Application.onCreate`. Android creates the Application before any receiver or
 * listener service, so the collector is ready even when the process starts in the background.
 */
public object SignalCollector {
    private const val TAG = "SignalCollector"

    @Volatile internal var policy: SourcePolicy? = null
        private set
    @Volatile internal var events: CollectorEvents = object : CollectorEvents {}
        private set
    /** One registration. Removal is by entry, so a stale handle can't remove a later registration of the same sink. */
    private class Entry(val sink: SignalSink)
    private val sinks = CopyOnWriteArrayList<Entry>()
    @Volatile private var sensitive: () -> SensitiveContentDetector = { DEFAULT_DETECTOR }

    /** Sinks that take at least this long are logged and reported through [CollectorEvents.onSlowSink]. */
    public const val SLOW_SINK_WARN_MS: Long = 1_000
    /** Lowered by tests only. */
    @Volatile internal var slowSinkWarnMs: Long = SLOW_SINK_WARN_MS

    @OptIn(ExperimentalCoroutinesApi::class)
    private val serial = Dispatchers.IO.limitedParallelism(1)
    /** Process-lifetime scope. SupervisorJob so one failed dispatch doesn't cancel the others. */
    private val scope = CoroutineScope(SupervisorJob() + serial)

    private val _state = MutableStateFlow(CollectorState.NOT_INITIALIZED)
    /** [CollectorState.READY] once [initialize] has been called. */
    public val state: StateFlow<CollectorState> = _state.asStateFlow()

    private val _listener = MutableStateFlow(ListenerConnection.UNKNOWN)
    /** Notification listener connection as observed in this process. Granted access alone doesn't mean connected. */
    public val listenerConnection: StateFlow<ListenerConnection> = _listener.asStateFlow()

    private val _signals = MutableSharedFlow<CollectedSignal>(replay = 0, extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /**
     * Live stream of processed signals, best effort: no replay and a 64-event buffer that drops the oldest
     * event when full. Signals rejected by the privacy gate are not emitted. Register a [SignalSink] for
     * anything that must not be lost.
     */
    public val signals: SharedFlow<CollectedSignal> = _signals.asSharedFlow()

    private val dropped = AtomicLong()
    /** Signals dropped since process start because the collector wasn't initialized or had no sink and no observer. */
    public val droppedCount: Long get() = dropped.get()
    private val filtered = AtomicLong()
    /** Signals rejected by the privacy gate since process start. */
    public val filteredCount: Long get() = filtered.get()

    /**
     * Initializes the collector. Calling it again replaces the policy, event listener and detector
     * but keeps registered sinks.
     *
     * @param policy decides whether collection is on and which senders and packages are allowed.
     * @param events receives lifecycle and diagnostic callbacks.
     * @param sensitive returns the detector for the common sensitive-content check and is called for every
     *   signal. The default uses the built-in OTP and password patterns. To apply keywords kept in storage,
     *   pass a function that returns the current detector, such as `{ store.sensitiveDetector() }`.
     * @return true on the first call in this process.
     */
    public fun initialize(
        policy: SourcePolicy,
        events: CollectorEvents = object : CollectorEvents {},
        sensitive: () -> SensitiveContentDetector = { DEFAULT_DETECTOR },
    ): Boolean {
        val first = this.policy == null
        if (!first) Log.w(TAG, "Already initialized: replacing policy and event listener")
        this.events = events
        this.sensitive = sensitive
        this.policy = policy
        _state.value = CollectorState.READY
        return first
    }

    /**
     * Registers [sink]. Sinks run one at a time in registration order on a background dispatcher.
     * Thread-safe; a sink added or removed during processing takes effect from the next signal.
     *
     * Adding an instance that is already registered (`===`) is rejected, so it still runs once per signal,
     * and the returned handle is inactive. Closing the returned handle removes only this registration.
     */
    public fun addSink(sink: SignalSink): SinkRegistration = synchronized(sinks) {
        if (sinks.any { it.sink === sink }) return NoopRegistration
        val entry = Entry(sink)
        sinks += entry
        EntryRegistration(entry)
    }

    private object NoopRegistration : SinkRegistration {
        override val isActive: Boolean get() = false
        override fun close() {}
    }

    private class EntryRegistration(private val entry: Entry) : SinkRegistration {
        override val isActive: Boolean get() = sinks.contains(entry)
        override fun close() { synchronized(sinks) { sinks.remove(entry) } }
    }

    public val isInitialized: Boolean get() = policy != null
    public val sinkCount: Int get() = sinks.size

    /**
     * Processes a signal supplied by the host (imported history, another source, tests) through the same
     * privacy gate, serial dispatcher and sinks as system callbacks, and waits for the result.
     * Cancelling the caller cancels the in-flight processing.
     *
     * @return each sink's outcome in registration order; a single outcome if the gate rejected the signal;
     *   an empty list if the collector isn't initialized or has no sink and no observer. When called from
     *   inside a sink, the signal is queued and an empty list is returned immediately.
     */
    public suspend fun submit(signal: RawSignal): List<IngestOutcome> {
        // Re-entrant call from a sink: waiting would deadlock on the processing mutex, so queue it instead.
        if (currentCoroutineContext()[ProcessingMarker.Key] != null) {
            scope.launch { process(signal) }
            return emptyList()
        }
        return withContext(serial) { process(signal) }
    }

    /** Marks coroutines that hold the processing mutex, to detect re-entrant submits. */
    private object ProcessingMarker : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        object Key : kotlin.coroutines.CoroutineContext.Key<ProcessingMarker>
    }

    internal fun setListener(state: ListenerConnection) { _listener.value = state }

    /** Records a system callback that arrived before initialization; its content was not read. */
    internal fun noteDroppedBeforeInit() { dropped.incrementAndGet() }

    /** Fire-and-forget processing for notification callbacks. */
    internal fun dispatch(signal: RawSignal) {
        scope.launch { process(signal) }
    }

    internal suspend fun dispatchAndWait(signal: RawSignal): List<IngestOutcome> = withContext(serial) { process(signal) }

    /**
     * Serializes the processing of a whole signal across all sinks. limitedParallelism(1) only limits
     * threads: while a sink suspends, another signal can start and interleave. The mutex prevents that.
     */
    private val processing = kotlinx.coroutines.sync.Mutex()

    private suspend fun process(signal: RawSignal): List<IngestOutcome> =
        processing.withLock { withContext(ProcessingMarker) { processLocked(signal) } }

    /**
     * Processes [signals] within [timeoutMs] for the SMS receiver, whose goAsync window is about 10 seconds.
     * On timeout the remaining work is cancelled and false is returned. Cancellation releases the mutex,
     * so later signals are unaffected.
     */
    internal suspend fun dispatchWithDeadline(signals: List<RawSignal>, timeoutMs: Long): Boolean {
        val ok = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { signals.forEach { dispatchAndWait(it) }; true } ?: false
        // Report the timeout so the loss isn't silent. No content is included.
        if (!ok) runCatching { events.onDispatchFailed(System.currentTimeMillis(), DeadlineExceededException()) }
        return ok
    }

    /**
     * Common privacy gate, applied to every signal that passes through the hub (realtime SMS and notifications,
     * notification recovery and [submit]) before any sink or observer sees it. Calling a sink's `accept`
     * directly bypasses it. Order: collection and source switches, allowed source, sensitive content.
     * Returns null if the signal passes. The collection switch exception for history imports the user starts
     * explicitly lives only in storage's `RunOptions(explicitUserAction)`, not here.
     */
    private fun gate(p: SourcePolicy, signal: RawSignal): IngestOutcome? {
        if (!p.isCollectionEnabled() || !p.isSourceEnabled(signal.sourceType)) return IngestOutcome.COLLECTION_DISABLED
        val allowed = when (signal.sourceType) {
            SourceType.SMS -> signal.sender?.let(p::isSenderAllowed) == true
            SourceType.PUSH -> signal.sourcePackage?.let(p::isPackageAllowed) == true
        }
        if (!allowed) return IngestOutcome.NOT_ALLOWED
        if (sensitive().isSensitive(signal.title, signal.body)) return IngestOutcome.FILTERED_SENSITIVE
        return null
    }

    /**
     * @return each sink's outcome in registration order; only the gate outcome if the signal was rejected;
     *   an empty list if not initialized or there is no sink and no observer.
     */
    private suspend fun processLocked(signal: RawSignal): List<IngestOutcome> {
        val p = policy
        if (p == null || (sinks.isEmpty() && _signals.subscriptionCount.value == 0)) {
            dropped.incrementAndGet()
            Log.w(TAG, "Signal dropped: not initialized or no sink/observer")
            return emptyList()
        }
        val blocked = try {
            gate(p, signal)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // A broken policy fails closed. Log the exception class only.
            Log.e(TAG, "policy check failed: ${e.javaClass.simpleName}")
            IngestOutcome.FAILED
        }
        if (blocked != null) {
            filtered.incrementAndGet()
            runCatching { events.onSignalFiltered(System.currentTimeMillis(), signal.path, blocked) }
            return listOf(blocked)
        }
        val outcomes = sinks.map { entry -> runSink(entry.sink, signal) }
        _signals.tryEmit(CollectedSignal(signal, outcomes))
        return outcomes
    }

    private suspend fun runSink(sink: SignalSink, signal: RawSignal): IngestOutcome {
        val started = System.nanoTime()
        val outcome = try {
            sink.accept(signal)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Rethrow only if this processing was cancelled (SMS deadline or caller). A sink that cancelled
            // itself, for example with its own withTimeout, counts as a failure.
            currentCoroutineContext().ensureActive()
            Log.e(TAG, "sink cancelled itself: ${e.javaClass.simpleName}")
            runCatching { events.onDispatchFailed(System.currentTimeMillis(), e) }   // a throwing host listener must not skip other sinks
            IngestOutcome.FAILED
        } catch (e: Exception) {
            // Exception messages can contain message content, so log the class name only.
            Log.e(TAG, "sink failed: ${e.javaClass.simpleName}")
            runCatching { events.onDispatchFailed(System.currentTimeMillis(), e) }   // a throwing host listener must not skip other sinks
            IngestOutcome.FAILED
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        if (ms >= slowSinkWarnMs) {
            val name = sink.javaClass.name
            Log.w(TAG, "slow sink: $name ${ms}ms")
            runCatching { events.onSlowSink(System.currentTimeMillis(), name, ms) }
        }
        return outcome
    }

    /** Resets all global state, as if the process had been recreated. */
    @io.github.codebywoochan.signalkit.core.SignalKitTestingApi
    public fun resetForTesting() {
        policy = null; events = object : CollectorEvents {}; sinks.clear(); dropped.set(0); filtered.set(0)
        sensitive = { DEFAULT_DETECTOR }; slowSinkWarnMs = SLOW_SINK_WARN_MS
        _state.value = CollectorState.NOT_INITIALIZED; _listener.value = ListenerConnection.UNKNOWN
    }
}

private val DEFAULT_DETECTOR = SensitiveContentDetector()
