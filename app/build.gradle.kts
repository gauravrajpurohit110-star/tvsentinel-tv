plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Build ONLY a single TV CPU ABI (set via -PtvAbi=armeabi-v7a or -PtvAbi=arm64-v8a)
val tvAbi: String = (project.findProperty("tvAbi") as String?)?.trim()
    ?.takeIf { it == "arm64-v8a" || it == "armeabi-v7a" }
    ?: "armeabi-v7a"

android {
    namespace = "com.tvsentinel"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tvsentinel"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        buildConfigField("String", "TV_ABI", "\"$tvAbi\"")
        ndk {
            abiFilters.clear()
            abiFilters += tvAbi
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Sign with debug keystore so CI APK is immediately sideloadable on Android TV
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // Zero-disk RAM-only chunked video streaming (Media3 / ExoPlayer)
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
}
