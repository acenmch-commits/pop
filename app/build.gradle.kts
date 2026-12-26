import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val signingProperties = Properties().apply {
    val propertiesFile = rootProject.file("key.properties")
    if (propertiesFile.exists()) {
        propertiesFile.inputStream().use { load(it) }
    }
}

val envKeystorePath = System.getenv("KEYSTORE_PATH")
val envStorePassword = System.getenv("KEYSTORE_PASSWORD")
val envKeyAlias = System.getenv("KEY_ALIAS")
val envKeyPassword = System.getenv("KEY_PASSWORD")

val localStorePath = signingProperties.getProperty("storeFile")
val localStorePassword = signingProperties.getProperty("storePassword")
val localKeyAlias = signingProperties.getProperty("keyAlias")
val localKeyPassword = signingProperties.getProperty("keyPassword")

val releaseSigningReady =
    (!envKeystorePath.isNullOrBlank() && !envStorePassword.isNullOrBlank() &&
        !envKeyAlias.isNullOrBlank() && !envKeyPassword.isNullOrBlank()) ||
    (!localStorePath.isNullOrBlank() && !localStorePassword.isNullOrBlank() &&
        !localKeyAlias.isNullOrBlank() && !localKeyPassword.isNullOrBlank())

android {
    namespace = "com.example.autoclicker"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.autoclicker"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"

        // Kotlin/Java only. Future native dependencies are restricted to 64-bit ARM.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            if (releaseSigningReady) {
                if (!envKeystorePath.isNullOrBlank()) {
                    storeFile = file(envKeystorePath)
                    storePassword = envStorePassword
                    keyAlias = envKeyAlias
                    keyPassword = envKeyPassword
                } else {
                    storeFile = rootProject.file(localStorePath!!)
                    storePassword = localStorePassword
                    keyAlias = localKeyAlias
                    keyPassword = localKeyPassword
                }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (releaseSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
}
