<p align="center"><img src="docs/images/banner.svg" alt="SignalKit SDK — rule-based SMS and notification collection for Android" width="100%"></p>

<p align="center"><b>English</b> · <a href="README_KO.md">한국어</a></p>

<p align="center">
  <a href="https://github.com/codeByWooChan/signalkit-sdk/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/codeByWooChan/signalkit-sdk/actions/workflows/ci.yml/badge.svg?branch=main"></a>
  <a href="https://central.sonatype.com/artifact/io.github.codebywoochan/signalkit"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/io.github.codebywoochan/signalkit"></a>
  <a href="LICENSE"><img alt="License Apache-2.0" src="https://img.shields.io/badge/license-Apache--2.0-2563EB"></a>
  <img alt="Kotlin 2.4 (API 2.2)" src="https://img.shields.io/badge/Kotlin-2.4%20(API%202.2)-7F52FF?logo=kotlin&logoColor=white">
  <img alt="Android minSdk 26" src="https://img.shields.io/badge/Android-minSdk%2026-3DDC84?logo=android&logoColor=white">
</p>

**SignalKit** is an Android library for apps that need structured data from the SMS and notifications a user allows, such as card approvals, bank transfers, deliveries and subscriptions. You register rules; SignalKit passes every message through a privacy gate, evaluates your rules, and, with `addMatchedSink`, hands you **only the matches**: extracted fields, rule id and version, source and time, and a duplicate key, without the message body or title. Lower-level sinks can still receive the full message when you need it ([what your code receives](#what-your-code-receives)). There is no network code, and the library manifest adds no permissions.

> **Status: 0.1.0, available on [Maven Central](https://central.sonatype.com/artifact/io.github.codebywoochan/signalkit).** APIs may still change before 1.0.

```kotlin
class LedgerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SignalKit.initialize(this) {
            // only rule matches arrive: extracted values + metadata, never the message body
            addMatchedSink(listOf(cardApprovalRule())) { event ->
                val m = event.matches.first()
                save(key = event.dedupKey, amount = m.field("amount")?.number, at = event.eventTime)
            }
        }
    }
    private fun save(key: String, amount: Double?, at: Long) { /* your database */ }
}
```

`cardApprovalRule()` is a normal [rule definition](#key-apis); manifest entries and runtime permissions are covered in [Quick start](#quick-start) and [docs/PERMISSIONS.md](docs/PERMISSIONS.md).

## Features
- **Privacy gate before delivery**: realtime and submitted messages pass collection switch → allowed sender/app → sensitive filter (OTP, verification codes, passwords, plus your keywords) before your code sees them. History import applies the allow list and sensitive filter ([details](#which-checks-apply)).
- **Sources**: realtime SMS, app notifications with recovery of those still in the shade, and SMS/MMS inbox history as an explicit user action.
- **Rule engine**: AND/OR/NOT conditions, keywords and time-limited regex, typed field extraction, required fields, versions.
- **Matched results only**: `MatchedSignalSink` / `addMatchedSink` deliver extracted values. It works with any database; no Room required.
- **Optional SDK storage**: Room with Keystore-HMAC duplicate keys, search, paging, retention and processing logs.
- **Status APIs**: permission status, capability report, initialization state.
- `core` and `rules` are pure Kotlin/JVM; the public API is tracked with ABI dumps.

## Built with SignalKit
The [SignalKit app](https://github.com/codeByWooChan/signalkit-app) is a complete Android app on top of this SDK.

<table>
  <tr>
    <td align="center" width="33%"><a href="https://github.com/codeByWooChan/signalkit-app"><img src="docs/screenshots/dashboard.webp" width="240" alt="SignalKit app dashboard with today's counts"></a><br><sub>Dashboard</sub></td>
    <td align="center" width="33%"><a href="https://github.com/codeByWooChan/signalkit-app"><img src="docs/screenshots/events.webp" width="240" alt="Event list with amounts extracted from card, bank, payment and parcel alerts"></a><br><sub>Events with extracted values</sub></td>
    <td align="center" width="33%"><a href="https://github.com/codeByWooChan/signalkit-app"><img src="docs/screenshots/rule-tester-result.webp" width="240" alt="Rule tester showing the privacy checks, the matched rule and the extracted fields"></a><br><sub>Rule tester: checks and extracted fields</sub></td>
  </tr>
</table>

<sub>Real Compose UI rendered with synthetic demo data.</sub>

## Installation
Requirements: minSdk 26; compileSdk 37 or newer (the AARs declare `minCompileSdk` 37); JDK 17 to build. The SDK is compiled with Kotlin 2.4 and targets Kotlin API/language 2.2. Consumers on Kotlin 2.2 and 2.4 are verified; older versions are not tested.

```kotlin
// settings.gradle.kts (project root)
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

```kotlin
// app/build.gradle.kts (your app module)
dependencies {
    implementation("io.github.codebywoochan:signalkit:0.1.0")
}
```

The repositories go in the project's `settings.gradle.kts`, the dependency in the module that uses the SDK (usually `app/build.gradle.kts`). `signalkit` brings the collector, rules and storage modules; to pick single modules see [Module selection](#module-selection).

### Building from source
For working on the SDK itself, or trying unreleased changes from `main`: publish your build to Maven Local and let Gradle take only the SignalKit group from there.

```bash
git clone https://github.com/codeByWooChan/signalkit-sdk.git
cd signalkit-sdk
./gradlew publishToMavenLocal        # JDK 17, Android SDK platform 37; uses the version in gradle.properties
```

```kotlin
// settings.gradle.kts: before google() and mavenCentral()
exclusiveContent {
    forRepository { mavenLocal() }
    filter { includeGroup("io.github.codebywoochan") }
}
```
To build a specific release, clone its tag (for example `git clone --branch v0.1.0 …`).

## Quick start
1. **Manifest**: declare only what you use.

```xml
<uses-permission android:name="android.permission.RECEIVE_SMS" />
<application>
    <receiver android:name="io.github.codebywoochan.signalkit.collector.SmsReceiver"
        android:exported="true" android:permission="android.permission.BROADCAST_SMS">
        <intent-filter><action android:name="android.provider.Telephony.SMS_RECEIVED" /></intent-filter>
    </receiver>
</application>
```

```xml
<service android:name="io.github.codebywoochan.signalkit.collector.SignalNotificationListener"
    android:exported="false" android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE">
    <intent-filter><action android:name="android.service.notification.NotificationListenerService" /></intent-filter>
</service>
```

2. **Initialize** in `Application.onCreate` and receive matches:

```kotlin
class MyApp : Application() {
    val ledger: MutableList<String> = Collections.synchronizedList(mutableListOf())   // your own store in a real app

    override fun onCreate() {
        super.onCreate()
        SignalKit.initialize(this) {
            addMatchedSink(listOf(cardApprovalRule())) { event ->
                event.matches.forEach { m -> ledger += "${m.ruleName}: ${m.field("amount")?.text}" }
            }
        }
    }
}

fun allowSources(kit: SignalKit = SignalKit.get()) {
    val settings = kit.settings ?: return                  // null if you supply your own SourcePolicy
    settings.setSenderAllowed("1588-0000", true)           // SMS sender to collect
    settings.setPackageAllowed("com.example.pay", true)    // app whose notifications to collect
    kit.setCollectionEnabled(true)
}
```

3. **Permissions and sources.** Request `RECEIVE_SMS` and open notification access from your UI; the SDK only reports status (`kit.missingPermissions(...)`, `kit.capabilities()`). Then call `allowSources()` with the senders and apps the user chose.

Every Kotlin block in this README is compiled in [`ReadmeSnippets.kt`](samples/src/main/kotlin/io/github/codebywoochan/signalkit/samples/readme/ReadmeSnippets.kt). More: [docs/API.md](docs/API.md).

## Architecture
<p align="center"><img src="docs/images/architecture.svg" alt="Signals from SMS, notifications and submit pass one privacy gate, then go to a raw sink, MatchedSignalSink or SDK storage; history import reuses the same sink" width="100%"></p>

<details><summary><b>Module dependencies</b></summary>

```mermaid
flowchart LR
  signalkit["signalkit (AAR)<br/>entry point"] --> collector["collector (AAR)"]
  signalkit --> rules["rules (JVM)"]
  signalkit --> storage["storage (AAR, Room)"]
  storage --> rules
  storage --> core["core (JVM)"]
  collector --> core
  rules --> core
  testing["testing (tests only)"] -.-> storage
```
`collector` and `storage` never depend on each other; `core` and `rules` have no Android dependency.
</details>

<details><summary><b>Collection and privacy gate</b></summary>

```mermaid
flowchart TD
  A["SMS_RECEIVED · notification · submit()"] --> B{"Collection on?<br/>source switch on?"}
  B -- no --> X1["COLLECTION_DISABLED"]
  B -- yes --> C{"Allowed sender / app?"}
  C -- no --> X2["NOT_ALLOWED"]
  C -- yes --> D{"Sensitive?<br/>OTP · codes · passwords"}
  D -- yes --> X3["FILTERED_SENSITIVE"]
  D -- no --> E["Sinks, in registration order"]
  E --> F["signals (SharedFlow, UI)"]
```
</details>

<details><summary><b>Rule engine</b></summary>

```mermaid
flowchart LR
  I["RawSignal → RuleInput"] --> S{"Source filter<br/>SMS/PUSH · senders · apps"}
  S --> C{"Condition tree<br/>AND / OR / NOT"}
  C --> F["Field extraction<br/>regex · keyword map · types"]
  F --> Q{"Required fields present?"}
  Q -- yes --> M["MatchedRule<br/>id · version · fields"]
  Q -- no --> N["REQUIRED_FIELD_MISSING"]
```
</details>

<details><summary><b>SDK storage or your own storage</b></summary>

```mermaid
flowchart TD
  Q{"Need search or<br/>diagnostics screens?"} -- yes --> SDK["useStorage()<br/>SDK Room storage"]
  Q -- no --> H{"Your own database?"}
  H -- yes --> MS["addMatchedSink / MatchedSignalSink<br/>→ your DAO (UNIQUE dedupKey)"]
  H -- no --> RAW["Raw SignalSink or signals"]
```
</details>

<details><summary><b>Realtime events and history</b></summary>

```mermaid
flowchart LR
  RT["Realtime SMS / push"] --> G["Privacy gate"] --> SINK["MatchedSignalSink<br/>(same rules)"]
  HI["readHistory()<br/>allow-list + sensitive filter"] --> SINK
  SINK --> DB[("Your DB<br/>UNIQUE dedupKey")]
```
</details>

More: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Key APIs
| Need | API |
|---|---|
| Start | `SignalKit.initialize(context) { … }`, `readiness`, `awaitReady()` |
| Only rule matches | `addMatchedSink(rules) { event -> }`, `MatchedSignalSink`, `MatchedEvent`, `MatchedRule` |
| Every gated signal | `addSink(SignalSink)`, `signals` (SharedFlow, may drop) |
| Sources and switches | `settings.setSenderAllowed`, `setPackageAllowed`, `setCollectionEnabled` |
| Permissions | `permissionStatus()`, `missingPermissions(…)`, `capabilities()` |
| History | `readHistory(from, to) { batch -> }` → `HistoryReadResult` |
| Rules | `Rule`, `RuleDefinition`, `RuleEngine`, `RuleValidator`, `RuleJson` |
| SDK storage | `useStorage()`, `defaultRules(…)`, `reader.listEvents(EventFilter)`, `manager` |

<details open><summary><b>Rule definition</b></summary>

```kotlin
fun cardApprovalRule(): Rule = Rule(
    id = 1, name = "card-approval",
    definition = RuleDefinition(
        sources = SourceFilter(sourceTypes = setOf(SourceType.SMS, SourceType.PUSH)),
        condition = ConditionGroup(GroupOperator.AND, listOf(
            MatchCondition(value = "APPROVED"),
            MatchCondition(value = "AD", negate = true),          // exclude ads
        )),
        fields = listOf(
            FieldSpec("amount", FieldType.INTEGER, pattern = "([0-9][0-9,]*)\\s*KRW", required = true),
            FieldSpec("merchant", pattern = "at ([A-Za-z]+)"),
        ),
    ),
)

fun previewAmount(text: String): Long? = RuleEngine()
    .evaluateRule(RuleInput(SourceType.SMS, "15880000", null, null, text, System.currentTimeMillis()), cardApprovalRule())
    .fields.firstOrNull { it.name == "amount" }?.number?.toLong()
```

Rules are data: store them, version them, validate with `RuleValidator`. A rule with no condition and no sender/app restriction is rejected.
</details>

<details><summary><b>MatchedSignalSink into your own database</b></summary>

```kotlin
interface LedgerDao { suspend fun upsert(row: LedgerRow) }   // e.g. a Room @Dao with @Insert(onConflict = IGNORE)
data class LedgerRow(val key: String, val rule: String, val amount: Long?, val at: Long, val path: String)

// One sink for realtime and history. KeystoreHmacHasher() uses the same key as addMatchedSink and SDK storage.
fun ledgerSink(dao: LedgerDao): MatchedSignalSink = MatchedSignalSink(listOf(cardApprovalRule()), KeystoreHmacHasher()) { event ->
    event.matches.forEach { m ->
        dao.upsert(LedgerRow(
            key = "${event.dedupKey}#${m.ruleId}",             // UNIQUE: same source message → one row
            rule = m.ruleName,
            amount = m.field("amount")?.number?.toLong(),
            at = event.eventTime,
            path = event.path.name,
        ))
    }
}

fun registerLedger(dao: LedgerDao): MatchedSignalSink = ledgerSink(dao).also { SignalKit.get().addSink(it) }
```

| `MatchedEvent` | Meaning |
|---|---|
| `matches` | one `MatchedRule` per matched rule: `ruleId`, `ruleName`, `ruleVersion`, `fields`, `field(name)` |
| `eventTime`, `receivedAt`, `path`, `sourceType` | when and how it arrived (realtime, history, recovery) |
| `sender` / `sourcePackage`, `applicationName` | the source |
| `dedupKey` | identifies the **source message** on this device; same value for realtime, history and recovery when the same `KeyHasher` is used |

**Duplicates.** Make `dedupKey` (+ `ruleId`) UNIQUE and a re-delivered source message is stored once. Build the sink with `KeystoreHmacHasher()` and reuse the same instance for history, as above: a `MatchedSignalSink` created without a hasher uses unkeyed `Sha256Hasher`, whose keys never match those of `addMatchedSink` or SDK storage. See [Duplicate keys](#duplicate-keys).
</details>

<details><summary><b>Past SMS with the same rules</b></summary>

```kotlin
suspend fun importLastMonth(sink: MatchedSignalSink): HistoryReadResult {
    val to = System.currentTimeMillis()
    // pass the sink registered for realtime: same rules, same dedupKey. Runs even if realtime collection is off.
    return SignalKit.get().readHistory(to - 30 * 86_400_000L, to) { batch -> batch.forEach { sink.accept(it) } }
}
```

Reads the default SMS app's **inbox** (SMS and MMS text parts) through the public provider. Only senders allowed by the active policy are read, and sensitive messages are skipped. The realtime collection switch is not checked, because the user starts the import, and nothing is stored by the call itself. RCS chats and sent messages are not included. Needs `READ_SMS`.
</details>

<details><summary><b>SMS and notification status helpers</b></summary>

```kotlin
fun smsReady(kit: SignalKit): Boolean = kit.missingPermissions(Feature.SMS_REALTIME).isEmpty()
```

```kotlin
fun openNotificationAccess(context: Context) {
    // pass the listener class you declared in your manifest
    context.startActivity(CollectorPermissions.notificationAccessSettings(context, SignalNotificationListener::class.java))
}
```
</details>

<details><summary><b>Raw sink and SDK storage</b></summary>

```kotlin
class CountingSink : SignalSink {
    @Volatile var count: Int = 0
    override suspend fun accept(signal: RawSignal): IngestOutcome {
        count++                                              // never log signal.body
        return IngestOutcome.STORED
    }
}
```

```kotlin
fun setupSdkStorage(app: Application) {
    SignalKit.initialize(app) {
        useStorage()                                         // Room: rules, dedup, search, retention
        defaultRules(cardApprovalRule())                     // created once, by name
    }
}

suspend fun bigApprovals(): List<StoredEvent> {
    val kit = SignalKit.get()
    kit.awaitReady()                                         // READY or FAILED
    return kit.reader?.listEvents(EventFilter(fieldName = "amount", minNumber = 50_000.0), limit = 50).orEmpty()
}
```
</details>

## What your code receives

| You use | Message body and title | What else |
|---|---|---|
| `addMatchedSink` / `MatchedSignalSink` | not included | rule id, name and version, **extracted fields**, sender or package, app name, times, `dedupKey` |
| `addSink(SignalSink)` | **included** (`RawSignal`) | everything the collector read |
| `signals` (SharedFlow) | **included** (`RawSignal`) | same as a raw sink; may drop events |
| `readHistory { batch -> }` | **included** (`RawSignal`) | pass the batch to a sink; nothing is stored by the call |
| `useStorage()` | not stored by default | metadata and extracted fields; a masked body only for rules set to `MASKED` |

### Which checks apply
| Path | Collection and source switch | Allow list | Sensitive filter | Stores |
|---|---|---|---|---|
| Realtime SMS, realtime notifications, notification recovery | yes | yes | yes | only through your sinks or SDK storage |
| `kit.submit(signal)` | yes | yes | yes | same |
| `kit.readHistory(...)` | **no** (user-started import) | yes | yes | no |
| `kit.historyReader().read(..., senderFilter)` | no | **your `senderFilter`** | yes | no |
| `store.accept(signal)` called directly | yes; skipped with `RunOptions(explicitUserAction = true)` | yes | yes | yes, if a rule stores |
| `MatchedSignalSink.accept(signal)` called directly | no | no | no | no (your `onMatched`) |

The first two rows go through the collection hub (`SignalCollector`); registered sinks and `signals` see only signals that passed it. Anything you pass to a sink yourself is checked only as far as the table says: filter it first, or take it from `readHistory`.

### Duplicate keys
- `dedupKey` identifies one source message on this device: an SMS by sender, sent time (seconds) and body; a notification by package, notification key, post time and content. The realtime and history copies of one SMS get the same key, and so do a notification and its recovery while it is still shown.
- Keys match only when they come from the same `KeyHasher`. `addMatchedSink` and SDK storage use a Keystore HMAC (`KeystoreHmacHasher`, alias `signalkit_dedup_hmac_v1` unless you set `StoreConfig.keystoreAlias`). `MatchedSignalSink(...)` without a hasher uses unkeyed `Sha256Hasher`, which suits JVM code and tests. In an Android app, build one sink with `KeystoreHmacHasher()` and use it for both realtime and history ([example](#key-apis)).
- The Keystore key is removed with the app's data (uninstall or clear data). Keys kept elsewhere, such as a restored backup of your own database, will not match new keys.
- The SMS and the app notification for the same purchase are two source messages with different keys. Merging them into one transaction is up to your app.

- **Extracted fields are message text.** A field holds whatever its pattern captures, such as a merchant name. The engine rejects a regex field that is longer than 120 characters or covers 80% or more of a message of 30+ characters, but short messages and partial captures are stored as captured. Extract only what you need.
- **Sensitive filter.** Keyword-based: built-in Korean and English OTP, verification-code and password patterns. It checks title and body on the paths in the table above, and body text in history import. It lowers the risk but does not recognize every one-time code. Extra keywords can be set with `manager.setSensitiveKeywords` (SDK storage) or a detector passed to `SignalCollector.initialize`; `SignalKit.initialize` without storage uses the built-in list only.
- **Your own database** decides retention, encryption and backup. SDK storage is a Room database in app-private storage; it is not encrypted by the SDK, so exclude it from backups if that matters for your app ([docs/STORAGE.md](docs/STORAGE.md)).
- **Delivery and loss.** Sinks run once per signal, one at a time, while the process is alive. There is no retry or persistent queue: if a sink throws, the signal is recorded as `FAILED` for that sink and the other sinks still run; if the process dies first, the signal is lost. `signals` (buffer 64) may drop events under load, so use it for UI.
- **Gaps.** Nothing is collected while the app cannot run (force-stopped, restricted by battery management, or before the user unlocks the device after a reboot). SMS gaps can be filled with `readHistory`; notifications are recovered only if they are still in the notification shade when the listener reconnects.

Full reference: [docs/API.md](docs/API.md).

## Module selection
| Use case | Dependency | Room in APK | Android |
|---|---|---|---|
| Rule engine only | `signalkit-rules` | no | no (JVM) |
| Collection only | `signalkit-collector` | no | yes |
| Collection + rules → your code / DB | `signalkit-collector` + `signalkit-rules` (`MatchedSignalSink`) | no | yes |
| Collection + SDK storage | `signalkit-collector` + `signalkit-storage` | yes | yes |
| Everything (`SignalKit.initialize`, `addMatchedSink`) | `signalkit` | yes | yes |

The umbrella `signalkit` artifact always brings Room, even if you never call `useStorage()`.

Single modules use the same version:

```kotlin
dependencies {
    implementation("io.github.codebywoochan:signalkit-core:0.1.0")        // model, normalization, dedup keys (JVM)
    implementation("io.github.codebywoochan:signalkit-rules:0.1.0")       // rule engine, MatchedSignalSink (JVM)
    implementation("io.github.codebywoochan:signalkit-collector:0.1.0")   // SMS receiver, notification listener, history
    implementation("io.github.codebywoochan:signalkit-storage:0.1.0")     // optional Room storage
    testImplementation("io.github.codebywoochan:signalkit-testing:0.1.0") // test helpers only, never in production
}
```

## Permissions and privacy
Declare only what the features you use need.

| Feature | Declare | User grants |
|---|---|---|
| Rule engine, SDK storage, `submit()` | nothing | nothing |
| Realtime SMS | `RECEIVE_SMS` + `SmsReceiver` | `RECEIVE_SMS` |
| SMS/MMS history | `READ_SMS` | `READ_SMS` |
| Notifications | `SignalNotificationListener` service | notification access |
| Battery exemption dialog (optional) | `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | system dialog |

- The SDK adds **no permissions**, requests none, and has no `INTERNET` permission, analytics or network code.
- Only explicitly allowed sources are processed. Disabled collection and non-allowed sources are dropped before your code runs.
- The sensitive filter is keyword-based and not exhaustive ([above](#what-your-code-receives)); review your rules with real message formats.
- The SDK does not write bodies, titles or senders to logs or exception messages.
- Duplicate keys are HMAC-SHA256 with a key in Android Keystore (`addMatchedSink` default and SDK storage).
- Security reports: [SECURITY.md](SECURITY.md). Details: [docs/PERMISSIONS.md](docs/PERMISSIONS.md).

## Performance
Measured with **synthetic data**. These numbers describe SDK overhead, not how often real financial alerts arrive (a few per day).

| Environment | Measurement | Result |
|---|---|---|
| Samsung Galaxy, Android 17, debug build, Keystore HMAC (same ingest pipeline, before the SDK was split into its own repository) | ingest, 1,000 events / 10 rules | mean 16.2 ms, p95 25.8 ms (≈ 62/s) |
| same | ingest, 1,000 events / 100 rules | mean 29.0 ms, p95 40.5 ms |
| same | first 100 of 100,000 stored events (keyword / amount range) | 45.4 ms / 29.0 ms |
| JVM (Robolectric, macOS), SHA-256 | collector hub, 2 trivial sinks | ≈ 15,000 signals/s |

Reproduce: `./gradlew :testing:testDebugUnitTest -Dbench=true`.

## Platform limitations
- **RCS / chat messages** and long MMS do not raise `SMS_RECEIVED` and RCS is not in the public SMS provider. They can be collected only through the messaging app's notifications, as far as the notification shows them: text may be shortened, and muted chats are not delivered. Vendor-private providers are not used.
- **Android 15+** redacts notifications that contain a one-time code for notification listeners that are not trusted (for example, not a companion device app).
- **Android 17**: apps targeting API 37 or higher do not receive SMS containing a one-time code, by broadcast or provider query, until three hours after it arrives; WebOTP-format messages are held for all apps. The default SMS app and some companion apps are exempt.
- **Restricted settings** (Android 13+) can block SMS and notification access for sideloaded apps.
- Vendor battery management and force-stop pause collection; notifications dismissed while the listener was disconnected cannot be recovered.

More: [docs/LIMITATIONS.md](docs/LIMITATIONS.md).

## Roadmap
- Stable reason codes for capability and validation messages, so apps can localize them without matching English text
- New features only when real projects need them

## Contributing
See [CONTRIBUTING.md](CONTRIBUTING.md). Synthetic data only (`1588-0000`, `010-0000-0000`, `com.example.*`). `./gradlew build` for the SDK; `integration-tests/` checks consumer usage against Maven Local. Docs: [API](docs/API.md) · [Rule examples](docs/RULE_EXAMPLES.md) · [Storage](docs/STORAGE.md) · [Integration](docs/INTEGRATION.md) · [Changelog](CHANGELOG.md)

## License
Copyright 2026 codebywoochan. Licensed under the [Apache License, Version 2.0](LICENSE).
