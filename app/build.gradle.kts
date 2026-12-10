plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.nikhil.browser"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.nikhil.stealthbrowser"
        minSdk = 24
        targetSdk = 34
        versionCode = 6
        versionName = "2.0"
    }

    signingConfigs {
        create("release") {
            storeFile = file("release.jks")
            storePassword = "stealth123"
            keyAlias = "stealth"
            keyPassword = "stealth123"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
}
