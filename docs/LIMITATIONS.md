# Limitations and known gaps

## Platform
- **RCS / chat messages**: no `SMS_RECEIVED`, not in the public SMS provider. Only reachable via the messaging app's notifications (push path). Vendor-private providers are deliberately not used.
- **MMS / long messages**: not delivered by `SMS_RECEIVED`; history import can read MMS text parts.
- **Android 15+** redacts notifications containing a one-time code for untrusted listeners. **Android 17** withholds SMS containing a one-time code for three hours from apps targeting API 37+, and WebOTP-format messages from all apps.
- **Restricted settings** (Android 13+) can block SMS and notification access for sideloaded apps until the user allows them.
- Notifications removed while the listener was disconnected, before a reboot, or dismissed by the user cannot be recovered.
- Vendor battery management (e.g. "sleeping apps") can stop collection; the SDK only reports status and opens public settings screens.
- Force-stopped apps receive no broadcasts.

## SDK
- `signals` (SharedFlow) can drop events under load (buffer 64, drop oldest). Use sinks for reliability.
- Privacy gate uses keyword patterns (Korean + English) and your keywords; it is a heuristic, not a guarantee that no OTP-like text ever passes.
- History import does not check the realtime collection switch (it is user-started), and signals passed to a sink's `accept` directly are not checked at all; see "Which checks apply" in the README.
- Sinks are not a durable queue: signals before `initialize`, or in flight when the process dies, are lost; a throwing sink yields `FAILED` and is not retried.
- Processing is serialized: one slow sink delays all later signals. SMS work is cut off after 8 s.
- One configuration per process (`SignalCollector` is a singleton).
- `ENCRYPTED` storage policy is not available (rejected by validation).
- SDK strings are English only; see [API.md](API.md#localization) for showing your own language.
- API check cannot see return-type changes of `suspend` functions (mitigated by `samples/ApiSurfaceCheck.kt`).
- No consumer ProGuard rules shipped; verified only with default R8 settings.
- Not yet published to any public repository; coordinates may change.

## International use
The SDK was built and tested with Korean and English messages. Rule matching itself is script-agnostic (tests cover Korean, English, Japanese and accented Latin text), but some helpers reflect Korean conventions:
- **Sender numbers.** `SenderNormalizer` folds the Korean country code (`+82`, `0082`) into the domestic form. Other country codes are kept as digits, so `+44 20 …` and `020 …` are different senders; allow the form your devices deliver. Alphanumeric sender IDs are trimmed and lowercased and otherwise kept, so `BANK123`, `SHOP123` and `123` are three different senders for allow lists and rule sender filters. SMS dedup keys still use the first key format, which reduces such IDs to their digits (`SenderNormalizer.dedupForm`): two different IDs with the same digits, the same body and the same second would share a dedup key.
- **Sensitive keywords.** Built-in patterns cover Korean and English. For other languages add your own: `SignalManager.setSensitiveKeywords` with SDK storage, or pass `{ SensitiveContentDetector(extraKeywords) }` to `SignalCollector.initialize` without it.
- **Text normalization.** Whitespace is collapsed (including no-break spaces) but the ideographic space (U+3000) is not, and there is no Unicode normalization, so composed and decomposed forms of the same text differ.
- **Numbers.** `INTEGER`/`DECIMAL` fields drop `,` and spaces before parsing. Decimal commas (`1.234,50`) and full-width digits (`１２３`) are not understood; write the regex and field type accordingly.
- **Dates.** `DATETIME` uses `java.time` patterns with the device's default locale and the input's time zone. Numeric patterns are locale-independent; month or weekday names depend on the device language.

Changing the dedup-key inputs (sender form or text normalization) would change persisted keys and requires a new key version, so those are documented rather than changed in 0.1.

## License
Apache License 2.0; see [LICENSE](../LICENSE).
