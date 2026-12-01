plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

val chaquoPyVer = (findProperty("chaquoPyVer") as String?)
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?: "3.12"

val chaquoBuildPython = (findProperty("chaquoBuildPython") as String?)
    ?.trim()
    ?.takeIf { it.isNotEmpty() }

android {
    namespace = "com.gocart.relay"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.gocart.relay"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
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
        viewBinding = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

chaquopy {
    defaultConfig {
        version = chaquoPyVer
        if (chaquoBuildPython != null) {
            buildPython(chaquoBuildPython)
        }
        pip {
            install("websockets==12.0")
        }
    }
}

dependencies {
    implementation(project(":camlib"))
    implementation("androidx.media3:media3-exoplayer:1.9.2")
    implementation("androidx.media3:media3-datasource-rtmp:1.9.2")
    implementation("androidx.media3:media3-exoplayer-rtsp:1.9.2")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
}
