<p align="center"><img src="docs/images/banner.svg" alt="SignalKit SDK — 규칙 기반 Android 문자·알림 수집 라이브러리" width="100%"></p>

<p align="center"><a href="README.md">English</a> · <b>한국어</b></p>

<p align="center">
  <a href="https://github.com/codeByWooChan/signalkit-sdk/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/codeByWooChan/signalkit-sdk/actions/workflows/ci.yml/badge.svg?branch=main"></a>
  <a href="https://central.sonatype.com/artifact/io.github.codebywoochan/signalkit"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/io.github.codebywoochan/signalkit"></a>
  <a href="LICENSE"><img alt="License Apache-2.0" src="https://img.shields.io/badge/license-Apache--2.0-2563EB"></a>
  <img alt="Kotlin 2.4 (API 2.2)" src="https://img.shields.io/badge/Kotlin-2.4%20(API%202.2)-7F52FF?logo=kotlin&logoColor=white">
  <img alt="Android minSdk 26" src="https://img.shields.io/badge/Android-minSdk%2026-3DDC84?logo=android&logoColor=white">
</p>

**SignalKit** 은 사용자가 허용한 문자와 알림에서 구조화된 데이터가 필요한 앱을 위한 Android 라이브러리입니다. 카드 승인, 계좌 입출금, 택배, 구독 알림 같은 경우입니다.
- 앱이 규칙을 등록하면, SignalKit 은 모든 메시지를 개인정보 검사에 통과시킨 뒤 규칙을 평가합니다.
- `addMatchedSink` 를 쓰면 **일치한 결과만** 받습니다: 추출값, 규칙 ID·버전, 출처와 시각, 중복 키. 본문과 제목은 들어 있지 않습니다. 필요하면 더 낮은 수준의 sink 로 원문 전체를 받을 수도 있습니다([앱 코드가 받는 내용](#앱-코드가-받는-내용)).
- 네트워크 코드가 없고, 라이브러리 Manifest 는 권한을 추가하지 않습니다.

> **상태: 0.1.0, [Maven Central](https://central.sonatype.com/artifact/io.github.codebywoochan/signalkit) 에서 설치할 수 있습니다.** 1.0 전까지 API 가 바뀔 수 있습니다.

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

`cardApprovalRule()` 은 일반 [규칙 정의](#주요-api)입니다. Manifest 와 런타임 권한은 [빠른 시작](#빠른-시작)과 [docs/PERMISSIONS.md](docs/PERMISSIONS.md)에 있습니다.

## 주요 기능
- **전달 전 개인정보 검사:** 실시간 수집과 `submit()` 으로 들어온 메시지는 수집 스위치 → 허용 번호·앱 → 민감정보(OTP·인증번호·비밀번호·사용자 키워드) 순서로 검사한 뒤에만 앱 코드에 전달됩니다. 과거 문자 가져오기는 허용 목록과 민감정보 필터를 적용합니다([자세히](#적용되는-검사)).
- **수집 출처:** 실시간 SMS, 앱 알림(알림창에 남은 알림 복구 포함), 사용자가 직접 실행하는 SMS·MMS 받은편지함 조회
- **규칙 엔진:** AND/OR/NOT 조건, 키워드·시간 제한 정규식, 형식 있는 필드 추출, 필수 필드, 버전
- **일치 결과만 받기:** `MatchedSignalSink`·`addMatchedSink` 가 추출값을 넘깁니다. 어떤 DB 와도 쓸 수 있고 Room 은 필요 없습니다.
- **선택 SDK 저장소:** Room(Keystore HMAC 중복 키), 검색, 페이징, 보관 기간, 처리 로그
- **상태 API:** 권한 상태, 기능별 지원 상태, 초기화 상태
- `core`·`rules` 는 순수 Kotlin/JVM 이고, 공개 API 는 ABI 덤프로 관리합니다.

## SignalKit 으로 만든 앱
[SignalKit 앱](https://github.com/codeByWooChan/signalkit-app)은 이 SDK 로 만든 Android 앱입니다.

<table>
  <tr>
    <td align="center" width="33%"><a href="https://github.com/codeByWooChan/signalkit-app"><img src="docs/screenshots/dashboard.webp" width="240" alt="SignalKit 앱 대시보드와 오늘 건수"></a><br><sub>대시보드</sub></td>
    <td align="center" width="33%"><a href="https://github.com/codeByWooChan/signalkit-app"><img src="docs/screenshots/events.webp" width="240" alt="카드·은행·간편결제·택배 알림에서 추출한 금액이 보이는 이벤트 목록"></a><br><sub>추출값이 보이는 이벤트</sub></td>
    <td align="center" width="33%"><a href="https://github.com/codeByWooChan/signalkit-app"><img src="docs/screenshots/rule-tester-result.webp" width="240" alt="개인정보 검사 단계, 일치한 규칙, 추출값을 보여 주는 규칙 테스트"></a><br><sub>규칙 테스트: 검사 단계와 추출값</sub></td>
  </tr>
</table>

<sub>실제 Compose UI 를 가상 데이터로 렌더링한 화면입니다.</sub>

## 설치
요구사항:
- minSdk 26
- compileSdk 37 이상(AAR 의 `minCompileSdk` 가 37)
- 빌드는 JDK 17
- Kotlin: SDK 는 Kotlin 2.4 로 빌드하며 Kotlin API/언어 2.2 를 목표로 합니다. Kotlin 2.2·2.4 로 쓰는 경우를 확인했고, 그 이전 버전은 검증하지 않았습니다.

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

저장소 설정은 프로젝트 루트의 `settings.gradle.kts` 에, 의존성은 SDK 를 쓰는 모듈(보통 `app/build.gradle.kts`)에 넣습니다. `signalkit` 은 collector·rules·storage 모듈을 함께 가져옵니다. 개별 모듈은 [모듈 선택](#모듈-선택)을 보세요.

### 소스에서 빌드
SDK 자체를 수정하거나 `main` 의 미출시 변경을 써 보려면, 빌드 결과를 Maven Local 에 배포하고 SignalKit 그룹만 그곳에서 받도록 설정합니다.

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
특정 릴리스를 빌드하려면 해당 태그를 clone 합니다(예: `git clone --branch v0.1.0 …`).

## 빠른 시작
1. **Manifest:** 쓰는 것만 선언합니다.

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

2. **초기화:** `Application.onCreate` 에서 초기화하고 일치 결과를 받습니다.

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

3. **권한과 수집 출처**
   - `RECEIVE_SMS` 요청과 알림 접근 설정 화면 열기는 앱 화면에서 합니다. SDK 는 상태만 알려 줍니다(`kit.missingPermissions(...)`, `kit.capabilities()`).
   - 그다음 사용자가 고른 번호·앱으로 `allowSources()` 를 호출합니다.

이 README 의 Kotlin 코드는 모두 [`ReadmeSnippets.kt`](samples/src/main/kotlin/io/github/codebywoochan/signalkit/samples/readme/ReadmeSnippets.kt) 에서 컴파일됩니다. 자세히: [docs/API.md](docs/API.md)

## 아키텍처
<p align="center"><img src="docs/images/architecture.svg" alt="문자·알림·submit 신호가 하나의 개인정보 검사를 지난 뒤 raw sink, MatchedSignalSink, SDK 저장소로 가고, 과거 문자도 같은 sink 를 사용" width="100%"></p>

<details><summary><b>모듈 의존성</b></summary>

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
`collector` 와 `storage` 는 서로 의존하지 않고, `core`·`rules` 는 Android 의존성이 없습니다.
</details>

<details><summary><b>수집과 개인정보 검사</b></summary>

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

<details><summary><b>규칙 엔진</b></summary>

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

<details><summary><b>SDK 저장소와 자체 저장소</b></summary>

```mermaid
flowchart TD
  Q{"Need search or<br/>diagnostics screens?"} -- yes --> SDK["useStorage()<br/>SDK Room storage"]
  Q -- no --> H{"Your own database?"}
  H -- yes --> MS["addMatchedSink / MatchedSignalSink<br/>→ your DAO (UNIQUE dedupKey)"]
  H -- no --> RAW["Raw SignalSink or signals"]
```
</details>

<details><summary><b>실시간 이벤트와 과거 문자</b></summary>

```mermaid
flowchart LR
  RT["Realtime SMS / push"] --> G["Privacy gate"] --> SINK["MatchedSignalSink<br/>(same rules)"]
  HI["readHistory()<br/>allow-list + sensitive filter"] --> SINK
  SINK --> DB[("Your DB<br/>UNIQUE dedupKey")]
```
</details>

자세히: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)

## 주요 API
| 필요 | API |
|---|---|
| 시작 | `SignalKit.initialize(context) { … }`, `readiness`, `awaitReady()` |
| 규칙 일치 결과만 | `addMatchedSink(rules) { event -> }`, `MatchedSignalSink`, `MatchedEvent`, `MatchedRule` |
| 검사를 통과한 모든 신호 | `addSink(SignalSink)`, `signals`(SharedFlow, 유실 가능) |
| 출처·스위치 | `settings.setSenderAllowed`, `setPackageAllowed`, `setCollectionEnabled` |
| 권한 | `permissionStatus()`, `missingPermissions(…)`, `capabilities()` |
| 과거 문자 | `readHistory(from, to) { batch -> }` → `HistoryReadResult` |
| 규칙 | `Rule`, `RuleDefinition`, `RuleEngine`, `RuleValidator`, `RuleJson` |
| SDK 저장소 | `useStorage()`, `defaultRules(…)`, `reader.listEvents(EventFilter)`, `manager` |

<details open><summary><b>규칙 정의</b></summary>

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

규칙은 데이터입니다. 저장·버전 관리하고 `RuleValidator` 로 검증합니다. 조건도 없고 번호·앱 지정도 없는 규칙은 거부됩니다.
</details>

<details><summary><b>MatchedSignalSink 로 자체 DB 에 저장</b></summary>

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

| `MatchedEvent` | 의미 |
|---|---|
| `matches` | 일치한 규칙마다 `MatchedRule` 하나: `ruleId`, `ruleName`, `ruleVersion`, `fields`, `field(name)` |
| `eventTime`, `receivedAt`, `path`, `sourceType` | 언제·어떤 경로로 왔는지(실시간·과거·복구) |
| `sender` / `sourcePackage`, `applicationName` | 출처 |
| `dedupKey` | 이 기기에서 **같은 원본 메시지**를 식별. 같은 `KeyHasher` 를 쓰면 실시간·과거·복구에서 같은 값 |

**중복:** `dedupKey`(+`ruleId`)를 UNIQUE 로 두면 다시 온 같은 원본은 한 번만 저장됩니다. 위처럼 sink 를 `KeystoreHmacHasher()` 로 만들고 과거 문자에도 같은 인스턴스를 쓰세요. 해시를 지정하지 않은 `MatchedSignalSink` 는 키 없는 `Sha256Hasher` 를 써서 `addMatchedSink`·SDK 저장소와 키가 맞지 않습니다. [중복 키](#중복-키) 참고.
</details>

<details><summary><b>과거 문자에 같은 규칙 적용</b></summary>

```kotlin
suspend fun importLastMonth(sink: MatchedSignalSink): HistoryReadResult {
    val to = System.currentTimeMillis()
    // pass the sink registered for realtime: same rules, same dedupKey. Runs even if realtime collection is off.
    return SignalKit.get().readHistory(to - 30 * 86_400_000L, to) { batch -> batch.forEach { sink.accept(it) } }
}
```

기본 문자 앱의 **받은편지함**(SMS 와 MMS 텍스트 부분)을 공개 Provider 로 읽습니다. 현재 정책이 허용한 번호만 읽고 민감 문자는 건너뜁니다. 사용자가 직접 실행하는 가져오기이므로 실시간 수집 스위치는 확인하지 않고, 이 호출 자체는 아무것도 저장하지 않습니다. RCS 채팅과 보낸 문자는 포함하지 않습니다. `READ_SMS` 가 필요합니다.
</details>

<details><summary><b>SMS·알림 상태 도우미</b></summary>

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

<details><summary><b>Raw sink 와 SDK 저장소</b></summary>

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

## 앱 코드가 받는 내용

| 사용하는 API | 본문·제목 | 그 밖의 내용 |
|---|---|---|
| `addMatchedSink` / `MatchedSignalSink` | 없음 | 규칙 ID·이름·버전, **추출 필드**, 발신번호 또는 패키지, 앱 이름, 시각, `dedupKey` |
| `addSink(SignalSink)` | **포함**(`RawSignal`) | 수집기가 읽은 전체 |
| `signals`(SharedFlow) | **포함**(`RawSignal`) | raw sink 와 같음, 유실 가능 |
| `readHistory { batch -> }` | **포함**(`RawSignal`) | 받은 묶음을 sink 에 넘김, 이 호출 자체는 아무것도 저장하지 않음 |
| `useStorage()` | 기본적으로 저장 안 함 | 메타데이터와 추출 필드, `MASKED` 규칙만 가린 본문 |

### 적용되는 검사
| 경로 | 수집·출처 스위치 | 허용 목록 | 민감정보 필터 | 저장 |
|---|---|---|---|---|
| 실시간 SMS, 실시간 알림, 알림 복구 | 적용 | 적용 | 적용 | 앱의 sink 나 SDK 저장소를 통해서만 |
| `kit.submit(signal)` | 적용 | 적용 | 적용 | 같음 |
| `kit.readHistory(...)` | **미적용**(사용자가 직접 실행) | 적용 | 적용 | 안 함 |
| `kit.historyReader().read(..., senderFilter)` | 미적용 | **호출자의 `senderFilter`** | 적용 | 안 함 |
| `store.accept(signal)` 직접 호출 | 적용, `RunOptions(explicitUserAction = true)` 면 생략 | 적용 | 적용 | 저장하는 규칙이 있으면 저장 |
| `MatchedSignalSink.accept(signal)` 직접 호출 | 미적용 | 미적용 | 미적용 | 안 함(`onMatched` 로 전달) |

앞의 두 줄은 수집 허브(`SignalCollector`)를 거치며, 등록된 sink 와 `signals` 는 이 검사를 통과한 신호만 받습니다. sink 에 직접 넘기는 신호는 표에 적힌 만큼만 검사되므로, 먼저 거르거나 `readHistory` 로 받은 것을 넘기세요.

### 중복 키
- `dedupKey` 는 이 기기에서 원본 메시지 하나를 식별합니다. SMS 는 발신번호·보낸 시각(초)·본문, 알림은 패키지·알림 키·게시 시각·내용으로 만듭니다. 같은 SMS 의 실시간·과거 사본은 같은 키이고, 알림과 아직 표시 중인 그 알림의 복구도 같은 키입니다.
- 같은 `KeyHasher` 로 만든 키끼리만 일치합니다. `addMatchedSink` 와 SDK 저장소는 Keystore HMAC(`KeystoreHmacHasher`, `StoreConfig.keystoreAlias` 를 바꾸지 않으면 alias `signalkit_dedup_hmac_v1`)을 씁니다. 해시를 지정하지 않은 `MatchedSignalSink(...)` 는 키 없는 `Sha256Hasher` 를 쓰며, JVM 코드와 테스트용입니다. Android 앱에서는 sink 하나를 `KeystoreHmacHasher()` 로 만들어 실시간과 과거 문자에 함께 쓰세요([예제](#주요-api)).
- Keystore 키는 앱 데이터와 함께 지워집니다(앱 삭제, 데이터 초기화). 자체 DB 백업을 복원하는 등 다른 곳에 남은 키는 새 키와 맞지 않습니다.
- 같은 결제의 SMS 와 앱 알림은 서로 다른 원본이라 키가 다릅니다. 하나의 거래로 합치는 것은 앱이 할 일입니다.

- **추출 필드는 원문 일부입니다.** 필드에는 패턴이 잡은 문자열(예: 가맹점 이름)이 그대로 들어갑니다. 120자를 넘거나, 30자 이상 메시지의 80% 이상을 잡는 정규식 필드는 거부하지만, 짧은 메시지나 일부만 잡은 값은 그대로 저장됩니다. 필요한 값만 추출하세요.
- **민감정보 필터**는 키워드 기반입니다(한국어·영어 OTP·인증번호·비밀번호 패턴 기본 제공). 위 표의 경로에서는 제목과 본문을, 과거 문자 가져오기는 본문을 검사합니다. 위험을 줄이지만 모든 일회용 코드를 알아보지는 못합니다. 추가 키워드는 `manager.setSensitiveKeywords`(SDK 저장소 사용 시)나 `SignalCollector.initialize` 에 넘기는 detector 로 설정합니다. 저장소 없이 `SignalKit.initialize` 만 쓰면 기본 목록만 적용됩니다.
- **자체 DB** 의 보관 기간·암호화·백업은 앱이 정합니다. SDK 저장소는 앱 전용 저장공간의 Room DB 이며 SDK 가 암호화하지 않습니다. 필요하면 백업에서 제외하세요([docs/STORAGE.md](docs/STORAGE.md)).
- **전달과 유실:** sink 는 프로세스가 살아 있는 동안 신호마다 한 번, 하나씩 호출됩니다. 재시도·영속 큐는 없습니다. sink 가 예외를 던지면 그 sink 에 대해 `FAILED` 로 기록되고 다른 sink 는 계속 실행되며, 그 전에 프로세스가 끝나면 신호는 사라집니다. `signals`(버퍼 64)는 부하가 걸리면 이벤트를 잃을 수 있어 화면용으로 씁니다.
- **빠진 기간:** 앱이 실행될 수 없는 동안(강제 종료, 절전 제한, 재부팅 후 첫 잠금 해제 전)에는 수집하지 않습니다. 문자는 `readHistory` 로 채울 수 있고, 알림은 리스너가 다시 연결될 때 알림창에 남아 있는 것만 복구됩니다.

자세히: [docs/API.md](docs/API.md)

전체 API: [docs/API.md](docs/API.md)

## 모듈 선택
| 사용 사례 | 의존성 | APK 에 Room | Android |
|---|---|---|---|
| 규칙 엔진만 | `signalkit-rules` | 없음 | 불필요(JVM) |
| 수집만 | `signalkit-collector` | 없음 | 필요 |
| 수집 + 규칙 → 앱 코드·자체 DB | `signalkit-collector` + `signalkit-rules`(`MatchedSignalSink`) | 없음 | 필요 |
| 수집 + SDK 저장소 | `signalkit-collector` + `signalkit-storage` | 있음 | 필요 |
| 전체(`SignalKit.initialize`, `addMatchedSink`) | `signalkit` | 있음 | 필요 |

통합 아티팩트 `signalkit` 은 `useStorage()` 를 호출하지 않아도 Room 을 포함합니다.

개별 모듈도 같은 버전을 씁니다.

```kotlin
dependencies {
    implementation("io.github.codebywoochan:signalkit-core:0.1.0")        // model, normalization, dedup keys (JVM)
    implementation("io.github.codebywoochan:signalkit-rules:0.1.0")       // rule engine, MatchedSignalSink (JVM)
    implementation("io.github.codebywoochan:signalkit-collector:0.1.0")   // SMS receiver, notification listener, history
    implementation("io.github.codebywoochan:signalkit-storage:0.1.0")     // optional Room storage
    testImplementation("io.github.codebywoochan:signalkit-testing:0.1.0") // test helpers only, never in production
}
```

## 권한 및 개인정보 보호
사용하는 기능에 필요한 것만 선언합니다.

| 기능 | 선언 | 사용자 허용 |
|---|---|---|
| 규칙 엔진, SDK 저장소, `submit()` | 없음 | 없음 |
| 실시간 SMS | `RECEIVE_SMS` + `SmsReceiver` | `RECEIVE_SMS` |
| 과거 SMS·MMS | `READ_SMS` | `READ_SMS` |
| 알림 | `SignalNotificationListener` 서비스 | 알림 접근 |
| 배터리 예외 확인창(선택) | `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 시스템 확인창 |

- SDK 는 권한을 **추가하지도 요청하지도 않고**, `INTERNET` 권한·분석·네트워크 코드가 없습니다.
- 명시적으로 허용한 출처만 처리합니다. 수집이 꺼져 있거나 허용하지 않은 출처는 앱 코드 실행 전에 버립니다.
- 민감정보 필터는 키워드 기반이라 모든 경우를 잡지는 못합니다([위](#앱-코드가-받는-내용)). 실제 문구 형식으로 규칙을 확인하세요.
- SDK 는 본문·제목·발신번호를 로그나 예외 메시지에 남기지 않습니다.
- 중복 키는 Android Keystore 키로 만든 HMAC-SHA256 입니다(`addMatchedSink` 기본값과 SDK 저장소).
- 보안 신고: [SECURITY.md](SECURITY.md). 자세히: [docs/PERMISSIONS.md](docs/PERMISSIONS.md)

## 성능
**합성 데이터**로 측정한 SDK 자체 처리 비용입니다. 실제 금융 알림이 오는 빈도(하루 몇 건)와는 관계없습니다.

| 환경 | 측정 | 결과 |
|---|---|---|
| 삼성 갤럭시, Android 17, 디버그 빌드, Keystore HMAC(SDK 를 별도 저장소로 분리하기 전, 같은 수집 파이프라인) | 수집 1,000건 / 규칙 10개 | 평균 16.2ms, p95 25.8ms(약 62건/초) |
| 같음 | 수집 1,000건 / 규칙 100개 | 평균 29.0ms, p95 40.5ms |
| 같음 | 저장된 10만 건 중 첫 100건(키워드 / 금액 범위) | 45.4ms / 29.0ms |
| JVM(Robolectric, macOS), SHA-256 | 수집 허브, 가벼운 sink 2개 | 약 15,000건/초 |

재현: `./gradlew :testing:testDebugUnitTest -Dbench=true`

## 플랫폼 제약
- **RCS(채팅)·장문 MMS**
  - `SMS_RECEIVED` 가 없고, RCS 는 공개 문자 Provider 에도 없습니다.
  - 메시지 앱 알림으로만 수집할 수 있고, 그 알림에 보이는 만큼만 받습니다. 문구가 줄어들 수 있고, 알림을 끈 대화방은 받을 수 없습니다.
  - 제조사 비공개 저장소는 쓰지 않습니다.
- **Android 15+** 는 일회용 코드가 든 알림을 신뢰되지 않은 알림 리스너(예: 컴패니언 기기 앱이 아닌 앱)에 가려서 전달합니다.
- **Android 17:** API 37 이상을 대상으로 하는 앱은 일회용 코드가 든 문자를 도착 후 3시간 동안 브로드캐스트·Provider 조회로 받지 못합니다. WebOTP 형식 문자는 모든 앱에 적용됩니다. 기본 문자 앱과 일부 컴패니언 앱은 예외입니다.
- **제한된 설정**(Android 13+)이 사이드로드 앱의 SMS·알림 접근을 막을 수 있습니다.
- 제조사 절전 정책이나 강제 종료 중에는 수집이 멈춥니다. 리스너가 끊긴 동안 지워진 알림은 복구할 수 없습니다.

자세히: [docs/LIMITATIONS.md](docs/LIMITATIONS.md)

## 로드맵
- 기능 상태·검증 메시지용 고정 코드(앱이 영어 문구 대조 없이 현지화할 수 있도록)
- 새 기능은 실제 프로젝트에서 필요가 확인될 때만

## 기여
[CONTRIBUTING.md](CONTRIBUTING.md) 를 보세요. 테스트 데이터는 가상 값만 씁니다(`1588-0000`, `010-0000-0000`, `com.example.*`). SDK 는 `./gradlew build`, 소비자 관점 테스트는 `integration-tests/`(Maven Local) 에서 실행합니다. 문서(영문): [API](docs/API.md) · [규칙 예시](docs/RULE_EXAMPLES.md) · [저장소](docs/STORAGE.md) · [통합](docs/INTEGRATION.md) · [변경 이력](CHANGELOG.md)

## 라이선스
Copyright 2026 codebywoochan. [Apache License 2.0](LICENSE) 으로 배포합니다.
