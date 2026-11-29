plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.localfirst.assistant"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.localfirst.assistant"
        minSdk = 26
        targetSdk = 35
        versionCode = 101
        versionName = "0.31.6"
        // ONNX Runtime (the wake phrase) is the only native code; one 64-bit ARM copy keeps the APK small.
        ndk { abiFilters += "arm64-v8a" }
    }

    // Always sign with the debug keystore the installed app was signed with. AGP otherwise
    // locates the .android directory through XDG_CONFIG_HOME, which yields a different key on
    // a machine that sets it — and the in-app updater then refuses the build with
    // "Update signer doesn't match this app" instead of installing it.
    signingConfigs {
        create("pinned") {
            storeFile = file("${System.getProperty("user.home")}/.android/debug.keystore")
            // Google's public debug-keystore defaults, not secrets: every Android debug
            // keystore is generated with them.
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("pinned")
        }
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

    packaging {
        jniLibs.useLegacyPackaging = true
    }

    buildFeatures {
        compose = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.systemProperty("roborazzi.test.record", "true") }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":shared-ui"))
    implementation("com.google.android.gms:play-services-auth:22.0.0")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.car.app)
    implementation("androidx.media:media:1.8.0")
    implementation("androidx.car.app:app-projected:1.8.0-rc01")
    testImplementation("androidx.car.app:app-testing:1.8.0-rc01")
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    // Runs the "Hey FRIDAY" wake-phrase model; unit tests use the desktop build of the same API.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.31.0")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.31.0")

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.markdown.renderer.m3)

    testImplementation(libs.junit)
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.40.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.40.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// The Android runtime's native code can't load on the build machine, so JVM tests get the desktop one only.
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "com.microsoft.onnxruntime", module = "onnxruntime-android")
}
