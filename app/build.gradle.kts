plugins {
    id("com.android.application")
}

android {
    namespace = "com.patterndetect"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.patterndetect"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
