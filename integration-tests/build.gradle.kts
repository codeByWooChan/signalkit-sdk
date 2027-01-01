plugins {
    id("com.android.application") version "9.5.3" apply false
    id("com.android.library") version "9.5.3" apply false
    // Deliberately older than the SDK's Kotlin (2.4) to verify that rules-only consumers on older compilers still work.
    id("org.jetbrains.kotlin.jvm") version "2.2.20" apply false
}
