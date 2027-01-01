// Rule engine only: pure JVM, no Android or Room.
plugins { id("org.jetbrains.kotlin.jvm") }
kotlin { jvmToolchain(17) }
dependencies {
    implementation("io.github.codebywoochan:signalkit-rules:${providers.gradleProperty("signalkitVersion").get()}")
    testImplementation("junit:junit:4.13.2")
}
