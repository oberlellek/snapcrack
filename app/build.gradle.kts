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
        }
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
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

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
}
