plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.phoneparent"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.phoneparent"
        minSdk = 33
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }

    // DEV_RESTRICTION_EXEMPT (UserRestrictions.forBuild) is a compile-time fact of the build, never
    // anything switchable at runtime: true only for a debug build made with
    // `-PdevRestrictionExempt=true` (emulator testing). A plain assembleDebug — which may go on a
    // real phone — and every release build keep the full restriction set.
    val devRestrictionExempt = providers.gradleProperty("devRestrictionExempt").orNull == "true"

    buildTypes {
        debug {
            buildConfigField("boolean", "DEV_RESTRICTION_EXEMPT", devRestrictionExempt.toString())
        }
        release {
            isMinifyEnabled = false
            buildConfigField("boolean", "DEV_RESTRICTION_EXEMPT", "false")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Agent (phase 4): the official Anthropic Java SDK (Kotlin uses the Java SDK) for the
    // Messages API tool-use loop, and EncryptedSharedPreferences for the API key.
    implementation("com.anthropic:anthropic-java:2.64.0")
    implementation("androidx.security:security-crypto:1.1.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    // Offline stand-in for the Claude API: the agent tests drive the real SDK against canned
    // Messages API responses, never the network.
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
