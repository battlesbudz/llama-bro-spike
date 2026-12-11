
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}
android {
    namespace = "com.battlesbudz.llamabrospike"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.battlesbudz.llamabrospike"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-spike1"
        ndk { abiFilters += "arm64-v8a" }
    }
    buildTypes {
        release { isMinifyEnabled = false }
        debug { }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs { useLegacyPackaging = true } }
}
dependencies {
    implementation(platform("io.github.whyisitworking:llamabro-bom:2.4.0-alpha"))
    implementation("io.github.whyisitworking:llamabro")
    implementation("io.github.whyisitworking:llamabro-hexagon")
    implementation("io.github.whyisitworking:llamabro-opencl")
    implementation("io.github.whyisitworking:llamabro-typed")
    implementation("com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.5")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
}
