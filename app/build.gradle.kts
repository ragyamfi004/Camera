import java.util.Base64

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
        versionCode = 3
        versionName = "3.0"
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_static" } }
    }
    // One small file per kind of phone. x86_64 is only for the virtual test phone.
    splits { abi { isEnable = true; reset(); include("arm64-v8a", "x86_64"); isUniversalApk = false } }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    // The real signing key is never in this repository. It comes from the ANIWA_SIGNING secret as
    // "<keystore in base64>.<password>". Without it the app is signed with a throwaway debug key.
    val signing = System.getenv("ANIWA_SIGNING")?.trim().orEmpty()
    signingConfigs {
        if (signing.contains(".")) create("aniwa") {
            val file = layout.buildDirectory.file("signing/aniwa.keystore").get().asFile
            file.parentFile.mkdirs()
            file.writeBytes(Base64.getDecoder().decode(signing.substringBefore(".")))
            storeFile = file; storeType = "PKCS12"; keyAlias = "aniwa"
            storePassword = signing.substringAfter("."); keyPassword = signing.substringAfter(".")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("aniwa") ?: signingConfigs.getByName("debug")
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
