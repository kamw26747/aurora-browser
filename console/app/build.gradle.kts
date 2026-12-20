plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.aurora.console"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.aurora.console"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-skeleton"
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
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // 骨架阶段刻意不引入 AndroidX/Compose/Room:先用平台 API 把数据流与协议跑通,
    // 正式实现再替换为 Compose + Room + SQLCipher(见 docs/02 §5、§6)。
}
