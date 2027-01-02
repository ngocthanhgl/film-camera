import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    // AGP 9.0+ has built-in Kotlin support: do NOT apply org.jetbrains.kotlin.android
    // (CI-verified error). Compose compiler plugin still required/applied.
    alias(libs.plugins.kotlin.compose)
    // KSP/Room deferred to M6 (no entities yet).
}

// Release signing: keystore.properties at repo root (NEVER committed â€” see .gitignore).
// CI (.github/workflows/release.yml) writes it from GitHub Actions secrets.
// Local dev without the file builds unsigned debug/release normally.
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) keystorePropertiesFile.inputStream().use { load(it) }
}
val hasReleaseSigning = keystorePropertiesFile.exists()

android {
    namespace = "com.filmcamera"
    // compileSdk 37.1 required by Compose BOM 2026.11.01 / viewfinder 1.7 (spec Â§11.2).
    compileSdk = 37
    defaultConfig {
        applicationId = "com.filmcamera"
        // minSdk 26: above viewfinder min (23); revisit at first build. targetSdk: VERIFY FGS rules (Â§12).
        minSdk = 26
        targetSdk = 36
        versionCode = 148
        versionName = "1.3.53-beta.5"
    }
    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // kotlinOptions DSL removed in newer Kotlin/AGP; canonical compilerOptions form:
    buildFeatures { compose = true }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    // CameraX 1.7.0 (spec Â§6.1). camera-compose provides CameraXViewfinder.
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.compose)
    // Background develop (Â§12): WorkManager foreground-capable jobs.
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.exifinterface)
    testImplementation(libs.junit)
    // Roll/library store (Â§11.4 S3): Room added at M6 with matching KSP pin.
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
