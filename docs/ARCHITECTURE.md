# Architecture

```
signalkit ──► collector ──► core
    │  └────► rules ─────► core
    └───────► storage ───► rules, core
testing ───► storage      (tests only)
```
`collector` and `storage` never depend on each other. `core` and `rules` are pure Kotlin/JVM.

## Flow
```
SmsReceiver / SignalNotificationListener / host submit()      (readHistory: allow list + sensitive filter while reading; not the hub)
        │  RawSignal (not a data class: toString hides content)
        ▼
SignalCollector (process-wide hub)
   1. collection enabled?           → COLLECTION_DISABLED
   2. source (sender / package) allowed? → NOT_ALLOWED
   3. sensitive content (OTP, password)? → FILTERED_SENSITIVE
        (rejected signals: not delivered to any sink or observer; `submit` returns [gate outcome];
         CollectorEvents.onSignalFiltered(path, outcome) → storage diagnostics, no content)
        ▼  each SignalSink in registration order, sequentially
   IngestPipeline (storage)  4. user rules → NO_RULE_MATCH / REQUIRED_FIELD_MISSING / STORAGE_DISABLED_BY_RULE
                             5. dedup (HMAC key) → DUPLICATE, else STORED
   host sinks                any outcome they choose
        ▼
signals: SharedFlow<CollectedSignal>  (signal + outcomes per sink)
```
The order is fixed; steps 1–3 run in `SignalCollector` (collector module, depends only on core) before any sink or observer, so custom sinks, `signals`, collector-only use and `submit` are all covered. Storage repeats the same checks for direct `SignalStore.accept` calls. The only exception is `RunOptions(explicitUserAction = true)` on the storage path, which skips the collection on/off switch for a user-started import. It never skips the allow-list or the sensitive filter.

Two paths do not go through the hub. `kit.readHistory` applies the allow list and the sensitive filter while reading, but not the collection switch, and stores nothing; the low-level `SmsHistoryReader` applies only the sensitive filter and the `senderFilter` you pass. A `MatchedSignalSink` (or any sink) called directly with `accept` runs no checks of its own, so feed it only signals from the hub or from `readHistory`.

## Concurrency model
- One `Mutex` serializes signal processing: one signal reaches all sinks before the next signal starts. Sinks never run concurrently with each other. Measured overhead with two trivial sinks on JVM: ~15,000 signals/s, so the lock is not the bottleneck; a slow sink delays every later signal by its own duration.
- A sink that calls `submit` again (re-entrancy) does not deadlock: the inner signal is queued on the collector scope and `submit` returns an empty list immediately.
- Cancelling a caller releases the lock (tested).
- SMS broadcasts use `goAsync()` and are bounded by `SmsReceiver.DEADLINE_MS` (8 s). If the sinks are slower the work is cancelled and logged as a timeout (outcome kind only).
- Signals submitted before `initialize` are counted in `droppedCount` and discarded; signals rejected by the gate are counted in `filteredCount`.
- Sink registration: the same instance (`===`) is registered once; a duplicate `addSink` returns an inactive handle whose `close()` is a no-op, and closing a stale handle never removes a newer registration. Note: Kotlin may reuse one instance for a non-capturing lambda, so two identical `addSink { … }` lambdas can count as the same sink.
- A sink that cancels itself (e.g. its own `withTimeout`) is recorded as `FAILED` and later sinks still run; only cancellation of the processing itself (SMS deadline, caller) propagates.
- Initialization (`SignalKit`): `readiness` NOT_INITIALIZED → INITIALIZING → READY / FAILED. The SDK storage sink waits for READY so first-run signals are evaluated with the default rules. The wait budget is one 5 s window from the start of initialization, shared by all signals; signals processed after it expire are logged `NOT_READY_TIMEOUT`. If collection is switched off while a signal waits, storage re-checks the policy and returns `COLLECTION_DISABLED` (logged). An exceeded SMS deadline is reported as `DeadlineExceededException` → `DISPATCH_FAILED`; on FAILED it still processes with whatever rules exist and the failure is logged (`INIT_FAILED`).
- `signals` is lossy by design (buffer 64, `DROP_OLDEST`). Sinks see every delivered signal while the process lives, but they are not a durable queue.

## Dedup
`DedupKeys` builds a versioned key (`v1`) from normalized source, time and content, then hashes it with a `KeyHasher`: SDK storage and `addMatchedSink` use HMAC-SHA256 with a key in Android Keystore (`StoreConfig.keystoreAlias`); a `MatchedSignalSink` uses the hasher it is given (`Sha256Hasher` by default). Keys are comparable only between identical hashers. The collection path (realtime / history / recovery) is **not** part of the key, so the same SMS seen live and later via history import is one event. Amount+time is never used alone to merge events; cross-source (SMS vs. push) matching is domain logic for the host.

## Storage
Room database (internal). Public reads go through `SignalReader`; mutations through `SignalManager`. Schema is versioned with migrations committed under `storage/schemas/`; destructive fallback is not used.
