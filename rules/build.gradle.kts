plugins {
    `maven-publish`
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.dokka.javadoc)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
    explicitApi()
    // Public ABI dump. Regenerate with `./gradlew updateKotlinAbi`; `check` runs checkKotlinAbi.
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
}

dependencies {
    api(project(":core"))
    // Rule JSON is an implementation detail; keep kotlinx.serialization off the host's compile classpath.
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.core)   // runBlocking for suspend sinks in tests
}

description = "SignalKit rules: user-defined rule engine and field extraction (pure Kotlin)"

java {
    withSourcesJar()
    withJavadocJar()
}

// The -javadoc.jar holds the KDoc API reference (Dokka, javadoc layout) instead of the empty Java javadoc.
tasks.named<Jar>("javadocJar") { from(tasks.named("dokkaGeneratePublicationJavadoc")) }

publishing {
    publications {
        create<MavenPublication>("maven") { from(components["java"]) }
    }
}
