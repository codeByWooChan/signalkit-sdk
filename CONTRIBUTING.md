# Contributing

Thanks for your interest. The project is pre-1.0, so APIs can still change; please open an issue before starting a larger change. Contributions are accepted under the [Apache License 2.0](LICENSE).

## Build
```bash
./gradlew build            # compile, unit tests (Robolectric), lint, API dump checks
./gradlew publishToMavenLocal
cd integration-tests && ./gradlew :app:testDebugUnitTest :rules-only:test :storage-only:testDebugUnitTest   # consumer tests (separate build)
```
JDK 17 and Android SDK platform 37 are required.

Releases and Maven Central publishing: [docs/PUBLISHING.md](docs/PUBLISHING.md).

## Rules
- **Never put real messages, phone numbers, account/card numbers or credentials** in code, tests, docs or issues. Use synthetic data only: numbers `1588-0000`, `010-0000-0000`, packages `com.example.*`.
- Never log, throw or persist message body / title / sender in logs or exceptions. Log only outcome kinds and exception class names.
- `RawSignal` and `RuleInput` must not become `data class` (their `toString` must not leak content).
- Keep the processing order: collection on → allowed source → sensitive filter → user rules → dedup/store. No bypass.
- Dedup keys must not contain the collection path. Changing the key format requires bumping `v1` and documenting the effect.
- Room schema change → bump `SignalDatabase.version`, add a `Migration`, commit `storage/schemas/`. No destructive fallback.
- Do not add `INTERNET`, analytics SDKs, `QUERY_ALL_PACKAGES`, or any permission to library manifests.
- `core` and `rules` stay pure Kotlin/JVM. No domain (finance, ledger) logic in the SDK.
- Public API: explicit API mode. If you change it intentionally, run `./gradlew updateKotlinAbi` and commit `*/api/*.api`; add a CHANGELOG entry.
- Test-only API is marked `@SignalKitTestingApi` (opt-in).
