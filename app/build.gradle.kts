plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// CI passes the GitHub run number so every build gets a higher version code.
val ciVersionCode = providers.environmentVariable("SNAPCRACK_VERSION_CODE").orNull?.toIntOrNull() ?: 1

// Release signing: a private key can be supplied via environment variables (e.g. from GitHub
// secrets). Without them, the dev keystore that is committed to the repo is used, so that every
// CI build has the same signature and can be installed as an update over the previous one.
val keystoreFile = providers.environmentVariable("SNAPCRACK_KEYSTORE_FILE").orNull
val keystorePassword = providers.environmentVariable("SNAPCRACK_KEYSTORE_PASSWORD").orNull
val keyAliasEnv = providers.environmentVariable("SNAPCRACK_KEY_ALIAS").orNull
val keyPasswordEnv = providers.environmentVariable("SNAPCRACK_KEY_PASSWORD").orNull

android {
    namespace = "io.github.oberlellek.snapcrack"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "io.github.oberlellek.snapcrack"
        minSdk = 29
        targetSdk = 37
        versionCode = ciVersionCode
        versionName = "0.1.0-proto.$ciVersionCode"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // "classic": the app as it is, with the own Snapcrack server.
    // "matrix": test version on a Matrix homeserver (accounts with password, several devices per
    // account confirmed by comparing emojis). Separate app ID, so both can be installed at once.
    flavorDimensions += "backend"
    productFlavors {
        create("classic") {
            dimension = "backend"
        }
        create("matrix") {
            dimension = "backend"
            applicationIdSuffix = ".matrix"
            versionNameSuffix = "-matrix"
        }
    }

    signingConfigs {
        create("dev") {
            storeFile = file("signing/dev.keystore")
            storePassword = "snapcrack-dev"
            keyAlias = "snapcrack-dev"
            keyPassword = "snapcrack-dev"
        }
        if (keystoreFile != null) {
            create("private") {
                storeFile = file(keystoreFile)
                storePassword = keystorePassword
                keyAlias = keyAliasEnv
                keyPassword = keyPasswordEnv
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("private") ?: signingConfigs.getByName("dev")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            signingConfig = signingConfigs.getByName("dev")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Integration test against a locally running server (see ProtocolIntegrationTest).
            it.environment("SNAPCRACK_TEST_SERVER", System.getenv("SNAPCRACK_TEST_SERVER") ?: "")
            it.environment("SNAPCRACK_TEST_INVITE", System.getenv("SNAPCRACK_TEST_INVITE") ?: "")
            // Same for the Matrix homeserver (see MatrixRestTest).
            it.environment("SNAPCRACK_TEST_MATRIX", System.getenv("SNAPCRACK_TEST_MATRIX") ?: "")
            it.environment("SNAPCRACK_TEST_MATRIX_TOKEN", System.getenv("SNAPCRACK_TEST_MATRIX_TOKEN") ?: "")
        }
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

// The Matrix SDK brings native code for four ABIs (~180 MB). Phones only need arm64; debug
// builds also keep x86_64 for the emulator tests in CI.
androidComponents {
    onVariants(selector().withFlavor("backend" to "matrix")) { variant ->
        val keep = if (variant.buildType == "release") setOf("arm64-v8a") else setOf("arm64-v8a", "x86_64")
        // (JNA also brings armeabi and mips builds of its small helper library.)
        val drop = setOf("armeabi", "armeabi-v7a", "mips", "mips64", "x86", "x86_64", "arm64-v8a") - keep
        variant.packaging.jniLibs.excludes.addAll(drop.map { "/lib/$it/**" })
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.exifinterface)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.video)
    implementation(libs.camerax.view)

    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)

    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.work)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)
    implementation(libs.tink.android)
    // The connector pulls in the JVM flavour of Tink; tink-android has the same API and is
    // made for Android (shaded protobuf-lite with R8 rules), so use that one only.
    implementation(libs.unifiedpush) {
        exclude(group = "com.google.crypto.tink", module = "tink")
    }

    "matrixImplementation"(libs.matrix.sdk)
    "matrixImplementation"(libs.rustls.platform.verifier)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
