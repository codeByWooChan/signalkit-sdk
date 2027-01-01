// Synthetic data and benchmark helpers. Use from tests or debug builds only, never in release.
plugins {
    `maven-publish`
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    publishing { singleVariant("release") { withSourcesJar(); withJavadocJar() } }
    namespace = "io.github.codebywoochan.signalkit.testing"
    compileSdk = 37 // not 37.1: the AAR's minCompileSdk would force it on consumers
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
}

kotlin { jvmToolchain(17) }

tasks.withType<Test>().configureEach {
    // Benchmarks run only with -Dbench=true.
    systemProperty("bench", System.getProperty("bench") ?: "false")
    maxHeapSize = "2g"
    testLogging { showStandardStreams = System.getProperty("bench") == "true" }
}

dependencies {
    api(project(":storage"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}

description = "SignalKit testing: synthetic data and benchmark helpers for tests (not for production)"

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") { from(components["release"]) }
        }
    }
}
