# Integration — minimal dependency sets

Apps add these artifacts from Maven Central. The same dependency sets are verified in `integration-tests/`, a separate Gradle build inside this repository that resolves the SDK under development **only through Maven Local coordinates** (no source references, no included build; not published).

| # | Use case | Dependency | Pulls Room? | Android? | Verified |
|---|---|---|---|---|---|
| 1 | Rule engine only | `signalkit-rules` | no | no (pure JVM, Kotlin 2.2 consumer) | unit tests |
| 2 | SMS history only | `signalkit-collector` + `READ_SMS` | no | yes | scenario 4 |
| 3 | Realtime SMS only | `signalkit-collector` + receiver | no | yes | library module build |
| 4 | Push only | `signalkit-collector` + listener | no | yes | library module build |
| 5 | Collection + rules | `signalkit-collector` + `signalkit-rules`, your own `SignalSink` calling `RuleEngine` | no | yes | `MyLedgerSink` sample |
| 6 | Collection + your own storage | as 5, sink writes to your DB | no | yes | scenario 7 |
| 7 | Collection + SDK Room storage | `signalkit-collector` + `signalkit-storage` (`SignalStore.create`, `addSink(store)`) or `signalkit` with `useStorage()` | yes | yes | `storage-only` module test; scenarios 6, 8, 9, 14 |
| 8 | SDK storage + your sink | `signalkit` with `useStorage()` + `addSink(...)` | yes | yes | scenarios 7, 8 |

Notes
- `signalkit-rules` keeps `kotlinx-serialization-json` as a runtime-only dependency; you never see serialization types at compile time. Use `RuleJson.encode/decode` for JSON.
- `signalkit-core` depends only on the Kotlin stdlib.
- The `signalkit` umbrella artifact always includes storage (and Room) on the runtime classpath, even if you never call `useStorage()`. Use the individual artifacts if APK size matters.
- `signalkit-testing` is for tests (`testImplementation` / `debugImplementation`), never `implementation`.

## Storage and rule-engine patterns
Compiled examples in `samples/.../Examples.kt` (regions `pattern-1` … `pattern-5`), tested in `UsagePatternsTest`:

| # | Pattern | How | Room |
|---|---|---|---|
| 1 | Only rule matches | `addMatchedSink(rules) { event -> }` | no |
| 2 | Raw sink | `addSink(RawCounterSink())`: every signal that passed the privacy gate | no |
| 3 | Host storage + SDK rule engine | `addMatchedSink(rules) { event -> db.upsert(...) }` (`MatchedSignalSink`) | no |
| 4 | Past SMS, same rules | one `MatchedSignalSink` built with `KeystoreHmacHasher()`: `addSink(sink)` + `readHistory { batch -> batch.forEach { sink.accept(it) } }` | no |
| 5 | SDK Room storage | `useStorage()` + `defaultRules(...)`, `reader.listEvents(...)` | yes |

Rule-only delivery to the host (no Room) is built in via `MatchedSignalSink` / `addMatchedSink`. To restrict to push only, give the rule `SourceFilter(sourceTypes = setOf(SourceType.PUSH))`.

## Collector only (no `SignalKit` entry point)
```kotlin
SignalCollector.initialize(CollectorSettings(context))
SignalCollector.addSink(SignalSink { signal -> /* handle */ IngestOutcome.STORED })
```

## Build compatibility
- Consumers: compileSdk ≥ 37, minSdk ≥ 26. Kotlin: verified with AGP 9.5 built-in Kotlin 2.2, Kotlin/JVM 2.2.20 and Kotlin 2.4; older versions are not tested.
- R8: a release build with `minifyEnabled true` and default rules runs all 14 scenarios on a device (rules JSON, Room, coroutines included). The SDK ships no consumer ProGuard rules today; none were needed in that test.

## Keeping an existing component name
Notification access is tied to the component class name. If you migrate from an older package, subclass and keep the old name:
```kotlin
package com.example.legacy
class SignalNotificationListener : io.github.codebywoochan.signalkit.collector.SignalNotificationListener()
```
Declare `com.example.legacy.SignalNotificationListener` in the manifest and pass that class to `notificationAccessSettings`.
