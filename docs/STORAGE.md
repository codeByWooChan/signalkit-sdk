# Storage (optional, `signalkit-storage`)

Enable with `useStorage()` in the builder, or without the umbrella module via `SignalStore.create(context, policy, config)` + `SignalCollector.addSink(store)`. `store.preview(signal)` evaluates without writing; `store.accept(signal, RunOptions(...))` limits rules or marks an explicit user action (history import). Without it, nothing is written to disk by the SDK except collector settings (SharedPreferences).

## What is stored
Per event: source type, path, sender or package, app name, event/received/stored times, notification id/key, processing status, the rule(s) that matched with their version, and the **extracted fields**. The message body is **not** stored unless a matching rule uses `StoragePolicy.MASKED` (digits masked). Raw text is never logged. Extracted `STRING` fields are parts of the message (for example a shop name), so choose fields with that in mind.

The database is a regular Room (SQLite) file in app-private storage. The SDK does not encrypt it and does not change your backup settings; exclude it from Auto Backup and device transfer in your app if needed (`android:dataExtractionRules`).
Processing logs (`collection_logs`) keep only outcome kinds and exception class names.

## Reading — `SignalReader` (`kit.reader`)
| Call | Use |
|---|---|
| `pagedEvents(filter): Flow<PagingData<StoredEvent>>` | lists in UI (Paging 3) |
| `listEvents(filter, limit)` | one-shot queries |
| `recentEvents(limit)` | dashboards |
| `detail(id)`, `fieldsOf(id)` | one event |
| `totalEvents()`, `fieldNames()`, `diagnosticSummary()` | stats |

`EventFilter(from, toExclusive, sourceType, path, ruleId, keyword, fieldName, fieldValue, minNumber, maxNumber, sender, sourcePackage, storedFrom)` — all optional, combined with AND. `keyword` searches app name, package, sender, masked body (if stored) and extracted field values. Numeric range applies to the named field.

## Managing — `SignalManager` (`kit.manager`)
`rules` (`RuleRepository`), `retentionDays` (default 365; 0 = keep forever), `purgeExpired()`, `deleteEvent(id)`, `countInRange` / `deleteInRange` (by event time), `countStoredInRange` / `deleteStoredInRange` (by stored time — use this to undo a history import), `deleteAllEvents()`, `sensitiveKeywords` / `setSensitiveKeywords`, `updateProcessingStatus(id, status)`.

## Rules repository
`save` (new version on change), `saveIfAbsent` (by name), `get`, `allRules`, `enabledRules`, `observeRules`, `observeVersions`, `version`, `restore`, `duplicate`, `setEnabled`, `delete`. Every stored event records the rule id **and version** it matched.

## Performance notes
Measured on JVM (Robolectric, SQLite) with 100,000 synthetic events: keyword and field-range searches use indexed joins (`IN` subqueries); correlated `EXISTS` for field conditions was ~27 s and is not used. Run `./gradlew :testing:testDebugUnitTest -Dbench=true` to reproduce.

## Schema and migrations
`SignalDatabase` version 2, schemas in `storage/schemas/`. Every schema change bumps the version and adds a migration; destructive fallback is never enabled. The database file name defaults to `signalkit.db` (configurable).

## Dedup
HMAC-SHA256 keys from Android Keystore. Same message from realtime and history import → one event (`DUPLICATE` on the second). A `MatchedSignalSink` built with `KeystoreHmacHasher(config.keystoreAlias)` produces the same `dedupKey` as the store (`StoredEvent.deduplicationKey`). The same content from the same source arriving again with a slightly different timestamp is stored but marked as a possible duplicate (`duplicateSuspectOf`), never silently merged. Amount and time alone are never used for dedup.

## Configuration

| Item | Where | Default |
|---|---|---|
| Room database file | `StoreConfig.databaseName` | `signalkit.db` |
| Storage settings (retention, sensitive keywords) | `StoreConfig.settingsName` | `signalkit_storage_settings` |
| Dedup HMAC key alias (Android Keystore) | `StoreConfig.keystoreAlias` | `signalkit_dedup_hmac_v1` |
| In-memory DB (tests) | `StoreConfig.inMemory` | `false` |
| Collector settings (allow lists, switches) | `collectorSettingsName` / `CollectorSettings(context, prefsName)` | `signalkit_collector_settings` |
| Retention | `kit.manager?.retentionDays` | see `SignalStore` |
| Sensitive keywords (extra) | `kit.manager?.setSensitiveKeywords(...)` | built-in OTP/password patterns always apply |

```kotlin
SignalKit.initialize(this) {
    collectorSettingsName = "ledger_collector"
    useStorage(StoreConfig(databaseName = "ledger-signals.db", settingsName = "ledger_store", keystoreAlias = "ledger_dedup_v1"))
}
```

### Notes
- Changing names never deletes old data; it just creates new files.
- Changing `keystoreAlias` on an app that already has data changes every dedup key: old and new copies of the same message will not be recognized as duplicates.
- One configuration per process (the collector hub is a process-wide singleton). Different apps are isolated by Android anyway.
- `DedupKeys` format version (`v1`) is not configurable; changing it is a breaking data change.
- `policy = MyPolicy()` replaces the built-in allow lists with your own `SourcePolicy`; then `kit.settings` is null and `setCollectionEnabled` throws `IllegalStateException` (control collection through your policy).
- `useStorage(config, hasher)` — pass a `KeyHasher` only in tests (e.g. `Sha256Hasher` under Robolectric, where Android Keystore is unavailable). Production uses `KeystoreHmacHasher`.
