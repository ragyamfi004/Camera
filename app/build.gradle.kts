plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.aniwa.camera"
    compileSdk = 35
    ndkVersion = "27.0.12077973"
    defaultConfig {
        applicationId = "com.aniwa.camera"
        minSdk = 29
        targetSdk = 34
        versionCode = 2
        versionName = "2.0"
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_static" } }
    }
    // One small file per kind of phone. x86_64 is only for the virtual test phone.
    splits { abi { isEnable = true; reset(); include("arm64-v8a", "x86_64"); isUniversalApk = false } }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    signingConfigs {
        create("test") {
            storeFile = file("test.keystore"); storePassword = "aniwa-test"; keyAlias = "aniwa"; keyPassword = "aniwa-test"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("test")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    lint { checkReleaseBuilds = false }
}
dependencies {
    // Finds the person for Portrait. The model is inside the app: no internet, no Google services needed.
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
}
