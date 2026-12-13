
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.serialization")
}
android {
    namespace = "com.battlesbudz.llamabrospike"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.battlesbudz.llamabrospike"
        minSdk = 29
        targetSdk = 36
        versionCode = 11
        versionName = "0.11.0-spike11"
        ndk { abiFilters += "arm64-v8a" }
    }
    // Spike-only committed debug key; never reuse for Faraday or production. It lets CI builds install over each other.
    signingConfigs {
        create("spikeDebug") {
            storeFile = file("spike-debug.p12")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            storeType = "PKCS12"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("spikeDebug")
        }
        debug {
            signingConfig = signingConfigs.getByName("spikeDebug")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    packaging { jniLibs { useLegacyPackaging = true } }
}
dependencies {
    implementation(platform("io.github.whyisitworking:llamabro-bom:2.4.0-alpha"))
    implementation("io.github.whyisitworking:llamabro")
    implementation("io.github.whyisitworking:llamabro-hexagon")
    implementation("io.github.whyisitworking:llamabro-opencl")
    implementation("io.github.whyisitworking:llamabro-typed")
    implementation("com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.5")
    implementation("androidx.activity:activity-ktx:1.12.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
    testImplementation("junit:junit:4.13.2")
}
