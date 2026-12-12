import java.util.Properties

plugins {
    id("com.android.application")
}

// Sideload signing: set companion.keystore=/path/to.keystore in local.properties so every
// build (any machine or user account) signs with the same key and installs as an update.
// Without it, release builds use this machine's debug key.
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
val companionKeystore: File? = localProps.getProperty("companion.keystore")?.let { file(it) }?.takeIf { it.exists() }


android {
    namespace = "com.github.macsinspace.bleunlockcompanion.wear"
    compileSdk = 37

    defaultConfig {
        // Same application id as the phone app so a later Data Layer pairing
        // hand-off works; they install on different devices.
        applicationId = "com.github.macsinspace.bleunlockcompanion"
        minSdk = 33 // Wear OS 4+
        targetSdk = 37
        versionCode = 2
        versionName = "0.2.0"
    }

    signingConfigs {
        if (companionKeystore != null) create("companion") {
            storeFile = companionKeystore
            storePassword = localProps.getProperty("companion.storePassword", "android")
            keyAlias = localProps.getProperty("companion.keyAlias", "androiddebugkey")
            keyPassword = localProps.getProperty("companion.keyPassword", "android")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("companion") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core"))
}
