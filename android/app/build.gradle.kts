plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Read shared version from ../Version.props (same source of truth as CMake, Windows UI, and Linux UI)
val versionPropsFile = rootProject.file("../Version.props")
val versionPropsText = versionPropsFile.takeIf { it.exists() }?.readText()
    ?: error("Version.props not found at ${versionPropsFile.absolutePath}")
val releaseVersion = Regex("<ReleaseVersion>([^<]+)</ReleaseVersion>")
    .find(versionPropsText)?.groupValues?.get(1)?.trim()
    ?: error("Missing <ReleaseVersion> in ${versionPropsFile.absolutePath}")
val releasePrerelease = Regex("<ReleasePrerelease>([^<]*)</ReleasePrerelease>")
    .find(versionPropsText)?.groupValues?.get(1)?.trim().orEmpty()
val versionParts = releaseVersion.split(".").mapNotNull { it.toIntOrNull() }
require(versionParts.size >= 3) {
    "Expected X.Y.Z in <ReleaseVersion>, got '$releaseVersion'"
}

fun prereleaseRank(pre: String): Int {
    val clean = pre.trim().removePrefix("-").lowercase()
    if (clean.isEmpty()) return 99
    val num = Regex("(\\d+)").find(clean)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 29) ?: 0
    return when {
        clean.startsWith("rc") -> 65 + num
        clean.startsWith("beta") -> 35 + num
        clean.startsWith("alpha") -> 5 + num
        else -> (1 + num).coerceAtMost(34)
    }
}

val baseVersionCode = versionParts[0] * 10000 + versionParts[1] * 100 + versionParts[2]
val computedVersionCode = baseVersionCode * 100 + prereleaseRank(releasePrerelease)
val computedVersionName = "$releaseVersion$releasePrerelease"

android {
    namespace = "com.cloudredirect.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.cloudredirect.app"
        minSdk = 24
        targetSdk = 35
        versionCode = computedVersionCode
        versionName = computedVersionName

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("KEY_ALIAS") ?: ""
                keyPassword = System.getenv("KEY_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val ksPath = System.getenv("KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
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
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
