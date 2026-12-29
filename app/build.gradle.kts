plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseStorePath = providers.environmentVariable("ARTEX_KEYSTORE_PATH").orNull
val releaseStorePassword = providers.environmentVariable("ARTEX_KEYSTORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("ARTEX_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("ARTEX_KEY_PASSWORD").orNull

android {
    namespace = "com.artexm"
    compileSdk = 35

    defaultConfig {
        // Exact 10-char package id matching the patched bionic PostgreSQL runtime prefix
        // (/data/data/com.artexm/files/usr) so DT_RUNPATH, ashmem, and semaphores resolve natively.
        applicationId = "com.artexm"
        minSdk = 26
        // Target API 28 so unrooted Android 8–16 allows execve() of bundled runtime binaries
        // and versioned shared libraries directly from filesDir without requiring Termux.
        targetSdk = 28
        versionCode = 10
        versionName = "2.2.0-mobile.10"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        create("release") {
            if (!releaseStorePath.isNullOrBlank()) {
                storeFile = file(releaseStorePath)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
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
            // Sign release APKs with the persistent keystore supplied by CI secrets.
            signingConfig = if (
    !releaseStorePath.isNullOrBlank() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()
) {
    signingConfigs.getByName("release")
} else {
    // CI may build a non-publishable preview APK while the owner configures
    // the stable release key. Never publish this debug-signed artifact.
    signingConfigs.getByName("debug")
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

    androidResources {
        noCompress += listOf("bin", "gz", "tgz", "tar")
    }

    packaging {
        resources {
            excludes += listOf("META-INF/AL2.0", "META-INF/LGPL2.1")
        }
    }

    lint {
        // Sideloaded APK intentionally targets API 28 so unrooted Android 8–16 allows execve()
        // of the bundled PostgreSQL 18.7 and ARTEX binaries directly from app filesDir.
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.apache.commons:commons-compress:1.27.1")
}
