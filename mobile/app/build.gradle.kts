import java.text.SimpleDateFormat
import java.util.Date
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Community edition: no hub URL, token, API key or other credential is compiled into the APK.
// Those values are entered at runtime (Settings or a jarvis://pair link) and live in private
// app preferences. This build script only reads an ignored signing-keystore description kept
// outside the repository; it is never embedded in the app.
val signingProps = Properties().apply {
    val file = rootProject.file("../.audit/mobile-debug.keystore.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun signingValue(property: String, env: String): String? =
    System.getenv(env)?.takeIf { it.isNotBlank() }
        ?: signingProps.getProperty(property)?.takeIf { it.isNotBlank() }

val communityStoreFile = signingValue("storeFile", "JARVIS_COMMUNITY_STORE_FILE")
val communityStorePassword = signingValue("storePassword", "JARVIS_COMMUNITY_STORE_PASSWORD")
val communityKeyAlias = signingValue("keyAlias", "JARVIS_COMMUNITY_KEY_ALIAS")
val communityKeyPassword = signingValue("keyPassword", "JARVIS_COMMUNITY_KEY_PASSWORD")
val hasCommunitySigning = communityStoreFile != null && communityStorePassword != null &&
    communityKeyAlias != null && communityKeyPassword != null

// Stamped at configuration time and shown in the app, so "is this the build I just installed?"
// is answerable by looking rather than guessing.
val buildStamp: String = SimpleDateFormat("yyyy-MM-dd HH:mm").format(Date())

android {
    namespace = "dev.jarvis.terminal"
    compileSdk = 37

    defaultConfig {
        // Preserved for Wear OS Data Layer compatibility: the phone and watch APKs must use the
        // same applicationId and be signed with the same certificate.
        applicationId = "dev.jarvis.terminal"
        minSdk = 31
        targetSdk = 37
        versionCode = 19
        versionName = "0.8.3-community"

        // Shown in the header and the settings sheet: the phone tells you which build it is.
        buildConfigField("String", "BUILD_STAMP", "\"$buildStamp\"")

        // The speech models ship for arm64; other ABIs are dead weight in the APK.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        if (hasCommunitySigning) {
            create("community") {
                storeFile = rootProject.file(communityStoreFile!!)
                storePassword = communityStorePassword
                keyAlias = communityKeyAlias
                keyPassword = communityKeyPassword
            }
        }
    }

    packaging {
        jniLibs {
            // 16 KB page devices require uncompressed, 16 KB-aligned native libs in the APK.
            useLegacyPackaging = false
        }
    }

    buildTypes {
        getByName("debug") {
            if (hasCommunitySigning) {
                signingConfig = signingConfigs.getByName("community")
            }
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
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    // openWakeWord's own models, run on-device.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")

    // Watch relay: receives the wrist's questions over the Wearable Data Layer.
    implementation(libs.play.services.wearable)

    debugImplementation(libs.androidx.compose.ui.tooling)
}
