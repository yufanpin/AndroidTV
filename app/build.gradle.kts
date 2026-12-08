plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 播放内核：FSPlayer（debugly/fsplayer，活跃维护的 ijkplayer 后继）。
// AAR 不走 Maven 坐标：Maven Central 上只有 1.1.1（尚无 OpenGL ES 3 回退），
// 而 GitHub Releases 已发布到 1.1.4。此脚本在构建时动态解析上游最新版本并下载，
// 上游内核更新后无需改代码，重新触发云端编译即得最新内核的包。
apply(from = "fsplayer.gradle.kts")

android {
    namespace = "com.tivimatelite"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tivimatelite"
        // 播放内核（FSPlayer AAR）minSdk 为 21；S905L3 设备为 Android 9，无碍。
        minSdk = 24
        targetSdk = 28
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "PLAYLIST_URL", "\"\"")

        ndk {
            // 同时支持 32 位 ARM（晶晨 S905L3）与 arm64 设备；AAR 两种原生库均提供。
            abiFilters += "armeabi-v7a"
            abiFilters += "arm64-v8a"
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")

    // 播放内核：FSPlayer AAR（由 fsplayer.gradle.kts 在配置期解析并下载到 libs/）。
    // 上游内核更新后重新构建即自动换用新版本，无需改代码。
    implementation(files("libs/fsplayer.aar"))

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
