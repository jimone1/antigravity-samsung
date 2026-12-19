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
        versionCode = 2
        versionName = "1.1.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        val escapedAgyVersion = agyBundledVersion.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "AGY_BUNDLED_VERSION", "\"$escapedAgyVersion\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("debug")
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
    implementation("androidx.browser:browser:1.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Official Shizuku API & Provider for rootless ADB-privilege (uid=2000) execution
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
