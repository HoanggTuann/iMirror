pluginManagement {
    repositories {
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "iMirror"
include(":airplay-core")
include(":desktop")

// Include the Android :app module when an Android SDK is available (or requested explicitly).
// This keeps Windows desktop builds and unit tests working without requiring Android Studio/SDK.
val hasAndroidSdk = System.getenv("ANDROID_HOME") != null ||
    System.getenv("ANDROID_SDK_ROOT") != null ||
    file("local.properties").takeIf { it.exists() }?.readText()?.contains("sdk.dir") == true
if (hasAndroidSdk || System.getProperty("includeAndroid")?.toBoolean() == true) {
    include(":app")
}
