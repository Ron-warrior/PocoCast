plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.pococast.airplay"
    compileSdk = 34

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }
    lint { abortOnError = false }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // HAP pairing and session encryption use the same Bouncy Castle primitives
    // the app already ships for its update transport.
    implementation("org.bouncycastle:bcprov-jdk15to18:1.76")
    implementation("androidx.core:core-ktx:1.10.1")
    testImplementation("junit:junit:4.13.2")
}
