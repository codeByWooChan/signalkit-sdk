# Public API (0.1.0-SNAPSHOT)

The authoritative list is the ABI dump of each module: `core/api/core.api`, `rules/api/rules.api`, `collector/api/collector.api`, `storage/api/storage.api`, `signalkit/api/signalkit.api`. `./gradlew check` fails if the code and the dumps differ (see "API compatibility" below).

## Entry point — `io.github.codebywoochan.signalkit` (artifact `signalkit`)
| Need | API |
|---|---|
| Initialize | `SignalKit.initialize(context) { … }` → `SignalKit` (idempotent) |
| Init state | `SignalKit.isInitialized`, `SignalKit.currentReadiness`, `kit.readiness: StateFlow<SignalKitState>`, `suspend kit.awaitReady()`, `kit.initFailure`, `suspend kit.retryInitialization()`, `kit.state` (collector only) |
| Config builder | `policy`, `collectorSettingsName`, `lifecycle`, `useStorage(StoreConfig, KeyHasher?)`, `addSink(SignalSink)`, `defaultRules(vararg Rule)` |
| Permissions | `kit.permissionStatus()`, `kit.missingPermissions(vararg Feature)` |
| Capabilities | `kit.capabilities(): List<Capability>` |
| Collection settings | `kit.settings: CollectorSettings?` (null with a custom policy) |
| Start / stop collection | `kit.setCollectionEnabled(Boolean)`, `kit.isCollectionEnabled` |
| Submit a signal | `suspend kit.submit(RawSignal): List<IngestOutcome>` |
| Realtime observation | `kit.signals: SharedFlow<CollectedSignal>` (lossy, see ARCHITECTURE) |
| Custom sink | `kit.addSink(SignalSink)` / config `addSink` |
| SMS history | `suspend kit.readHistory(from, to, includeMms) { batch -> } : HistoryReadResult` (allow list + sensitive filter; no collection switch; stores nothing), `kit.historyReader()` (lower level: sensitive filter only, your `senderFilter` decides senders) |
| Stored events | `kit.reader: SignalReader?`, `kit.manager: SignalManager?`, `kit.store: SignalStore?` |
| Notification recovery | `kit.rescanActiveNotifications()`, `kit.listenerConnection` |
| Tests only | `SignalKit.resetForTesting()` — `@SignalKitTestingApi` opt-in |

## Rule matches (rules module, no Android / Room)
`MatchedSignalSink(rules, hasher = Sha256Hasher, engine) { event: MatchedEvent -> }` — on Android pass `KeystoreHmacHasher()` so keys match `addMatchedSink` and SDK storage, and reuse one instance for realtime and history; `accept` called directly runs no privacy checks. It is a `SignalSink` that delivers only rule matches (enabled rules; `DISABLED` storage policy not delivered). `evaluate(signal)` checks without delivering. Outcomes: `STORED`, `NO_RULE_MATCH`, `REQUIRED_FIELD_MISSING`, `STORAGE_DISABLED_BY_RULE`; a throwing handler propagates (collector → `FAILED`).
`MatchedEvent` (sourceType, path, sender, sourcePackage, applicationName, eventTime, receivedAt, notificationKey, `dedupKey`, `matches`; **no body/title**), `MatchedRule` (ruleId, ruleName, ruleVersion, fields, fieldErrors, `field(name)`), `RawSignal.toRuleInput()`, `DedupKeys.of(hasher, signal)`.
Entry point: `SignalKitConfig.Builder.addMatchedSink(rules, hasher?) { }`, `kit.addMatchedSink(rules, hasher?) { }: SinkRegistration`.

## core
`RawSignal`, `SourceType`, `CollectionPath`, `EventType`, `ProcessingStatus`, `IngestOutcome`, `SignalSink`, `SourcePolicy`, `KeyHasher`, `Sha256Hasher`, `DedupKeys`, `SenderNormalizer`, `TextNormalizer`, `SensitiveContentDetector`, `SignalKitTestingApi`.

## rules
`Rule`, `RuleDefinition`, `SourceFilter`, `ConditionGroup`, `MatchCondition`, `MatchTarget`, `MatchOperator`, `GroupOperator`, `FieldSpec`, `FieldType`, `ExtractionMethod`, `KeywordMapping`, `StoragePolicy`, `RuleEngine` (`evaluate`, `evaluateRule`), `RuleInput`, `RuleValidator`, `RuleJson.encode/decode`, `TextMasker`.

## collector
`SignalCollector` (hub: `initialize(policy, events, sensitive)`, `addSink` → `SinkRegistration` (`isActive`, idempotent `close()`; duplicate instance → inactive no-op handle), `submit` (privacy gate first), `signals`, `state`, `droppedCount`, `filteredCount`, `SLOW_SINK_WARN_MS`), `CollectorEvents` (`onSignalFiltered`, `onSlowSink`, …), `SmsHistoryReader(context, detector)` / `HistoryReadResult`, `senderCounts(from, to, includeMms): List<SenderCount>` (no bodies), `DeadlineExceededException`, `CollectorSettings` (allow lists, switches), `SmsReceiver`, `SignalNotificationListener` (open), `SmsHistoryReader`, `CollectorPermissions`, `Capabilities` / `Capability` / `Feature` / `CapabilityStatus`, `BackgroundStatus`.

## storage
`SignalStore` (implements `SignalReader`, `SignalManager` and `SignalSink`; `create(context, policy, config)`, `accept(signal)`, `accept(signal, RunOptions)`, `preview(signal, includeDisabledRules, RunOptions)`), `StoreConfig`, `RunOptions`, `PipelinePreview`, `RuleRepository` (CRUD, versions, `saveIfAbsent`, restore, duplicate), `EventFilter`, `StoredEvent`, `StoredField`, `StoredEventDetail`, `ProcessingLog`, `Checkpoint`, `KeystoreHmacHasher`.
Room entities, DAOs, the database class and the processing pipeline (`IngestPipeline`) are `internal`; Room types never appear in public signatures.

### Storage without the umbrella module
```kotlin
val settings = CollectorSettings(context)
val store = SignalStore.create(context, settings)   // Room, rules, dedup, search
SignalCollector.initialize(settings)
SignalCollector.addSink(store)                      // SignalStore is a SignalSink
store.preview(signal)                               // rule test without writing
store.accept(signal, RunOptions(ruleIds = setOf(ruleId), explicitUserAction = true))   // e.g. history import
```

## Visibility
Room entities, DAOs, the database class and the ingest pipeline are internal and may change without notice. `SignalStore` is public because storage-only setups need `create`, sink registration, `preview` and `accept(signal, RunOptions)`. App code that only reads or manages data should depend on the narrower `SignalReader` and `SignalManager` interfaces.

## Localization
All strings produced by the SDK are English. Strings meant for end users — `Feature.label`, `Capability.reason`, `ValidationIssue.message`, `FieldError.message`, `BackgroundStatus.standbyBucketLabel` — are plain descriptions, not translated resources. To show your own language, key your text on the structured values instead: `Feature` and `CapabilityStatus`, the validation `path`, the field name.

## API compatibility checking
- Tool: Kotlin Gradle Plugin built-in ABI validation (`abiValidation()`, tasks `checkKotlinAbi` / `updateKotlinAbi`) for JVM **and** Android modules. Android modules use the `org.jetbrains.kotlin.android` plugin (`android.builtInKotlin=false`) because with AGP's built-in Kotlin the dump for Android modules came out empty.
- Guard against empty dumps: the root task `verifyApiDumps` (part of `check`) fails if any dump is missing or has fewer than 10 public lines.
- Verified detections: public function removed (core), parameter type changed (storage `Int`→`Long`), non-suspend return type changed (`Long`→`Int`); internal-only change passes.
- **Known gap:** a changed return type of a `suspend` function is invisible in the JVM signature (`Object`). `samples/ApiSurfaceCheck.kt` assigns those results to explicitly typed values so such a change breaks compilation instead.
- Not checked: behavioural changes, default argument values, KDoc.
