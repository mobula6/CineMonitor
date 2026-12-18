plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.dsh.cinemonitor.probe"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.dsh.cinemonitor.probe"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildTypes {
        debug {
            isMinifyEnabled = false
        }
    }
    lint {
        abortOnError = false
    }
}

dependencies {
    testImplementation(libs.junit)
}
