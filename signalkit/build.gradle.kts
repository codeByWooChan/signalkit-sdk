// Convenience module with the SignalKit entry point. Depend on core/collector/rules/storage directly for a smaller footprint.
plugins {
    `maven-publish`
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    publishing { singleVariant("release") { withSourcesJar(); withJavadocJar() } }
    namespace = "io.github.codebywoochan.signalkit"
    compileSdk = 37 // not 37.1: the AAR's minCompileSdk would force it on consumers
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
}

kotlin {
    jvmToolchain(17)
    explicitApi()
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
}

dependencies {
    api(project(":collector"))
    api(project(":rules"))
    api(project(":storage"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
}

description = "SignalKit: single entry point (SignalKit.initialize) combining collector, rules and optional storage"

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") { from(components["release"]) }
        }
    }
}
