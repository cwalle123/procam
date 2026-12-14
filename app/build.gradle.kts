plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val run = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "com.cwalle.procam"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.cwalle.procam"
        minSdk = 29
        targetSdk = 34
        versionCode = run
        versionName = "1.0.$run"
    }
    signingConfigs {
        create("rel") {
            storeFile = file("../release.keystore")
            storePassword = "procam123"
            keyAlias = "procam"
            keyPassword = "procam123"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("rel")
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
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.google.mlkit:image-labeling:17.0.9")
}
