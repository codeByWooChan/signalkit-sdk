plugins {
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.room) apply false
    alias(libs.plugins.dokka.javadoc) apply false
}

plugins.apply("base")

/*
 * Consumer compatibility. AGP 9.5 ships built-in Kotlin 2.2, and a 2.2 compiler reads metadata only
 * up to 2.3. The SDK is compiled with a newer Kotlin but targets API/language 2.2 and stdlib 2.2.0
 * so those projects can consume it.
 *
 * Verified with Kotlin 2.2 and 2.4 consumers (see integration-tests/). Older versions are untested.
 */
subprojects {
    plugins.withType<org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin> {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension> {
            coreLibrariesVersion = "2.2.0"
        }
        tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
            compilerOptions {
                apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
                languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
            }
        }
    }
}

/*
 * checkKotlinAbi passes when a dump is missing or empty, which is what happens if ABI validation
 * silently stops producing declarations for a module. Fail in that case instead.
 * Regenerate dumps with ./gradlew updateKotlinAbi.
 */
val verifyApiDumps by tasks.registering {
    group = "verification"
    val dumps = listOf("core", "rules", "collector", "storage", "signalkit").map { layout.projectDirectory.file("$it/api/$it.api").asFile }
    doLast {
        dumps.forEach { f ->
            require(f.exists()) { "Missing API dump: ${f.name}. Run ./gradlew updateKotlinAbi" }
            val decls = f.readLines().count { it.trimStart().startsWith("public ") }
            require(decls >= 10) { "API dump looks empty: ${f.name} has $decls public declarations" }
        }
    }
}
tasks.named("check") { dependsOn(verifyApiDumps) }

// Published module name -> Maven artifactId
val artifactIds = mapOf(
    "core" to "signalkit-core",
    "rules" to "signalkit-rules",
    "collector" to "signalkit-collector",
    "storage" to "signalkit-storage",
    "signalkit" to "signalkit",
    "testing" to "signalkit-testing",
)

/*
 * Maven Central signing (docs/PUBLISHING.md). Off unless -PcentralSigning=true, which only the publish
 * workflow passes. The ASCII-armored key and its passphrase are read from the SIGNING_KEY and
 * SIGNING_PASSWORD environment variables and kept in memory; they never reach files, logs or arguments.
 */
val centralSigning = providers.gradleProperty("centralSigning").map { it.toBoolean() }.getOrElse(false)
val signingKey = providers.environmentVariable("SIGNING_KEY")
val signingPassword = providers.environmentVariable("SIGNING_PASSWORD")
if (centralSigning && signingKey.orNull.isNullOrBlank()) {
    throw GradleException("centralSigning=true needs the SIGNING_KEY and SIGNING_PASSWORD environment variables")
}

subprojects {
    plugins.withId("maven-publish") {
        apply(plugin = "signing")
        extensions.configure<PublishingExtension> {
            repositories {
                // Staging repository that becomes the Central Portal bundle (see gradle/central-publishing.gradle.kts).
                maven {
                    name = "centralBundle"
                    url = uri(rootProject.layout.buildDirectory.dir("central/repository"))
                }
            }
            publications.withType<MavenPublication>().configureEach {
                artifactId = artifactIds.getValue(project.name)
                pom {
                    name.set(artifactIds.getValue(project.name))
                    description.set(project.description ?: "SignalKit SDK")
                    url.set("https://github.com/codeByWooChan/signalkit-sdk")
                    licenses {
                        license {
                            name.set("The Apache License, Version 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                            distribution.set("repo")
                        }
                    }
                    developers {
                        developer {
                            id.set("codebywoochan")
                            name.set("codeByWooChan")
                            url.set("https://github.com/codeByWooChan")
                        }
                    }
                    scm {
                        url.set("https://github.com/codeByWooChan/signalkit-sdk")
                        connection.set("scm:git:https://github.com/codeByWooChan/signalkit-sdk.git")
                        developerConnection.set("scm:git:ssh://git@github.com/codeByWooChan/signalkit-sdk.git")
                    }
                }
            }
        }
        if (centralSigning) {
            extensions.configure<SigningExtension> {
                useInMemoryPgpKeys(signingKey.get(), signingPassword.orNull)
                sign(extensions.getByType<PublishingExtension>().publications)
            }
        }
    }
}

apply(from = "gradle/central-publishing.gradle.kts")
