plugins {
    id("com.android.application")
}

val isolatedInstall = providers.gradleProperty("isolatedInstall").orNull == "true"
val phoneOnly = providers.gradleProperty("phoneOnly").orNull == "true"

android {
    namespace = "io.arhome.capabilities"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.arhome.finder"
        minSdk = 26
        targetSdk = 36
        versionCode = 10
        versionName = "0.3.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        manifestPlaceholders["appLabel"] = "AR Home"
        // ARCore phones are 64-bit; x86_64 keeps emulator tests working. -PphoneOnly=true halves the APK.
        ndk { abiFilters += if (phoneOnly) listOf("arm64-v8a") else listOf("arm64-v8a", "x86_64") }
    }

    buildTypes {
        getByName("debug") {
            if (isolatedInstall) {
                applicationIdSuffix = ".validation"
                versionNameSuffix = "-depth"
                manifestPlaceholders["appLabel"] = "AR Home"
            }
        }
    }

    androidResources { noCompress += "onnx" }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":finder-core"))
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    implementation("androidx.work:work-runtime:2.10.5")
    implementation("com.google.ar:core:1.54.0")
    implementation("org.opencv:opencv:4.14.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
