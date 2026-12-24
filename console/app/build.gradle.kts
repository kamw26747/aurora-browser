plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.aurora.console"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.aurora.console"
        minSdk = 29
        targetSdk = 35
        versionCode = 12
        versionName = "0.4.0"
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
    buildFeatures {
        compose = true
    }

    lint {
        // adaptive-icon 必须放在 mipmap-anydpi-v26:aapt2 在无版本限定的
        // mipmap-anydpi 下解析不到 <adaptive-icon>,会报资源缺失(minSdk 29 也一样)。
        // 该目录因此不是"多余限定符",而是 AAPT 的硬要求,故关闭此条检查。
        disable += "ObsoleteSdkInt"
    }
}

dependencies {
    // UI 用 Compose + Material 3;刻意不引 navigation / Hilt / Room:
    // 4 个页面用状态机 + BackHandler 足够,存储仍是 ProfileStore(见 docs/05 §1)。
    val composeBom = platform("androidx.compose:compose-bom:2024.11.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // JVM 单测:env 清单渲染 / 种子派生都是纯函数,不依赖 Android 运行时。
    // org.json 只在单测里用(Main 代码用 android 自带实现);放 testImplementation 不污染 APK。
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
