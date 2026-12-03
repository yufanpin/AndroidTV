plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * 内置订阅源地址（**可选覆盖**）。
 *
 * 默认留空：app 使用内嵌的 Go 解析内核（`migu-local://builtin`），解析在进程内完成，
 * 不依赖任何外部服务与 IP，换机器 / 换网络 / 换盒子都不需要改这里。
 *
 * 只有在"想接独立部署的 migu-lnss 服务"时才填，例如：
 *   模拟器 → http://10.0.2.2:5560/list?token=...
 *   机顶盒 → http://<服务器IP>:5560/list?token=...
 * 也可以构建时用 `-PmiguListUrl=...` 覆盖而不用改代码。
 */
val miguListUrl: String = (project.findProperty("miguListUrl") as String?)
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?: ""

android {
    namespace = "com.tivimatelite"
    compileSdk = 35

    defaultConfig {
        // 包名与 main 分支区分：main 上是 com.tivimatelite，本分支加 .migu 后缀，
        // 这样两套 APK 可以在同一台设备/模拟器上共存，不会因签名或包名冲突互相覆盖。
        // 注意 namespace 保持 com.tivimatelite 不变（源码包路径不动），只改 applicationId。
        applicationId = "com.tivimatelite.migu"
        // 播放内核（IJKPlayer AAR）minSdk 为 21；S905L3 设备为 Android 9，无碍。
        minSdk = 24
        targetSdk = 28
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "PLAYLIST_URL", "\"\"")
        buildConfigField("String", "MIGU_LIST_URL", "\"$miguListUrl\"")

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

    // 播放内核：IJKPlayer（debugly/ijkplayer k0.8.9 预编译 AAR，自带 armeabi-v7a/arm64-v8a .so）。
    // 替代 Vulkan-only、在无 Vulkan 设备上无法构造的 FSPlayer。
    implementation(files("libs/ijkplayer-cmake-release.aar"))

    // 咪咕解析内核（Go / gomobile 产物）：由 CI 的 migu-aar 作业先编译再编 APK。
    // 本地直接跑 gradlew 前需先执行 `gomobile bind -o app/libs/migu.aar .`，否则缺类编译失败。
    implementation(files("libs/migu.aar"))

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
