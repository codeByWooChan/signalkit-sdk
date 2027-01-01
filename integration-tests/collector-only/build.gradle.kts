// Collection only; the host app stores signals itself (no Room).
plugins { id("com.android.library") }
android {
    namespace = "com.example.collectoronly"
    compileSdk = 37
    defaultConfig { minSdk = 26 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation("io.github.codebywoochan:signalkit-collector:${providers.gradleProperty("signalkitVersion").get()}")
}
