plugins {
    `maven-publish`
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    publishing { singleVariant("release") { withSourcesJar(); withJavadocJar() } }
    namespace = "io.github.codebywoochan.signalkit.collector"
    compileSdk = 37 // Not 37.1: the AAR's minCompileSdk would force it on host apps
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
    // Public ABI dump: regenerate with ./gradlew updateKotlinAbi; checkKotlinAbi fails on unreviewed changes.
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
}

dependencies {
    api(project(":core"))
    api(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
}

description = "SignalKit collector: realtime SMS and notification collection, SMS history, permission and capability status (Android)"

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") { from(components["release"]) }
        }
    }
}
