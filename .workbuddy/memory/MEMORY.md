# 项目长期记忆 — 电视播放器（TiviMateLite / AndroidTV）

## 项目定位
- 仓库：`https://github.com/yufanpin/AndroidTV`（本地克隆于 `C:\Users\yu\Desktop\github仓库\电视播放器`）
- 应用：TiviMateLite，Android TV IPTV 播放器，包名 `com.tivimatelite`
- 目标设备：晶晨 S905L3（Mali-G31，Android 9，2GB RAM），目标常驻内存 ≤60MB
- UI 约束：纯 Kotlin + XML ViewBinding，**禁止 Jetpack Compose / WebView**；纯黑背景 #000000，无动画过渡

## 播放内核架构（2026-12-08 起）
- 内核：**FSPlayer**（`debugly/fsplayer` 的 fork → `yufanpin/fsplayer`）
- 内核源码以 **git submodule** 放在 `app/fsplayer-kernel`（含嵌套子模块 FFToolChain）
- **渲染后端必须显式 `video-renderer=opengl`**：目标机普遍无 Vulkan HAL；`auto` 会先试 Vulkan 再回退，拖慢起播且产生误导性告警
- 旧版 FSPlayer（1.1.1）Android 端只有 Vulkan 路径、无 GLES 回退，这是历史上回退 IJK 的原因；1.1.2+ 已修复
- API 映射：`tv.danmaku.ijk.media.player.IjkMediaPlayer` → `com.debugly.fsplayer.player.FSPlayer`（接口签名与监听器几乎完全一致）
- ⚠️ **FSPlayer 的 `reset()` 会重建 native 实例**，选项必须在 `reset()` 之后重新下发，否则渲染后端与解码参数退化为默认值

## 构建约定（重要）
- **只在云端编译（GitHub Actions），不在本地编译**。本地只改代码
- CI 两 job：`build-kernel`（NDK r27c + CMake 3.22.1 从 submodule 源码编 AAR）→ `debug-apk`（构建 App + 单测）
- 编译内核所需版本：NDK `r27c`、CMake `3.22.1`、Gradle 8.13、AGP 8.13.1（内核工程侧）
- FFToolChain 提供 FFmpeg/libass/libyuv 的 **Android 预编译**产物，CI 只下载不编译 FFmpeg 源码
- 内核 ABI：arm64-v8a + armeabi-v7a（`-PabiFilters=arm64-v8a,armeabi-v7a`）
- **更新内核 = 推进 submodule 指针 → 推送 → 云端编译**，不受上游发版节奏限制
  - `cd app/fsplayer-kernel && git fetch origin && git checkout origin/main`
- `app/fsplayer.gradle.kts`：确保 `app/libs/fsplayer.aar` 就位。CI 产出则直接用；缺失时回退下载 GitHub Releases 最新正式版（保证 clone 即可构建）
  - 版本解析用 `releases/latest` 的 302 重定向，**不走 API**（匿名 API 仅 60 次/小时，CI 共享 IP 易被限流）

## 测试约定
- 纯 JVM 单测（JUnit4 + kotlinx-coroutines-test 虚拟时间），无设备依赖
- **含「源码断言」测试**：读源码文本匹配字符串（`PlayerManagerSourceTest`、`AdminFeatureSourceTest`、`SplashSourceTest`、`LocalAdminServerManagerTest`）
  - 改相关代码**必须同步更新测试里的字面量**，否则重构/改名会莫名挂测试
  - 这些相对路径以 `app/` 模块目录为工作目录解析

## 调试环境
- adb：`C:\Users\yu\Desktop\platform-tools\adb.exe`（MuMu 模拟器 `emulator-5554`，Android 12 / API 32 / x86_64，**无 Vulkan 特性、无 Vulkan HAL**，支持 OpenGL ES 3.2）
- Git Bash 下调 adb 需 `export MSYS_NO_PATHCONV=1`，否则 `/sdcard/xxx` 会被路径转换
- Web 后台：`http://<盒子IP>:5220/`；接口 `/api/state`、`/audio/gain`、`/decoder/mode`、`/mode`、`/source/*`、`/boot/toggle`
- 文件日志：`/data/data/com.tivimatelite/cache/tivimate_diag.txt`

## 已修复的隐患
- **播放器不可用熔断**（`playerUnavailable`）：构造失败属不可恢复，不上报 `onError`。早期会形成 `onError → 切源 → play() → 构造失败` 的递归重试风暴（实测 13 次后才停）

## 历史教训
- 仓库里的旧文档（`要求.txt`、`TODO_HANDOFF.txt`、旧迁移报告）可能已过时，判断前先核实源码与上游实际状态
