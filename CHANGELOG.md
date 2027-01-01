# Changelog

All notable changes to this project are documented here. The format follows [Keep a Changelog](https://keepachangelog.com/) and the project uses [Semantic Versioning](https://semver.org/). Until 1.0, minor versions may contain breaking changes; they are listed here and show up in the ABI dumps (`*/api/*.api`).

## [0.1.0] — Unreleased

First public version. Artifacts: `io.github.codebywoochan:signalkit`, `signalkit-core`, `signalkit-rules`, `signalkit-collector`, `signalkit-storage`, `signalkit-testing`.

### Added
- Collection of realtime SMS (`SmsReceiver`), app notifications (`SignalNotificationListener`, including recovery of notifications still in the shade) and SMS/MMS inbox history (`SmsHistoryReader`, `SignalKit.readHistory`).
- A privacy gate in `SignalCollector` that runs before any sink or observer: collection switch, allowed sender/app, sensitive-content filter.
- Rule engine with AND/OR/NOT conditions, time-limited regular expressions, typed field extraction, required fields and rule validation.
- `MatchedSignalSink` / `addMatchedSink`: deliver only rule matches (extracted fields, rule id and version, event time, path and `dedupKey`) without message bodies and without Room.
- Optional Room storage (`SignalStore`, `SignalReader`, `SignalManager`) with HMAC dedup keys backed by Android Keystore, search, paging, retention, processing logs and deletion by event time or stored time.
- Initialization state (`readiness`, `awaitReady()`, `initFailure`, `retryInitialization()`) so signals that arrive while default rules are being registered are not evaluated without them.
- Permission and capability reporting (`permissionStatus()`, `missingPermissions()`, `capabilities()`).
- Kotlin ABI dumps for every published module and a guard against empty dumps (`verifyApiDumps`).
- Consumer-side integration tests in `integration-tests/` that use only Maven Local coordinates.
- `SenderNormalizer.dedupForm`: the sender form used inside SMS dedup keys.

### Fixed
- Alphanumeric sender IDs that share digits (`BANK123`, `SHOP123`, `123`) no longer normalize to the same value, so allowing one no longer admits the others, in realtime SMS, history import and rule sender filters. SMS dedup keys are unchanged. An allow-list entry saved by an earlier build for such an ID holds only the digits and no longer matches the ID; add the sender again.
- Exceptions thrown by a host `SourcePolicy` or `CollectorEvents` no longer crash the SMS receiver or notification listener, and no longer skip the remaining sinks; a failing policy is treated as "not allowed".
- Best-effort logging and checkpoint writes in storage no longer swallow coroutine cancellation.

### Notes
- Compiled with Kotlin 2.4, targeting Kotlin API/language 2.2 and stdlib 2.2.0. Verified with consumers on Kotlin 2.2 and 2.4.
- Licensed under the Apache License 2.0.
- Library manifests declare no permissions; hosts declare only what they use.
- User-facing strings returned by the SDK (capability reasons, validation and field-extraction messages) are English. Apps can show their own text based on `Feature`, `CapabilityStatus` and validation paths.
