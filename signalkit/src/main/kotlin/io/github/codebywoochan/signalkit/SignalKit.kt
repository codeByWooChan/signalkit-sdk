package io.github.codebywoochan.signalkit

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import io.github.codebywoochan.signalkit.collector.Capabilities
import io.github.codebywoochan.signalkit.collector.Capability
import io.github.codebywoochan.signalkit.collector.CollectedSignal
import io.github.codebywoochan.signalkit.collector.CollectorEvents
import io.github.codebywoochan.signalkit.collector.CollectorPermissions
import io.github.codebywoochan.signalkit.collector.Feature
import io.github.codebywoochan.signalkit.collector.CollectorSettings
import io.github.codebywoochan.signalkit.collector.CollectorState
import io.github.codebywoochan.signalkit.collector.ListenerConnection
import io.github.codebywoochan.signalkit.collector.SignalCollector
import io.github.codebywoochan.signalkit.collector.SignalNotificationListener
import io.github.codebywoochan.signalkit.collector.SinkRegistration
import io.github.codebywoochan.signalkit.collector.HistoryReadResult
import io.github.codebywoochan.signalkit.collector.SmsHistoryReader
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.KeyHasher
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SensitiveContentDetector
import io.github.codebywoochan.signalkit.core.SignalKitTestingApi
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.core.SourcePolicy
import io.github.codebywoochan.signalkit.rules.MatchedEvent
import io.github.codebywoochan.signalkit.rules.MatchedSignalSink
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.storage.Checkpoints
import io.github.codebywoochan.signalkit.storage.SignalManager
import io.github.codebywoochan.signalkit.storage.SignalReader
import io.github.codebywoochan.signalkit.storage.KeystoreHmacHasher
import io.github.codebywoochan.signalkit.storage.LifecycleLog
import io.github.codebywoochan.signalkit.storage.SignalStore
import io.github.codebywoochan.signalkit.storage.StoreConfig

/**
 * Configuration for [SignalKit.initialize], built with [SignalKitConfig.Builder].
 *
 * - [policy]: which sources may be collected. When null, a [CollectorSettings] instance backed by
 *   [collectorSettingsName] is used.
 * - [storage]: when set, SignalKit opens its Room store and registers it as a sink. When null,
 *   signals are only delivered to your own sinks and observers.
 */
public class SignalKitConfig private constructor(
    public val policy: SourcePolicy?,
    public val collectorSettingsName: String,
    public val storage: StoreConfig?,
    internal val storageHasher: KeyHasher?,
    public val sinks: List<SignalSink>,
    public val lifecycle: CollectorEvents?,
    /** Rules seeded into the SDK store; see [Builder.defaultRules]. */
    public val defaultRules: List<Rule>,
    internal val matchedSinks: List<MatchedSpec>,
) {
    internal class MatchedSpec(val rules: List<Rule>, val hasher: KeyHasher?, val onMatched: suspend (MatchedEvent) -> Unit)

    /** Builder used inside the `configure` block of [SignalKit.initialize]. */
    public class Builder {
        /**
         * Your own source policy. When set, [collectorSettingsName] is ignored and
         * [SignalKit.setCollectionEnabled] throws, because the host owns collection state.
         */
        public var policy: SourcePolicy? = null
        /**
         * Preferences file used by the default [CollectorSettings] policy. Changing it on an existing
         * install starts from a different file, so previously saved settings are not picked up.
         */
        public var collectorSettingsName: String = CollectorSettings.PREFS
        /** Lifecycle callbacks (listener connected/disconnected, recovery, failures). Never carries message content. */
        public var lifecycle: CollectorEvents? = null
        private var storage: StoreConfig? = null
        private var hasher: KeyHasher? = null
        private val sinks = mutableListOf<SignalSink>()
        private val rules = mutableListOf<Rule>()
        private val matched = mutableListOf<MatchedSpec>()

        /**
         * Enables the SDK's Room store, which evaluates rules, removes duplicates and keeps matched events
         * on the device for search.
         *
         * @param hasher key hasher for duplicate detection. Intended for tests; the default is an
         *   Android Keystore HMAC using [StoreConfig.keystoreAlias].
         */
        public fun useStorage(config: StoreConfig = StoreConfig(), hasher: KeyHasher? = null) {
            storage = config; this.hasher = hasher
        }

        /**
         * Adds a sink for your own processing, such as writing to your database. Sinks run one after
         * another in registration order; an exception in one does not affect the others.
         */
        public fun addSink(sink: SignalSink) { sinks += sink }

        /**
         * Rules to seed into the SDK store. Only used with [useStorage].
         *
         * During initialization each rule is saved only if no rule with the same name exists, so it is
         * safe to pass the same rules on every launch and user edits are never overwritten.
         */
        public fun defaultRules(vararg rule: Rule) { rules += rule }

        /**
         * Registers a [MatchedSignalSink] that calls [onMatched] only for signals matching [rules].
         * Works with or without [useStorage].
         *
         * [MatchedEvent] carries source metadata, extracted fields and a dedup key, not the message body.
         * When [hasher] is null, [MatchedEvent.dedupKey] is an Android Keystore HMAC under the same alias
         * as the SDK store, so the same source message produces the same key in both places.
         *
         * To apply the same rules to past messages, create one [MatchedSignalSink] yourself with
         * `KeystoreHmacHasher(alias)` (the store's alias, default [StoreConfig.DEFAULT_KEYSTORE_ALIAS]), register it
         * with [addSink] and feed it the batches from [SignalKit.readHistory]. A sink built with its default
         * `Sha256Hasher` produces different keys for the same message.
         */
        public fun addMatchedSink(rules: List<Rule>, hasher: KeyHasher? = null, onMatched: suspend (MatchedEvent) -> Unit) {
            matched += MatchedSpec(rules.toList(), hasher, onMatched)
        }

        internal fun build() = SignalKitConfig(policy, collectorSettingsName, storage, hasher, sinks.toList(), lifecycle, rules.toList(), matched.toList())
    }
}

/**
 * Readiness of the SDK, exposed as [SignalKit.readiness].
 *
 * - [NOT_INITIALIZED]: [SignalKit.initialize] has not been called.
 * - [INITIALIZING]: collection is running while required setup (opening the store, seeding default
 *   rules) completes. Signals that arrive now wait in the store sink for up to
 *   [SignalKit.READY_WAIT_MS]; nothing extra is buffered.
 * - [READY]: required setup finished. Without storage this is the state right after initialize.
 * - [FAILED]: required setup failed. [SignalKit.initFailure] holds the exception class name;
 *   call [SignalKit.retryInitialization] to try again.
 */
public enum class SignalKitState { NOT_INITIALIZED, INITIALIZING, READY, FAILED }

/**
 * Entry point of the SDK. Call [initialize] from `Application.onCreate`; the system creates the
 * Application before any receiver or listener, so collection is ready even when the process starts
 * in the background.
 *
 * ```
 * val kit = SignalKit.initialize(context) {
 *     useStorage()                  // optional: on-device Room store
 *     addSink { signal -> ... }     // optional: your own processing
 * }
 * ```
 *
 * SignalKit does not request permissions or declare manifest entries for you; the host app owns both.
 */
public class SignalKit private constructor(
    private val appContext: Context,
    public val config: SignalKitConfig,
    /** The source policy in effect: either [SignalKitConfig.policy] or [settings]. */
    public val policy: SourcePolicy,
    /** The default settings-backed policy, or null when a custom [SourcePolicy] is configured. */
    public val settings: CollectorSettings?,
    /** The SDK store, or null when [SignalKitConfig.Builder.useStorage] was not called. */
    public val store: SignalStore?,
) {
    private val _readiness = MutableStateFlow(if (store == null) SignalKitState.READY else SignalKitState.INITIALIZING)
    /** SDK readiness, including the store and default rules. Independent of the collector [state]. */
    public val readiness: StateFlow<SignalKitState> = _readiness.asStateFlow()
    @Volatile private var _initFailure: String? = null
    /** Exception class name of the last required-setup failure, or null. Never contains message content. */
    public val initFailure: String? get() = _initFailure
    private val initMutex = Mutex()
    /**
     * Deadline in [System.nanoTime] for signals waiting on readiness. It is fixed when setup starts and
     * shared by all signals, so waiting never exceeds one budget in total.
     */
    @Volatile internal var readyWaitDeadline: Long = System.nanoTime() + readyWaitMs * 1_000_000

    /**
     * Suspends until [readiness] is [SignalKitState.READY] or [SignalKitState.FAILED] and returns that state.
     * Safe to call from the main thread.
     */
    public suspend fun awaitReady(): SignalKitState =
        readiness.first { it == SignalKitState.READY || it == SignalKitState.FAILED }

    /**
     * Runs required setup again after [SignalKitState.FAILED] and returns the resulting state.
     * Returns immediately when already [SignalKitState.READY]. Safe to call from the main thread.
     *
     * Default rules are matched by name, so retrying after a partial failure adds only the missing ones.
     */
    public suspend fun retryInitialization(): SignalKitState {
        if (readiness.value == SignalKitState.READY) return SignalKitState.READY
        runRequiredInit()
        return readiness.value
    }

    /**
     * Opens the store and seeds default rules; both must succeed to reach READY. On failure only the
     * exception class name is recorded.
     *
     * Retention cleanup runs afterwards, outside the lock. It is maintenance, not setup: a failure there
     * is logged but does not change readiness, because the store is still usable.
     */
    internal suspend fun runRequiredInit() {
        val s = store ?: run { _readiness.value = SignalKitState.READY; return }
        initMutex.withLock {
            if (_readiness.value == SignalKitState.READY) return
            readyWaitDeadline = System.nanoTime() + readyWaitMs * 1_000_000
            _readiness.value = SignalKitState.INITIALIZING
            try {
                beforeInitForTesting?.invoke()
                s.rules.allRules() // a real query, so opening the database and migrations fail here rather than later
                config.defaultRules.forEach { s.rules.saveIfAbsent(it) }
                _initFailure = null
                _readiness.value = SignalKitState.READY
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _initFailure = e.javaClass.simpleName
                _readiness.value = SignalKitState.FAILED
                Log.e(TAG, "initialization failed: ${e.javaClass.simpleName}")
                s.logLifecycle(LifecycleLog.INIT_FAILED, e.javaClass.simpleName)
                return
            }
        }
        try {
            s.purgeIfDue()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "maintenance failed: ${e.javaClass.simpleName}")
            s.logLifecycle(LifecycleLog.MAINTENANCE_FAILED, e.javaClass.simpleName)
        }
    }

    /**
     * Wraps the store sink so signals arriving during setup wait for it to finish.
     *
     * - The wait budget is a single [READY_WAIT_MS] window measured from the start of setup and shared by
     *   all signals. It does not restart per signal, so several SMS from one broadcast stay within the
     *   receiver's roughly 8-second `goAsync` limit.
     * - The collector dispatches signals one at a time, so waiting signals queue in order without an
     *   extra buffer.
     * - Signals are never dropped: after the budget runs out, or on FAILED, they are processed against
     *   the store as it is. A timeout is logged as `NOT_READY_TIMEOUT`, since the signal may have been
     *   evaluated before default rules were seeded.
     */
    private inner class ReadyGatedStoreSink(private val s: SignalStore) : SignalSink {
        override suspend fun accept(signal: RawSignal): IngestOutcome {
            if (_readiness.value == SignalKitState.INITIALIZING) {
                val remainingMs = (readyWaitDeadline - System.nanoTime()) / 1_000_000
                val done = remainingMs > 0 && withTimeoutOrNull(remainingMs) { awaitReady() } != null
                if (!done && _readiness.value == SignalKitState.INITIALIZING) {
                    Log.w(TAG, "storage not ready within ${readyWaitMs}ms of initialization; processing anyway")
                    s.logLifecycle(LifecycleLog.NOT_READY_TIMEOUT, signal.path.name)
                }
            }
            return s.accept(signal)
        }
    }

    /** Read-only access to stored events, or null without storage. */
    public val reader: SignalReader? get() = store
    /** Rule, retention and deletion management, or null without storage. */
    public val manager: SignalManager? get() = store

    /**
     * Turns collection on or off in the default [settings].
     *
     * @throws IllegalStateException when a custom [SourcePolicy] is configured; control collection through it instead.
     */
    public fun setCollectionEnabled(enabled: Boolean) {
        (settings ?: throw IllegalStateException("A custom SourcePolicy is in use: control collection through that policy")).setCollectionEnabled(enabled)
    }
    /** Whether [policy] currently allows collection. */
    public val isCollectionEnabled: Boolean get() = policy.isCollectionEnabled()

    /** Grant state of `RECEIVE_SMS`, `READ_SMS` and notification access, keyed by permission name. */
    public fun permissionStatus(): Map<String, Boolean> = CollectorPermissions.status(appContext)

    /**
     * Permissions still missing for [features]. Missing permissions never block initialization;
     * only the affected features stay inactive.
     */
    public fun missingPermissions(vararg features: Feature): Set<String> = CollectorPermissions.missingFor(appContext, features.toList())

    /**
     * Live stream of collected signals for UI and diagnostics. Best effort: no replay, a 64-item buffer,
     * and the oldest items are dropped when a collector falls behind. Use a sink for anything that must
     * not be lost.
     */
    public val signals: SharedFlow<CollectedSignal> get() = SignalCollector.signals
    /** Collector state. See [readiness] for whether the store is ready. */
    public val state: StateFlow<CollectorState> get() = SignalCollector.state
    /** Notification listener connection as observed in this process. */
    public val listenerConnection: StateFlow<ListenerConnection> get() = SignalCollector.listenerConnection

    /** Adds a sink at runtime. Close the returned registration to remove it. */
    public fun addSink(sink: SignalSink): SinkRegistration = SignalCollector.addSink(sink)

    /**
     * Runtime counterpart of [SignalKitConfig.Builder.addMatchedSink]: [onMatched] receives a [MatchedEvent]
     * (metadata, fields and dedup key, no message body) for each signal matching [rules]. When [hasher] is null,
     * the Keystore HMAC under the store's alias is used. Close the returned registration to remove it.
     *
     * To apply the same rules to past messages, register one [MatchedSignalSink] built with
     * `KeystoreHmacHasher(alias)` with [addSink] and pass [readHistory] batches to the same instance, so both
     * paths produce the same dedup keys.
     */
    public fun addMatchedSink(rules: List<Rule>, hasher: KeyHasher? = null, onMatched: suspend (MatchedEvent) -> Unit): SinkRegistration =
        addSink(MatchedSignalSink(rules, hasher ?: defaultHasher(), onMatched = onMatched))

    /** Hasher shared with the store so matched sinks and stored events produce the same dedup keys. */
    internal fun defaultHasher(): KeyHasher = config.storageHasher
        ?: KeystoreHmacHasher(config.storage?.keystoreAlias ?: StoreConfig.DEFAULT_KEYSTORE_ALIAS)

    /**
     * Feeds a signal through the collection hub: the same checks as collected signals (collection and
     * source switches, allow list, sensitive filter), then every registered sink. Returns one outcome per sink.
     */
    public suspend fun submit(signal: RawSignal): List<IngestOutcome> = SignalCollector.submit(signal)

    /** Support status of each feature, considering permissions, settings and platform limits. */
    public fun capabilities(): List<Capability> = Capabilities.current(appContext, policy)

    /**
     * Returns a low-level reader for the SMS/MMS inbox. Requires `READ_SMS`. The reader applies only the
     * sensitive-content filter (including the user's keywords from the store); the caller chooses the sender
     * filter and whether to read at all. Prefer [readHistory], which applies the allow list.
     */
    public fun historyReader(): SmsHistoryReader = SmsHistoryReader(appContext, sensitiveDetector())

    /**
     * Reads past SMS (and MMS when [includeMms]) received in `[fromInclusive, toExclusive)`, in epoch
     * milliseconds, and passes them to [onBatch] oldest first. Only senders allowed by [policy] are read,
     * and sensitive messages such as OTPs are skipped. Nothing is stored by this call, and the batches do
     * not go through the collection hub or registered sinks.
     *
     * The collection and source switches are not checked: this is an import the user starts explicitly,
     * so it works while realtime collection is off. Requires `READ_SMS` and should run only on an explicit user action. The query runs on the caller's
     * dispatcher, so call it off the main thread. Cancelling the coroutine stops the read.
     *
     * To store the results, pass each signal to [store] with `accept(signal, RunOptions(explicitUserAction = true))`.
     *
     * @throws SecurityException when `READ_SMS` is not granted.
     */
    public suspend fun readHistory(
        fromInclusive: Long,
        toExclusive: Long,
        includeMms: Boolean = true,
        onBatch: suspend (List<RawSignal>) -> Unit,
    ): HistoryReadResult = historyReader().read(fromInclusive, toExclusive, includeMms, senderFilter = policy::isSenderAllowed, onBatch = onBatch)

    private fun sensitiveDetector(): SensitiveContentDetector = store?.sensitiveDetector() ?: DEFAULT_DETECTOR

    /**
     * Re-processes notifications currently shown, if the notification listener is connected.
     * Returns false when it is not.
     */
    public fun rescanActiveNotifications(): Boolean = SignalNotificationListener.rescanActiveNotifications()

    public companion object {
        private const val TAG = "SignalKit"
        @Volatile private var instance: SignalKit? = null
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val DEFAULT_DETECTOR = SensitiveContentDetector()

        /**
         * Total time signals may wait for the store to become ready, counted from the start of setup.
         * Chosen to leave headroom within the SMS receiver's `goAsync` limit.
         */
        public const val READY_WAIT_MS: Long = 5_000

        /** Overridden by tests only. */
        @Volatile internal var readyWaitMs: Long = READY_WAIT_MS

        /** Test hook run before required setup, used to hold the SDK in INITIALIZING. */
        @Volatile internal var beforeInitForTesting: (suspend () -> Unit)? = null

        /** Readiness of the current instance, or [SignalKitState.NOT_INITIALIZED] before [initialize]. */
        @JvmStatic
        public val currentReadiness: SignalKitState get() = instance?.readiness?.value ?: SignalKitState.NOT_INITIALIZED

        /**
         * Initializes the SDK and starts collection. Returns without blocking; required setup for the store
         * continues in the background and is reported through [readiness].
         *
         * Safe to call more than once: later calls return the existing instance and ignore their
         * [configure] block. Settings and the database persist, so calling this from
         * `Application.onCreate` restores the same state whenever the process restarts.
         */
        @JvmStatic
        public fun initialize(context: Context, configure: SignalKitConfig.Builder.() -> Unit = {}): SignalKit {
            instance?.let { Log.w(TAG, "Already initialized: returning the existing instance"); return it }
            synchronized(this) {
                instance?.let { return it }
                val app = context.applicationContext
                val config = SignalKitConfig.Builder().apply(configure).build()
                val settings = if (config.policy == null) CollectorSettings(app, config.collectorSettingsName) else null
                val policy: SourcePolicy = config.policy ?: settings!!
                val store = config.storage?.let { sc ->
                    SignalStore.create(app, policy, sc, config.storageHasher ?: KeystoreHmacHasher(sc.keystoreAlias))
                }
                val kit = SignalKit(app, config, policy, settings, store)
                SignalCollector.initialize(policy, lifecycleBridge(store, config.lifecycle),
                    sensitive = { store?.sensitiveDetector() ?: DEFAULT_DETECTOR })
                store?.let { SignalCollector.addSink(kit.ReadyGatedStoreSink(it)) }
                config.sinks.forEach { SignalCollector.addSink(it) }
                config.matchedSinks.forEach { m ->
                    SignalCollector.addSink(MatchedSignalSink(m.rules, m.hasher ?: kit.defaultHasher(), onMatched = m.onMatched))
                }
                instance = kit
                // Keep initialize() off the disk; ReadyGatedStoreSink holds signals that arrive meanwhile.
                if (store != null) scope.launch { kit.runRequiredInit() }
                return kit
            }
        }

        /** Whether [initialize] has been called in this process. */
        @JvmStatic
        public val isInitialized: Boolean get() = instance != null

        /** The initialized instance, or null. */
        @JvmStatic
        public fun getOrNull(): SignalKit? = instance

        /**
         * The initialized instance.
         *
         * @throws IllegalStateException if [initialize] has not been called.
         */
        @JvmStatic
        public fun get(): SignalKit = instance ?: throw IllegalStateException("Call SignalKit.initialize() in Application.onCreate first")

        /** Records lifecycle events in the store's log and checkpoints (when present) and forwards them to the host. */
        private fun lifecycleBridge(store: SignalStore?, host: CollectorEvents?): CollectorEvents = object : CollectorEvents {
            private fun log(kind: String, detail: String?, checkpoint: String?) {
                if (store != null) scope.launch { store.logLifecycle(kind, detail, checkpoint) }
            }
            override fun onListenerConnected(at: Long) {
                log(LifecycleLog.LISTENER_CONNECTED, null, Checkpoints.LISTENER_CONNECTED_AT); host?.onListenerConnected(at)
            }
            override fun onListenerDisconnected(at: Long) {
                log(LifecycleLog.LISTENER_DISCONNECTED, null, Checkpoints.LISTENER_DISCONNECTED_AT); host?.onListenerDisconnected(at)
            }
            override fun onRecoveryFinished(at: Long, scanned: Int, dispatched: Int) {
                log(LifecycleLog.RECOVERY, "active=$scanned allowed=$dispatched", Checkpoints.LAST_RECOVERY_AT)
                host?.onRecoveryFinished(at, scanned, dispatched)
            }
            override fun onDispatchFailed(at: Long, error: Throwable) {
                log(LifecycleLog.DISPATCH_FAILED, error.javaClass.simpleName, null); host?.onDispatchFailed(at, error)
            }
            override fun onSignalFiltered(at: Long, path: CollectionPath, outcome: IngestOutcome) {
                if (store != null) scope.launch { store.recordFilteredOutcome(outcome, path) }
                host?.onSignalFiltered(at, path, outcome)
            }
            override fun onSlowSink(at: Long, sinkClass: String, durationMs: Long) {
                log(LifecycleLog.SINK_SLOW, "${sinkClass.substringAfterLast('.')} ${durationMs}ms", null)
                host?.onSlowSink(at, sinkClass, durationMs)
            }
        }

        /** Clears the singleton and collector state to simulate a process restart. */
        @SignalKitTestingApi
        @JvmStatic
        public fun resetForTesting() {
            instance = null
            beforeInitForTesting = null
            readyWaitMs = READY_WAIT_MS
            SignalCollector.resetForTesting()
        }
    }
}
