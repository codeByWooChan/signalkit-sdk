# Changelog

All notable changes to this project are documented here. The format follows [Keep a Changelog](https://keepachangelog.com/) and the project uses [Semantic Versioning](https://semver.org/). Until 1.0, minor versions may contain breaking changes; they are listed here and show up in the ABI dumps (`*/api/*.api`).

## [Unreleased]

### Build
- Maven Central publishing: Javadoc jars (Dokka), optional in-memory PGP signing, a `verifyCentralPublication` pre-flight check and a manual `Publish to Maven Central` workflow ([docs/PUBLISHING.md](docs/PUBLISHING.md)). The SDK itself is unchanged.

## [0.1.0]
<!-- Add the release date (YYYY-MM-DD) when the v0.1.0 tag is created. -->

First public release. Artifacts: `io.github.codebywoochan:signalkit`, `signalkit-core`, `signalkit-rules`, `signalkit-collector`, `signalkit-storage` and `signalkit-testing`. Not published to Maven Central; build from source and use Maven Local.

### Added
- **Realtime SMS collection** through `SmsReceiver`.
- **Notification collection** through `SignalNotificationListener`, including recovery of notifications still shown when the listener reconnects.
- **SMS and MMS history import** from the default SMS app's inbox (`SignalKit.readHistory`, `SmsHistoryReader`), started explicitly by the user.
- **Privacy gate** in `SignalCollector` before any sink or observer: collection and source switches, sender and app allow lists, and a keyword-based sensitive-content filter (built-in Korean and English OTP and password patterns plus host keywords).
- **Source allow lists**: senders are compared in a normalized form; alphanumeric sender IDs stay distinct from numbers that share their digits.
- **Rule engine** (pure Kotlin/JVM): AND/OR/NOT conditions, keywords, time-limited regular expressions, typed field extraction (string, integer, decimal, date-time, boolean, enum), required fields, rule versions and validation.
- **`MatchedSignalSink` / `addMatchedSink`**: deliver only rule matches (extracted fields, rule id and version, source, times and `dedupKey`) without the message body, with any database and without Room.
- **Duplicate detection**: versioned dedup keys per source message, identical for realtime and history copies when the same `KeyHasher` is used; Keystore HMAC by default in `addMatchedSink` and SDK storage.
- **Optional Room storage** (`SignalStore`, `SignalReader`, `SignalManager`): search, paging, retention, optional masked bodies, duplicate-suspect flags, rule version history and deletion by event or stored time.
- **Collection diagnostics**: initialization state (`readiness`, `awaitReady()`), permission and capability reports, listener connection state and content-free processing logs.
- **Modular artifacts**: `core` and `rules` without Android, `collector` without Room, and the `signalkit` entry point that combines them.
- **Testing utilities** (`signalkit-testing`) and an opt-in testing API for synthetic data.
- Kotlin ABI dumps for every published module, and consumer integration tests in `integration-tests/` that use only Maven Local coordinates.
- Used by the [SignalKit reference app](https://github.com/codeByWooChan/signalkit-app).

### Known limitations
- Android permissions (`RECEIVE_SMS`, `READ_SMS`, notification access) must be declared and requested by the host app. Restricted settings, battery management and force-stop can block or pause collection, and Android 15+ and 17 withhold one-time-code content.
- RCS chats and long MMS do not arrive as SMS and RCS history is not readable; they are available only as far as the messaging app's notifications show them.
- Notifications dismissed while the listener was disconnected cannot be recovered.
- Deduplication works per source message; an SMS and a notification about the same transaction are different messages, and merging them is up to the host app.
- Sinks are called once per signal while the process is alive, with no retry or persistent queue; the `signals` flow may drop events.
- Sender normalization handles the Korean country code only, and built-in sensitive keywords cover Korean and English.
- User-facing strings returned by the SDK are English; apps localize them by `Feature`, `CapabilityStatus` and validation paths.
- Compiled with Kotlin 2.4, targeting Kotlin API/language 2.2; verified with consumers on Kotlin 2.2 and 2.4 only.
- APIs may change before 1.0.
