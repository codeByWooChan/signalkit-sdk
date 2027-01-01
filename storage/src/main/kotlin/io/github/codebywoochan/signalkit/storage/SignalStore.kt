package io.github.codebywoochan.signalkit.storage

import android.content.Context
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import androidx.paging.map
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.core.KeyHasher
import io.github.codebywoochan.signalkit.core.ProcessingStatus
import io.github.codebywoochan.signalkit.core.SensitiveContentDetector
import io.github.codebywoochan.signalkit.core.SourcePolicy
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * Optional local storage for collected signals: a Room database, the rule repository, the ingest
 * pipeline, queries and statistics, retention and user-defined sensitive keywords.
 *
 * Register it with the collector as a [SignalSink]. Each signal then passes the collection
 * switches, the allowed-source check, the sensitive-content filter and the user rules before it
 * is deduplicated and stored. Only metadata and rule-extracted fields are stored; the message body
 * is kept only in masked form, and only for rules with the MASKED policy.
 *
 * The collection log records outcome kinds, collection paths and exception class names, never
 * bodies, titles or senders.
 *
 * Settings such as retention live in a SharedPreferences file separate from the database.
 * Create one instance per [StoreConfig] with [create] and keep it for the app's lifetime.
 */
public class SignalStore internal constructor(
    private val context: Context,
    internal val db: SignalDatabase,
    policy: SourcePolicy,
    hasher: KeyHasher,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The configuration this store was created with. */
    public val config: StoreConfig = StoreConfig(),
) : SignalReader, SignalManager, SignalSink {
    private val prefs = context.applicationContext.getSharedPreferences(config.settingsName, Context.MODE_PRIVATE)

    private val _sensitiveKeywords = MutableStateFlow(loadKeywords())
    override val sensitiveKeywords: StateFlow<Set<String>> = _sensitiveKeywords.asStateFlow()
    @Volatile private var detector = SensitiveContentDetector(_sensitiveKeywords.value)

    private fun loadKeywords(): Set<String> = prefs.getStringSet(KEY_SENSITIVE, emptySet()).orEmpty().toSet()

    override fun setSensitiveKeywords(keywords: Set<String>) {
        val clean = keywords.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        prefs.edit().putStringSet(KEY_SENSITIVE, clean).apply()
        detector = SensitiveContentDetector(clean)
        _sensitiveKeywords.value = clean
    }

    /** The sensitive-content detector in use: built-in rules plus [sensitiveKeywords]. */
    public fun sensitiveDetector(): SensitiveContentDetector = detector

    override val rules: RuleRepository = RuleRepository(db, clock)
    internal val pipeline: IngestPipeline = IngestPipeline(
        db, policy, rules, hasher, detector = { detector }, clock = clock, afterStore = { purgeIfDue() },
    )

    /**
     * Processes a signal and stores it if it passes the store's own checks and matches a rule that
     * stores events. The checks mirror the collection hub (collection and source switches, allow list,
     * sensitive filter), so signals passed here directly are filtered too. With
     * `RunOptions(explicitUserAction = true)` only the switches are skipped.
     *
     * Transient database failures are retried a few times before [IngestOutcome.FAILED] is
     * returned. The outcome is written to the collection log. Cancelling the caller cancels
     * processing; a cancelled signal is not retried or logged.
     */
    override suspend fun accept(signal: RawSignal): IngestOutcome = pipeline.accept(signal)

    /** Like [accept], but lets you restrict the rules or mark the run as user-initiated. See [RunOptions]. */
    public suspend fun accept(signal: RawSignal, options: RunOptions): IngestOutcome = pipeline.accept(signal, options)

    /**
     * Runs the same checks as [accept] without writing anything, e.g. for a rule tester or an
     * import preview.
     *
     * @param includeDisabledRules also evaluate disabled rules. Ignored when
     *   [RunOptions.ruleIds] is set, since those rules are always evaluated.
     */
    public suspend fun preview(
        signal: RawSignal,
        includeDisabledRules: Boolean = false,
        options: RunOptions = RunOptions(),
    ): PipelinePreview = pipeline.preview(signal, includeDisabledRules, options)

    override fun pagedEvents(filter: EventFilter): Flow<PagingData<StoredEvent>> =
        Pager(PagingConfig(pageSize = PAGE_SIZE, enablePlaceholders = false, initialLoadSize = PAGE_SIZE)) {
            db.events().page(EventQuery.build(filter))
        }.flow.map { pd -> pd.map { it.toPublic() } }

    override suspend fun listEvents(filter: EventFilter, limit: Int): List<StoredEvent> = db.events().list(EventQuery.build(filter, limit)).map { it.toPublic() }
    override fun recentEvents(limit: Int): Flow<List<StoredEvent>> =
        db.events().observeList(EventQuery.build(EventFilter(), limit)).map { l -> l.map { it.toPublic() } }
    override suspend fun fieldsOf(eventRowId: Long): List<StoredField> = db.events().fieldsOf(eventRowId).map { it.toPublic() }
    override fun fieldNames(): Flow<List<String>> = db.events().observeFieldNames()
    /** Distinct names of fields that have a numeric value, for range filters. */
    public fun numericFieldNames(): Flow<List<String>> = db.events().observeNumericFieldNames()
    public fun eventPackages(): Flow<List<String>> = db.events().observePackages()
    public fun eventSenders(): Flow<List<String>> = db.events().observeSenders()

    override suspend fun detail(eventRowId: Long): StoredEventDetail? {
        val ev = db.events()
        val e = ev.get(eventRowId) ?: return null
        val matches = ev.matchesOf(e.id)
        return StoredEventDetail(
            event = e.toPublic(matches.mapNotNull { it.ruleName }, ev.fieldsOf(e.id).map { it.toPublic() }),
            matches = matches,
            previous = e.previousEventRowId?.let { ev.get(it) }?.toPublic(),
            sameNotification = e.notificationKey?.let { ev.sameNotification(it, e.id) }.orEmpty().map { it.toPublic() },
            suspects = ev.suspectsAround(e.id).filter { it.id != e.id }.map { it.toPublic() },
        )
    }

    override suspend fun updateProcessingStatus(eventId: String, status: ProcessingStatus): Boolean =
        db.events().updateStatus(eventId, status.name) > 0

    override suspend fun deleteEvent(eventRowId: Long): Int = db.events().deleteById(eventRowId)

    /** Start of the current day in [zone], in epoch millis. */
    public fun todayStart(zone: ZoneId = ZoneId.systemDefault()): Long = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
    /** Collection log counts per kind since the start of today. */
    public fun todayCounts(zone: ZoneId = ZoneId.systemDefault()): Flow<List<KindCount>> = db.logs().observeCountsSince(todayStart(zone))
    public fun todayCountsByPath(zone: ZoneId = ZoneId.systemDefault()): Flow<List<KindPathCount>> = db.logs().observeCountsByPath(todayStart(zone))
    override fun totalEvents(): Flow<Int> = db.events().observeCount()
    public fun lastReceivedAt(): Flow<Long?> = db.events().observeLastReceivedAt()
    public fun lastStoredAt(): Flow<Long?> = db.events().observeLastStoredAt()
    /** Time of the last signal that reached the pipeline, whatever its outcome (see [INGEST_KINDS]). */
    public fun lastProcessedAt(): Flow<Long?> = db.logs().observeLastTimeOf(INGEST_KINDS)
    public fun lastFailureAt(): Flow<Long?> = db.logs().observeLastTimeOf(listOf("FAILED", LifecycleLog.DISPATCH_FAILED))
    public fun recentLogs(limit: Int = 50): Flow<List<ProcessingLog>> = db.logs().observeRecent(limit).map { l -> l.map { it.toPublic() } }
    public fun recentLogsOf(kind: String, limit: Int = 100): Flow<List<ProcessingLog>> =
        db.logs().observeRecentOf(kind, limit).map { l -> l.map { it.toPublic() } }
    public fun checkpoints(): Flow<List<Checkpoint>> = db.checkpoints().observeAll().map { l -> l.map { it.toPublic() } }
    /** Collection log counts per kind since [since]. */
    public fun logCountsSince(since: Long): Flow<List<KindCount>> = db.logs().observeCountsSince(since)

    override fun diagnosticSummary(since: Long): Flow<DiagnosticSummary> = db.logs().observeSummary(since)

    /** Notification listener connect, disconnect and recovery entries, newest first. */
    public fun listenerHistory(limit: Int = 30): Flow<List<ProcessingLog>> = db.logs().observeRecentOfKinds(
        listOf(LifecycleLog.LISTENER_CONNECTED, LifecycleLog.LISTENER_DISCONNECTED, LifecycleLog.RECOVERY), limit,
    ).map { l -> l.map { it.toPublic() } }

    /**
     * Stored events per day and source type over the last [days] days, including today.
     * The day boundary uses the current UTC offset of [zone], so a DST change within the window can
     * shift counts by an hour.
     */
    public fun daily(days: Int, zone: ZoneId = ZoneId.systemDefault()): Flow<List<DayCount>> {
        val from = LocalDate.now(zone).minusDays(days - 1L).atStartOfDay(zone).toInstant().toEpochMilli()
        val offset = zone.rules.getOffset(java.time.Instant.ofEpochMilli(clock())).totalSeconds * 1000L
        return db.events().observeDaily(from, offset)
    }

    /** Size of the database file including its WAL and SHM files, in bytes. `0` for in-memory stores. */
    public fun databaseBytes(): Long {
        if (config.inMemory) return 0
        val f = context.getDatabasePath(config.databaseName)
        return listOf(f, File(f.path + "-wal"), File(f.path + "-shm")).filter { it.exists() }.sumOf { it.length() }
    }

    /**
     * Writes a lifecycle entry (usually a [LifecycleLog] kind) to the collection log and optionally
     * sets [checkpointKey] to now. Failures are ignored.
     *
     * Never pass message content in [detail]; it is stored as is.
     */
    public suspend fun logLifecycle(kind: String, detail: String? = null, checkpointKey: String? = null) {
        bestEffort {
            val now = clock()
            db.logs().insert(CollectionLogEntity(0, now, kind, null, detail))
            if (checkpointKey != null) db.checkpoints().put(CheckpointEntity(checkpointKey, now, now))
        }
    }

    /**
     * Logs an outcome for a signal that the collector filtered out before it reached the store, so
     * diagnostic counts cover every received signal. Only the outcome and path are recorded.
     * Failures are ignored so diagnostics never block collection.
     */
    public suspend fun recordFilteredOutcome(outcome: IngestOutcome, path: CollectionPath) {
        try {
            db.logs().insert(CollectionLogEntity(0, clock(), outcome.name, path.name, null))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** Latest event time of any stored SMS, from real-time collection or history imports. */
    public suspend fun lastSmsEventTime(): Long? = listOfNotNull(
        db.checkpoints().get(Checkpoints.lastStored(CollectionPath.SMS_REALTIME)),
        db.checkpoints().get(Checkpoints.lastStored(CollectionPath.SMS_HISTORY)),
    ).maxOrNull()

    /** Records the start of an SMS history import. */
    public suspend fun markImportStarted(): Unit = db.checkpoints().put(CheckpointEntity(Checkpoints.IMPORT_STARTED_AT, clock(), clock()))

    /**
     * Records that an import covering up to [periodEnd] finished. Call only if the import ran to
     * completion without cancellation. The recorded value never moves backwards.
     */
    public suspend fun markImportCompleted(periodEnd: Long) {
        val prev = db.checkpoints().get(Checkpoints.IMPORT_COMPLETED_TO)
        if (prev == null || periodEnd > prev) db.checkpoints().put(CheckpointEntity(Checkpoints.IMPORT_COMPLETED_TO, periodEnd, clock()))
    }

    /**
     * Start time for an "import since last time" run: the last completed import end, or the latest
     * stored SMS time if no import has completed, minus [IMPORT_OVERLAP_MS].
     *
     * The overlap catches messages the SMS provider wrote late or an import interrupted mid-way;
     * messages seen twice are dropped by their dedup key. Returns `null` if there is no baseline.
     */
    public suspend fun importResumeFrom(): Long? =
        (db.checkpoints().get(Checkpoints.IMPORT_COMPLETED_TO) ?: lastSmsEventTime())?.minus(IMPORT_OVERLAP_MS)

    /** Events with an event time before this are subject to purge. `null` if retention is unlimited. */
    public fun retentionCutoff(): Long? = retentionDays.takeIf { it > 0 }?.let { clock() - it * DAY_MS }

    override var retentionDays: Int
        get() = prefs.getInt(KEY_RETENTION_DAYS, DEFAULT_RETENTION_DAYS)
        set(value) { prefs.edit().putInt(KEY_RETENTION_DAYS, value.coerceAtLeast(0)).apply() }

    override suspend fun purgeExpired(): Int {
        val now = clock()
        val days = retentionDays
        val deleted = if (days > 0) db.events().deleteOlderThan(now - days * DAY_MS) else 0
        db.logs().deleteOlderThan(now - LOG_RETENTION_DAYS * DAY_MS)
        db.checkpoints().put(CheckpointEntity(Checkpoints.LAST_PURGE_AT, now, now))
        if (deleted > 0) logLifecycle(LifecycleLog.RETENTION_PURGE, "deleted=$deleted")
        return deleted
    }

    /** Runs [purgeExpired] if at least 6 hours have passed since the last purge. */
    public suspend fun purgeIfDue() {
        val last = db.checkpoints().get(Checkpoints.LAST_PURGE_AT) ?: 0L
        if (clock() - last >= PURGE_INTERVAL_MS) purgeExpired()
    }

    override suspend fun countInRange(from: Long, toExclusive: Long): Int = db.events().countInRange(from, toExclusive)

    override suspend fun deleteInRange(from: Long, toExclusive: Long): Int {
        val n = db.events().deleteInRange(from, toExclusive)
        logLifecycle(LifecycleLog.DATA_CLEARED, "range deleted=$n")
        return n
    }

    override suspend fun countStoredInRange(from: Long, toExclusive: Long): Int = db.events().countStoredInRange(from, toExclusive)

    override suspend fun deleteStoredInRange(from: Long, toExclusive: Long): Int {
        val n = db.events().deleteStoredInRange(from, toExclusive)
        logLifecycle(LifecycleLog.DATA_CLEARED, "stored range deleted=$n")
        return n
    }

    override suspend fun deleteAllEvents() {
        db.withTransaction {
            db.events().deleteAll()
            db.logs().deleteAll()
            db.checkpoints().deleteAll()
        }
        logLifecycle(LifecycleLog.DATA_CLEARED)
    }

    public companion object {
        /** Page size used by [pagedEvents]. */
        public const val PAGE_SIZE: Int = 100
        public const val PREFS: String = StoreConfig.DEFAULT_SETTINGS_NAME
        private const val KEY_RETENTION_DAYS = "retention_days"
        private const val KEY_SENSITIVE = "sensitive_keywords"
        /** Default [retentionDays]. */
        public const val DEFAULT_RETENTION_DAYS: Int = 365
        /** Collection log entries older than this are removed by [purgeExpired]. */
        public const val LOG_RETENTION_DAYS: Long = 30L
        /** Overlap applied by [importResumeFrom]. */
        public const val IMPORT_OVERLAP_MS: Long = 24L * 60 * 60 * 1000
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val PURGE_INTERVAL_MS = 6L * 60 * 60 * 1000
        /** Outcome kinds that count as a received signal in diagnostics. */
        public val INGEST_KINDS: List<String> = listOf("STORED", "DUPLICATE", "NO_RULE_MATCH", "REQUIRED_FIELD_MISSING", "STORAGE_DISABLED_BY_RULE", "FILTERED_SENSITIVE", "FAILED")

        /**
         * Creates a store. Reads the settings file synchronously, and Room opens the database on
         * first access.
         *
         * @param policy decides whether collection is on and which senders and packages are allowed.
         * @param config database, settings and key names. Keep the defaults unless you need
         *   several independent stores.
         * @param hasher keyed hash for dedup keys. Defaults to a [KeystoreHmacHasher] using
         *   [StoreConfig.keystoreAlias].
         */
        @JvmStatic
        @JvmOverloads
        public fun create(
            context: Context,
            policy: SourcePolicy,
            config: StoreConfig = StoreConfig(),
            hasher: KeyHasher = KeystoreHmacHasher(config.keystoreAlias),
        ): SignalStore = SignalStore(context.applicationContext, SignalDatabase.create(context, config), policy, hasher, config = config)
    }
}
