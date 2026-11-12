plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing is read from environment variables only — no secret
// values live in this repository. Any of the three variable families
// works (Y2_* first, then S_*, then plain). When none is set, the
// release build is left unsigned.
val keystorePath = System.getenv("Y2_KEYSTORE_PATH")
    ?: System.getenv("S_KEYSTORE_PATH") ?: System.getenv("KEYSTORE_PATH")
val storePass = System.getenv("Y2_STORE_PASS")
    ?: System.getenv("S_STORE_PASS") ?: System.getenv("STORE_PASS")
val signingKeyPass = System.getenv("Y2_KEY_PASS")
    ?: System.getenv("S_KEY_PASS") ?: System.getenv("KEY_PASS") ?: storePass
val signingKeyAlias = System.getenv("Y2_KEY_ALIAS")
    ?: System.getenv("S_KEY_ALIAS") ?: System.getenv("KEY_ALIAS") ?: "release-alias"
val hasReleaseSigning = keystorePath != null && storePass != null

android {
    namespace = "com.hyypucs.y2downloader"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hyypucs.y2downloader"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        // jniLibs ships arm64-v8a only (libtdjni, libffmpeg_exec):
        // pin the ABI so other-ABI devices are filtered out at install
        // instead of crashing on System.loadLibrary.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(keystorePath!!)
                storePassword = storePass
                keyAlias = signingKeyAlias
                keyPassword = signingKeyPass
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
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // The bundled ffmpeg (jniLibs/arm64-v8a/libffmpeg_exec.so) is executed
    // as a standalone binary via ProcessBuilder, so it must be extracted
    // to a real file under nativeLibraryDir at install time. Without
    // legacy packaging the .so stays inside the APK, the file never
    // exists, and every remux silently falls back to MediaMuxer.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildFeatures {
        compose = true
        // XLoginScreen gates WebView content debugging on
        // BuildConfig.DEBUG; AGP 8 does not generate BuildConfig
        // unless this is explicitly on.
        buildConfig = true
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
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.webkit:webkit:1.12.1")
    // Chrome's network stack, embedded in the app: some CDNs gate on
    // the TLS fingerprint and reset every non-Chrome client. The Play
    // services variant silently disabled itself on devices where no
    // provider was installable, dropping gated hosts back to the
    // plain client — so the embedded provider ships with the app.
    // 143.7445.0 is the latest stable in the established artifact
    // structure (the 500.x line is a transitional repackaging whose
    // cronet-api is already marked deprecated).
    implementation("org.chromium.net:cronet-embedded:143.7445.0")
    implementation("org.chromium.net:cronet-api:143.7445.0")
    // The generated TDLib Java API (org.drinkless.tdlib, vendored in
    // the source tree with libtdjni.so) annotates with
    // androidx.annotation; it also arrives transitively, but the
    // vendored sources name it directly, so declare it directly.
    implementation("androidx.annotation:annotation:1.8.0")
    testImplementation("junit:junit:4.13.2")
    // org.json for JVM unit tests (android.jar only stubs it).
    testImplementation("org.json:json:20241224")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
