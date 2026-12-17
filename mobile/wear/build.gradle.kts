import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// The phone and watch APKs must share applicationId and signing certificate for the Wearable
// Data Layer to deliver messages. The same ignored keystore description is used by both modules.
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

android {
    namespace = "dev.jarvis.wear"
    compileSdk = 37

    defaultConfig {
        // MUST match the phone module: the Wearable Data Layer only delivers
        // messages to the same application package on the other node. With a
        // different id the phone logs "Failed to deliver message to AppKey".
        applicationId = "dev.jarvis.terminal"
        minSdk = 30
        targetSdk = 36
        versionCode = 6
        versionName = "0.2.4-community"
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
        // DEBUG-only audio probe receiver checks the speaker path with a pushed WAV.
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)

    // Data Layer transport to the phone.
    implementation(libs.play.services.wearable)

    // Watch face tile.
    implementation(libs.androidx.wear.tiles)
    // Complication: SHORT_TEXT showing the last thing JARVIS said, tap to ask again.
    implementation(libs.androidx.wear.complications.data.source.ktx)
    implementation(libs.androidx.wear.complications.data)
    // Tiles hands back ListenableFuture, and does not expose Guava transitively.
    implementation("com.google.guava:guava:33.8.0-android")

    debugImplementation(libs.androidx.compose.ui.tooling)
}
