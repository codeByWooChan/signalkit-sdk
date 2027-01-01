// SDK Room storage through the collector and storage artifacts, without the umbrella module.
plugins { id("com.android.library") }
android {
    namespace = "com.example.storageonly"
    compileSdk = 37
    defaultConfig { minSdk = 26 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    testOptions { unitTests.isIncludeAndroidResources = true }
}
kotlin { jvmToolchain(17) }
val v = providers.gradleProperty("signalkitVersion").get()
dependencies {
    implementation("io.github.codebywoochan:signalkit-collector:$v")
    implementation("io.github.codebywoochan:signalkit-storage:$v")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core:1.7.0")
}
