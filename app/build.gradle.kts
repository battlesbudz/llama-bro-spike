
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
        versionCode = 3
        versionName = "0.3.0-spike3"
        ndk { abiFilters += "arm64-v8a" }
    }
    buildTypes {
        release { isMinifyEnabled = false }
        debug { }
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
