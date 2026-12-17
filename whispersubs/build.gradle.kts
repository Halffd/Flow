plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * On-device speech-to-text for Flow.
 *
 * Carries the whisper.cpp JNI target (`whisper_jni`) and the Kotlin core that
 * drives it: model download/management, a MediaExtractor-based decode to
 * 16 kHz mono float PCM, the transcription itself, and SRT output.
 *
 * No application shell: no launcher Activity, no Service, no manifest, no UI.
 * Flow's app depends on this and owns every entry point.
 *
 * The Kotlin package stays `com.halffd.whispersubs.local` because the JNI layer
 * binds native methods by mangled name
 * (Java_com_halffd_whispersubs_local_WhisperNative_*); renaming the package
 * would mean regenerating every native symbol.
 */
android {
    namespace = "com.halffd.whispersubs.local"
    compileSdk {
        // Must not exceed the consumer's: Flow's app module compiles against
        // release(37){minorApiLevel = 1}, and AAR metadata rejects a library
        // asking for more. Keep this equal to the app module's expression.
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = false
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    ndkVersion = "28.2.13676358"

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1,DEPENDENCIES,LICENSE,NOTICE}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)

    // Model downloads over HTTP, and the server client for the WhisperSubs API.
    implementation(libs.okhttp)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    // The transcription core is a suspend + flow surface; the SSE reader is
    // a flow collected by Flow's UI, and the server client is suspend.
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}