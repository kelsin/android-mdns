plugins {
    alias(libs.plugins.android.application)
}

// release-please owns version.txt (release-type "simple"); never edit it by hand.
val appVersion: String = rootProject.file("version.txt").readText().trim()

// 1.2.3 -> 1002003, so every release has a larger versionCode than the one before (at least 1: 0.0.0 is the
// placeholder before the first release).
val appVersionCode: Int = appVersion.substringBefore('-').split('.').map(String::toInt).let { (major, minor, patch) ->
    major * 1_000_000 + minor * 1_000 + patch
}.coerceAtLeast(1)

// Release signing comes from the environment (CI secrets, or your shell when building a release locally).
val signingStoreFile = providers.environmentVariable("ANDROID_KEYSTORE_FILE")
val signingStorePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD")
val signingKeyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS")
val signingKeyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD")

android {
    namespace = "io.github.kelsin.mdns"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.kelsin.mdns"
        minSdk = 30
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersion
    }

    signingConfigs {
        if (signingStoreFile.isPresent) {
            create("release") {
                storeFile = file(signingStoreFile.get())
                storePassword = signingStorePassword.get()
                keyAlias = signingKeyAlias.get()
                keyPassword = signingKeyPassword.get()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        warningsAsErrors = false
        abortOnError = true
    }
}

dependencies {
    testImplementation(libs.junit)
}
