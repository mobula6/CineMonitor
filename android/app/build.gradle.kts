plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.dsh.cinemonitor"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.dsh.cinemonitor"
        // P1-15：最低 Android 10（API 29），targetSdk 35（Android 15）；compileSdk 36（Android 16）。
        minSdk = 29
        targetSdk = 35
        versionCode = 17
        versionName = "0.3.13"
        // 诊断字段 targetSdk（契约 §3.1 / §9.2）
        buildConfigField("int", "TARGET_SDK", "35")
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

    buildTypes {
        debug {
            // 固定包名 com.dsh.cinemonitor（不加 .debug 后缀），APK 固定输出：
            // app/build/outputs/apk/debug/app-debug.apk
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "META-INF/*.kotlin_module",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "DebugProbesKt.bin"
            )
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
