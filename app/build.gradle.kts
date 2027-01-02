plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.socialgrab.app"
    compileSdk = 34
    // v1.2.0: toolchain NDK per il motore 4K nativo (ncnn)
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.socialgrab.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 105
        versionName = "1.2.26"
        // v1.2.0: il motore 4K nativo esiste solo per arm64-v8a
        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    val pinnedKeystore = file("signing.p12")
    if (pinnedKeystore.exists()) {
        signingConfigs {
            create("pinned") {
                storeFile = pinnedKeystore
                storeType = "PKCS12"
                storePassword = "android"
                keyAlias = "socialgrab"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        debug {
            if (pinnedKeystore.exists()) signingConfig = signingConfigs.getByName("pinned")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (pinnedKeystore.exists())
                signingConfigs.getByName("pinned") else signingConfigs.getByName("debug")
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
        compose = true
        buildConfig = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
    // v1.2.0: compilazione della libreria nativa sg_upscale (ncnn 4K)
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // v1.2.18 (ristampa): le lib native si ESTRAGGONO su disco
        // all'installazione: il processo deblur e' un esecutivo vero
        // (libsg_deblur_worker.so) e il padre lo lancia con exec dalla
        // cartella lib dell'app. Senza questo flag le .so restano solo
        // dentro l'APK e la exec fallirebbe.
        jniLibs {
            useLegacyPackaging = true
        }
    }
    lint {
        // FALSO POSITIVO NOTO (issuetracker.google.com/issues/264198548):
        // il check SpecifyForegroundServiceType di androidx.work non vede
        // l'override <service tools:node="merge"> nel manifest e fa fallire
        // lintVitalRelease anche quando il tipo dataSync e' dichiarato.
        // Il manifest MERGED dell'APK ha il tipo giusto: a runtime il
        // foreground service funziona.
        disable += "SpecifyForegroundServiceType"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")

    implementation(platform("androidx.compose:compose-bom:2024.05.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.7.7")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("io.coil-kt:coil-compose:2.6.0")
    implementation("androidx.webkit:webkit:1.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
