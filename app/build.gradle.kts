import java.io.File
import org.gradle.api.GradleException

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val agyBundledVersion: String =
    (project.findProperty("AGY_BUNDLED_VERSION") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        ?: (project.findProperty("agy.bundledVersion") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        ?: file("agy-version.txt").takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        ?: "1.6.1"

android {
    namespace = "com.antigravity.samsung"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.antigravity.samsung"
        minSdk = 28
        targetSdk = 35
        versionCode = 5
        versionName = "1.4.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        val escapedAgyVersion = agyBundledVersion.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "AGY_BUNDLED_VERSION", "\"$escapedAgyVersion\"")
    }

    val releaseKeystorePath = System.getenv("RELEASE_KEYSTORE_PATH")?.trim().orEmpty()
    val releaseKeystoreFile = releaseKeystorePath
        .takeIf { it.isNotEmpty() }
        ?.let { path ->
            val candidate = File(path)
            if (candidate.isAbsolute) candidate else rootProject.file(path)
        }
        ?.takeIf { it.isFile }

    if (System.getenv("CI_REQUIRE_RELEASE_SIGNING") == "true" && releaseKeystoreFile == null) {
        throw GradleException("CI_REQUIRE_RELEASE_SIGNING=true requires a valid RELEASE_KEYSTORE_PATH")
    }

    if (releaseKeystoreFile != null) {
        signingConfigs {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD").orEmpty()
                keyAlias = System.getenv("RELEASE_KEY_ALIAS").orEmpty()
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD").orEmpty()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    packaging {
        jniLibs {
            // Required so Android extracts libagy.so into nativeLibraryDir with +x permissions
            // on Android 10+ (W^X safe execution without root or Termux).
            useLegacyPackaging = true
            keepDebugSymbols += "**/libagy.so"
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
        viewBinding = true
        buildConfig = true
        aidl = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Official Shizuku API & Provider for rootless ADB-privilege (uid=2000) execution
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
