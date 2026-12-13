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
    namespace = "com.github.macsinspace.bleunlockcompanion"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.github.macsinspace.bleunlockcompanion"
        minSdk = 31
        targetSdk = 37
        ndk { abiFilters += listOf("arm64-v8a") } // Conscrypt native code (local adb): phones only
        versionCode = 21
        versionName = "0.10.0"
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
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // Own adb client for the optional "keep adb open on 5555" feature: pairing + TLS + plain TCP.
    // libadb-android is dual GPL-3.0+/Apache-2.0; used under Apache-2.0.
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
    // Own adb client for the hotspot: pairing + TLS (Wireless debugging) and plain TCP.
}
