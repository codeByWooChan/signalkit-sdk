pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // The SDK is resolved from Maven Local only. exclusiveContent keeps any other dependency
        // from being picked up from Maven Local, and keeps SDK artifacts from coming from elsewhere.
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeGroup("io.github.codebywoochan") }
        }
        google()
        mavenCentral()
    }
}
rootProject.name = "signalkit-integration-test"
include(":app", ":rules-only", ":collector-only", ":storage-only")
