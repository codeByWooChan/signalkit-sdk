plugins {
    `maven-publish`
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

android {
    publishing { singleVariant("release") { withSourcesJar(); withJavadocJar() } }
    namespace = "io.github.codebywoochan.signalkit.storage"
    compileSdk = 37 // Stay on 37 so the AAR's minCompileSdk doesn't force 37.1 on host apps
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
    sourceSets {
        // Migration tests read the exported Room schemas.
        getByName("test").assets.directories.add("$projectDir/schemas")
    }
}

kotlin {
    jvmToolchain(17)
    explicitApi()
    // Public ABI dump: refresh with ./gradlew updateKotlinAbi; checkKotlinAbi fails on unintended changes.
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
}

tasks.withType<Test>().configureEach {
    // Benchmarks run only with ./gradlew :storage:testDebugUnitTest -Dbench=true
    systemProperty("bench", System.getProperty("bench") ?: "false")
    maxHeapSize = "2g"
    testLogging { showStandardStreams = System.getProperty("bench") == "true" }
}

room {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    api(project(":core"))
    api(project(":rules"))
    // Room is an implementation detail and stays off the host's compile classpath.
    // Paging is exposed through PagingData in the public API, so it is `api`.
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    implementation(libs.room.paging)
    api(libs.paging.runtime)
    implementation(libs.kotlinx.coroutines.android)
    ksp(libs.room.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.room.testing)
}

description = "SignalKit storage: optional local Room storage, search and retention (Android)"

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") { from(components["release"]) }
        }
    }
}
