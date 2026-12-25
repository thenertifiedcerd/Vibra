plugins {
    id("com.android.application") version "8.9.1"
    id("org.jetbrains.kotlin.android") version "1.9.22"
}

android {
    namespace = "com.audiohaptics.demo"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.audiohaptics.demo"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(files("../android-kotlin/build/outputs/aar/audio-haptics-1.0.1.aar"))
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.22")
}
