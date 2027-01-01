# integration-tests

Consumer-side regression tests for the SignalKit SDK. Each module depends on the SDK only through its Maven Local coordinates, the same way an external app would: no source references, project dependencies, or `includeBuild`. All test data is synthetic.

This is a standalone Gradle build with its own `settings.gradle.kts` and wrapper. It is not included in the SDK build and is never published.

| Module | Depends on | Verifies |
|---|---|---|
| `app` | `signalkit` | 17 end-to-end scenarios (`Scenarios.kt`), R8 release build, manifest merging |
| `rules-only` | `signalkit-rules` | Pure JVM usage on Kotlin 2.2, no Android or Room |
| `collector-only` | `signalkit-collector` | Collection only, with the host app handling storage (no Room) |
| `storage-only` | `signalkit-collector` + `signalkit-storage` | SDK storage without the umbrella `signalkit` artifact |

## Running

```bash
# From the repository root: publish the SDK to Maven Local
./gradlew publishToMavenLocal

# Then run this build
cd integration-tests
./gradlew :app:testDebugUnitTest :rules-only:test :storage-only:testDebugUnitTest \
          :collector-only:assembleRelease :app:assembleRelease
```

The SDK version under test is set by `signalkitVersion` in `gradle.properties`.

## On-device run (optional)

Install the release APK, launch it, and watch `adb logcat -s SKIT_IT` for `SUMMARY pass=17/17`. The app requests no permissions and uses no real messages. Its application ID, `com.example.signalkit.integration`, keeps its data separate from other apps. Uninstall it afterwards with `adb uninstall com.example.signalkit.integration`.
