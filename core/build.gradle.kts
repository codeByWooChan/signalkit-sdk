plugins {
    `maven-publish`
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.dokka.javadoc)
}

kotlin {
    jvmToolchain(17)
    explicitApi()
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    // Public ABI dump. Regenerate with `./gradlew updateKotlinAbi`; `check` runs checkKotlinAbi.
    abiValidation()
}

dependencies {
    testImplementation(libs.junit)
}

description = "SignalKit core: signal model, normalization, sensitive-content filter, dedup keys (pure Kotlin)"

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
