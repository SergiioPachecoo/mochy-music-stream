plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseVersionCode = (findProperty("sonaVersionCode") as String?)?.toIntOrNull()
    ?: System.getenv("SONA_VERSION_CODE")?.toIntOrNull()
    ?: 10
val releaseVersionName = (findProperty("sonaVersionName") as String?)
    ?: System.getenv("SONA_VERSION_NAME")
    ?: "1.0.9"

android {
    namespace = "com.sona.music"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.sona.music"
        minSdk = 26
        targetSdk = 35
        versionCode = releaseVersionCode
        versionName = releaseVersionName
    }

    val keystorePath = System.getenv("SONA_KEYSTORE_PATH")
    val keystorePass = System.getenv("SONA_KEYSTORE_PASS")
    val keyAliasVal = System.getenv("SONA_KEY_ALIAS")
    val keyPassVal = System.getenv("SONA_KEY_PASS")

    signingConfigs {
        if (!keystorePath.isNullOrBlank() && !keystorePass.isNullOrBlank() && !keyAliasVal.isNullOrBlank() && !keyPassVal.isNullOrBlank()) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = keystorePass
                keyAlias = keyAliasVal
                keyPassword = keyPassVal
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val relSigning = signingConfigs.findByName("release")
            if (relSigning != null) {
                signingConfig = relSigning
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.car.app:app:1.9.0-alpha04")
    implementation("androidx.car.app:app-projected:1.9.0-alpha04")
    implementation("androidx.media:media:1.7.0")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
