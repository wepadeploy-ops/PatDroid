plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.example.patandroid"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.example.patandroid"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "0.1.5"

        // Quick device builds: `gradle assembleDebug -PabiOnly=arm64-v8a` packages one
        // ABI (a third of the size, faster over wireless adb). Default: all ABIs.
        (project.findProperty("abiOnly") as String?)?.let { ndk { abiFilters += it } }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        // Unpacked at install: the Mercury modem is a program, and Android only
        // lets an app run programs from its native library folder.
        jniLibs { useLegacyPackaging = true }
    }
}

dependencies {
    // Produced by ../scripts/build-aar.sh
    implementation(files("libs/patmobile.aar"))

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("com.google.android.material:material:1.12.0")
    // Public emergency message page (EmsServer)
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
