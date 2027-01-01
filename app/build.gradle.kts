plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.flametv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.flametv"
        minSdk = 23
        targetSdk = 34
        versionCode = 280
        versionName = "1.7.112"
        multiDexEnabled = true
        // TMDB key baked in from the TMDB_API_KEY repo secret (CI) so fresh
        // installs never need it typed in. A key pasted in Server Setup
        // still overrides it. Empty when the secret is not set.
        buildConfigField(
            "String", "TMDB_API_KEY", "\"${System.getenv("TMDB_API_KEY") ?: ""}\""
        )
        buildConfigField(
            "String", "TORBOX_API_KEY", "\"${System.getenv("TORBOX_API_KEY") ?: ""}\""
        )
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    // assembleRelease normally runs lintVital, but AGP 8.7.3's bundled lint
    // crashes on this project with an internal bug:
    //   IncompatibleClassChangeError: KaCallableMemberCall ... in
    //   NonNullableMutableLiveDataDetector
    // (the Kotlin 2.1 analysis API changed shape underneath that detector).
    // That is a lint/version bug, not a code error - the Kotlin compile and
    // D8/R8 steps succeed - so release builds skip lint instead of failing.
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    // Stable release signing so future APKs can install OVER the previous one
    // (Android refuses in-place updates signed by a different key). The
    // keystore is never committed: CI decodes it from the
    // FLAMETV_KEYSTORE_BASE64 secret into flametv-release.p12 at the repo
    // root. When it is absent (forks, pull requests, a plain local debug
    // build) the build still succeeds with the default debug key.
    val signingKeystorePath = System.getenv("FLAMETV_KEYSTORE_PATH") ?: "flametv-release.p12"
    // rootProject.file(...) is required: plain file(...) resolves against the
    // app/ module directory, not the repository root the workflow writes to.
    val signingKeystore = rootProject.file(signingKeystorePath)
    val hasSigningKey = signingKeystore.exists()

    signingConfigs {
        if (hasSigningKey) {
            create("flametv") {
                storeFile = signingKeystore
                storeType = "PKCS12"
                storePassword = System.getenv("FLAMETV_KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("FLAMETV_KEY_ALIAS") ?: "flametv"
                keyPassword = System.getenv("FLAMETV_KEY_PASSWORD")
                    ?: System.getenv("FLAMETV_KEYSTORE_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (hasSigningKey) signingConfig = signingConfigs.getByName("flametv")
        }
        getByName("release") {
            isMinifyEnabled = false
            if (hasSigningKey) signingConfig = signingConfigs.getByName("flametv")
        }
    }
}

dependencies {
    // Supply-chain constraints: keep transitive Android/build dependencies
    // aligned on versions that contain the fixes for open security advisories.
    implementation(platform("io.netty:netty-bom:4.1.137.Final"))
    implementation("org.bouncycastle:bcprov-jdk18on:1.85")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.85")
    implementation("org.bouncycastle:bcutil-jdk18on:1.85")
    implementation("org.jdom:jdom2:2.0.6.1")
    implementation("com.google.protobuf:protobuf-java:3.25.5")
    implementation("com.google.protobuf:protobuf-kotlin:3.25.5")
    implementation("com.google.guava:guava:33.8.0-jre")
    implementation("org.bitbucket.b_c:jose4j:0.9.7")
    implementation("org.apache.commons:commons-compress:1.28.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.activity:activity-compose:1.9.0")

    // Jetpack Compose for TV
    implementation("androidx.tv:tv-material:1.0.0-beta01")
    implementation("androidx.tv:tv-foundation:1.0.0-beta01")

    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.compose.foundation:foundation")

    // Media3 / ExoPlayer (HTTP Range streaming, .mkv/.mp4/.avi, HEVC, AC3/EAC3)
    // Keep every Media3 module on the same version as the Jellyfin FFmpeg
    // decoder below (1.6.1+2 is built against Media3 1.7.1).
    implementation("androidx.media3:media3-exoplayer:1.7.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.7.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.7.1")
    implementation("androidx.media3:media3-ui:1.7.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.7.1")
    // Media3 session (PiP support, media controls)
    implementation("androidx.media3:media3-session:1.7.1")

    // Jellyfin's Media3 FFmpeg extension: software-decodes AC-3/E-AC-3/DTS/
    // TrueHD/FLAC/etc. to PCM on phones and TVs without passthrough hardware.
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.6.1+2")

    // Room (metadata + URLs + progress only - never video bytes)
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    // Retrofit + OkHttp + Jsoup
    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    implementation("com.google.code.gson:gson:2.13.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")
    implementation("org.jsoup:jsoup:1.23.2")

    // Coil (configured with a strict 30 MB disk cache in FlameTVApplication)
    implementation("io.coil-kt:coil-compose:2.5.0")

    // LibVLC for in-app decoder fallback (10-bit, AV1, etc.)
    implementation("org.videolan.android:libvlc-all:3.2.6")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.navigation:navigation-compose:2.7.7")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.compose.ui:ui-tooling-preview")
}
