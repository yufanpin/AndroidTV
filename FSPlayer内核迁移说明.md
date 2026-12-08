# FSPlayer 内核迁移说明（TiviMateLite / `fsplayer` 分支）

- 更新日期：2026-12-08
- 分支：`fsplayer`（基于 `main`）
- 内核来源：<https://github.com/yufanpin/fsplayer>（`debugly/fsplayer` 的 fork，与上游同步）
- 结论一句话：**本次迁移把 FSPlayer 内核源码以 git submodule 形式纳入本仓库
> （`app/fsplayer-kernel`），云端 CI 直接从这份源码编译出内核 AAR；渲染后端显式锁定
> OpenGL ES 3，绕开了旧版 FSPlayer 的 Vulkan-only 限制。更新内核只需推进 submodule 指针，
> 重新触发云端编译即产出含新内核的 APK。**

---

## 1. 与旧实验报告的差异（重要）

仓库早期存在一份 `FSPlayer迁移实验报告.md`（2026-10-14，`exp/fsplayer` 分支），其结论是
「FSPlayer 不可用」。**该结论针对的是 FSPlayer 1.1.1，现已过时**，原因如下：

| 旧报告的结论（针对 1.1.1） | 实际情况（1.1.2+ / 当前 1.1.4） |
|---|---|
| Android 端视频输出工厂只有 `SDL_VoutAndroid_CreateForVulkan` | 新增独立的 **OpenGL ES 3 渲染后端**（`ijkmedia/ijksdl/android/gles3/`），`auto` 模式下 Vulkan 初始化失败会回退 ES3 |
| 无 Vulkan 设备上 `new FSPlayer()` 抛 `OutOfMemoryError` 直接崩溃 | 显式指定 `video-renderer=opengl` 可直接走 ES3 路径，完全不碰 Vulkan 初始化 |
| 上游 AAR 发布渠道为 Maven Central 坐标 `io.github.debugly:fsplayer` | 正式分发渠道是 **GitHub Releases**（AAR 附件）；Maven Central 至今仍停在 1.1.1，与 Releases 严重滞后 |

> 上游依据：`doc/getting-started-android_en-US.md` 的 "Rendering and hardware decoding" 一节
> 与 `ijkmedia/ijksdl/android/gles3/README.md`。ES3 后端强制要求 OpenGL ES 3 上下文，
> Android 21 起可用。

---

## 2. 目标机约束与渲染后端选择

| 项 | 值 |
|---|---|
| 目标机 | 晶晨 S905L3（Mali-G31，Android 9，2GB RAM） |
| 该机 Vulkan 情况 | Mali-G31 理论支持 Vulkan 1.1，但低价 Amlogic 盒子常缺 Vulkan HAL，需真机验证 |
| 本项目选择 | **`video-renderer=opengl`**，显式走 OpenGL ES 3 |

选择 `opengl` 而非 `auto` 的理由：

1. `auto` 会先尝试 Vulkan + AHB（Android Hardware Buffer）外部内存支持，失败才回退 ES3，
   在无 Vulkan HAL 的机器上会白付一次初始化失败的代价，并产生误导性告警日志。
2. 显式 `opengl` 路径最短最稳，起播延迟最低，与旧版 IJKPlayer 的实际渲染路径一致，
   换核不改变用户可见行为。
3. 上游明确保证：`vulkan` / `auto` 两种取值在初始化失败时都会回退 ES3，因此即使将来
   放开为 `auto`，也不会退回到"无画面"。

---

## 3. 迁移改动清单

| 项目 | 内容 |
|---|---|
| 内核包名 | `tv.danmaku.ijk.media.player` → `com.debugly.fsplayer.player` |
| 主类 | `IjkMediaPlayer` → `FSPlayer` |
| 内核源码 | **git submodule**：`app/fsplayer-kernel` → <https://github.com/yufanpin/fsplayer>（含 FFToolChain 嵌套子模块） |
| 依赖方式 | 云端 CI 从 submodule 源码编译出 `fsplayer-release.aar`（NDK r27c + CMake 3.22.1，ABI：arm64-v8a + armeabi-v7a），App 依赖 `app/libs/fsplayer.aar` |
| 兜底路径 | `app/fsplayer.gradle.kts`：AAR 缺失时回退下载 GitHub Releases 最新正式版，保证 clone 即可构建 |
| 删除 | `app/libs/ijkplayer-cmake-release.aar`（10MB 二进制，已从版本库移除） |
| 渲染后端 | 新增 `video-renderer=opengl` 选项 |
| 熔断加固 | 新增 `playerUnavailable` 标志：构造失败不再上报 `onError`，避免递归重试风暴 |
| 无需改动 | `MainActivity.kt`、`ChannelSwitcher.kt`、`ReadyStallWatch.kt` 等均只调用 `PlayerManager` 封装 API |

改动文件：
- `app/fsplayer-kernel`（新增 submodule）：FSPlayer 内核源码
- `app/fsplayer.gradle.kts`（新增）：AAR 就位逻辑（本地优先，下载兜底）
- `app/build.gradle.kts`：接入上述脚本、依赖改为 `files("libs/fsplayer.aar")`
- `app/src/main/java/com/tivimatelite/player/PlayerManager.kt`：import / 类型 / 选项前缀 / 渲染后端 / 熔断
- `app/src/test/java/com/tivimatelite/player/PlayerManagerSourceTest.kt`：断言同步 + 新增渲染后端与熔断断言
- `.github/workflows/android.yml`：新增 `build-kernel` job（源码编译内核）+ `debug-apk` job 消费其产物
- `.gitignore`：排除下载的 AAR、版本标记与 submodule 内部构建产物

---

## 4. 功能保全对照

迁移后原有功能**逐项保留**，无删减：

| 功能 | 保全方式 |
|---|---|
| 硬解 / 软解切换 | `mediacodec` + `mediacodec-all-videos/-avc/-hevc/-mpeg2/-mpeg4` + `mediacodec-handle-resolution-change` 全部保留，选项名已在 `libfsplayer.so` 内核对存在 |
| 音频增益（不削波） | `af=volume=<gain>,alimiter=limit=0.95:...` 保留；已确认 `libfsplayer.so` 内含 `volume` / `alimiter` / `dynaudnorm`（avfilter 已启用） |
| 直播低延迟 | `packet-buffering=0` 保留 |
| 丢帧策略 | `framedrop=5` 保留 |
| 叠加层格式 | `overlay-format=RV32` 保留 |
| 断流重连 | `reconnect=1` 保留 |
| 探针参数 | `probesize` / `analyzeduration` / `user_agent=SYTV/1.6` 保留 |
| 解码加速 | `skip_loop_filter=48` 保留 |
| 状态机与事件回调 | `IMediaPlayer` 接口签名与旧 IJK 完全一致，监听器方法名逐一核对无误 |
| 切台 / 切源 / 故障转移 / ready-stall / 线路记忆 | 均只依赖 `PlayerManager` 封装，**零改动** |

### 与旧 IJK 的一个关键差异（已处理）

FSPlayer 的 `reset()` 会**释放并重建 native 实例**，旧选项不会被保留。
因此 `play()` 中的顺序必须是 `reset()` → `applyOptions()` → `setDataSource()` → `prepareAsync()`。
若沿用旧代码把 `applyOptions` 放在 `reset()` 之前，渲染后端与解码参数会全部退化为默认值
（表现为不受控的 Vulkan 回退与硬解行为）。已通过单元测试 `source_reapplies_options_after_reset` 锁定该顺序。

---

## 5. 内核源码同仓与更新流程

这是本次迁移的核心诉求：**内核源码与 App 源码放在同一个仓库，更新内核后只要云端编译，
出来的就是新内核的包。**

### 架构

```
AndroidTV 仓库
├── app/fsplayer-kernel/          ← git submodule → yufanpin/fsplayer
│   ├── FFToolChain/              ← 嵌套 submodule → MRFFToolChainBuildShell
│   │     └── 提供 FFmpeg / libass / libyuv 的 Android 预编译产物
│   └── ijkmedia/wrapper/android/ ← FSPlayer 的 AAR 工程
└── app/fsplayer.gradle.kts       ← 确保 app/libs/fsplayer.aar 就位
```

### CI 两步

```
build-kernel job
  ├─ checkout --submodules: recursive
  ├─ 安装 NDK r27c + CMake 3.22.1 + platform 35/36
  ├─ ./FFToolChain/main.sh install -p android -l 'ass yuv ffmpeg'
  │     └─ 下载 FFmpeg/libass/libyuv 的 Android 预编译产物（不编译 FFmpeg 源码）
  ├─ ./gradlew :fsplayer:assembleRelease -PabiFilters=arm64-v8a,armeabi-v7a
  └─ 产出 fsplayer-release.aar → app/libs/fsplayer.aar

debug-apk job
  ├─ 下载上一步的 AAR（artifact）
  ├─ gradle assembleDebug
  └─ gradle testDebugUnitTest
```

### 更新内核的操作

```bash
cd app/fsplayer-kernel
git fetch origin
git checkout origin/main          # 跟到内核最新源码
cd ../..
git add app/fsplayer-kernel
git commit -m "chore(kernel): 更新 FSPlayer 源码"
git push origin fsplayer           # 云端编译，产出新内核的 APK
```

### 与「下载 AAR」方案的对比

| 维度 | submodule 源码编译（当前方案） | 下载上游 Release AAR（兜底方案） |
|---|---|---|
| 内核时效性 | **跟随源码提交**，上游合并即生效 | 受上游发版节奏限制（Maven Central 至今停在 1.1.1） |
| 可定制性 | 可直接改内核源码（如调 FFmpeg 参数、加特性） | 只能用上游发布的产物 |
| 构建耗时 | 较长（NDK 编译整个 native 层，约 10–20 分钟） | 快（下载 22MB） |
| 依赖 | 需 NDK + CMake + 嵌套子模块 | 只需网络 |
| 网络依赖 | 需下载 FFToolChain 预编译库（约数百 MB） | 需下载 AAR |

当前方案以 submodule 为主路径，下载方案作为兜底（`app/fsplayer.gradle.kts` 中，
AAR 缺失时自动启用），兼顾"跟得上最新源码"与"clone 即可构建"。

---

## 6. 实测验证记录（2026-12-08）

环境：MuMu 12（Android 12 / API 32 / x86_64，ARM 转译），CI 产物 `app-debug.apk`（run `48000176690`）。
设备特性：`pm list features` **无 `android.hardware.vulkan.*`**、无 Vulkan HAL，但支持 **OpenGL ES 3.2**
与 `GL_OES_EGL_image_external_essl3`（FSPlayer ES3 零拷贝硬解路径所需）。

### 渲染后端与硬解路径

```
PlayerManager: createPlayer: FSPlayer renderer=opengl
FSGLESRenderer: OES setup: essl3=1 legacy=1 shader=300 mediacodec=1 (ES3 context, SDR only)
FSPlayer: use h264_mediacodec
FSGLESRenderer: MediaCodec OES consumed: oes_frames=300 cpu_uploads=0
```

`cpu_uploads=0` + `oes_frames` 持续增长 = MediaCodec 帧经 OES 直采上屏，**零 CPU 拷贝**，
证明 `video-renderer=opengl` 下硬解路径完整可用（不依赖 Vulkan）。

### 功能逐项验证

| 项 | 结果 | 证据 |
|---|---|---|
| 播放出画 | ✅ | CCTV-04/11/13/03、**北京卫视4K**、**广东卫视4K** 均正常出画（截图确认） |
| 上下切台 | ✅ | CCTV-04 → CCTV-11 |
| 左右切线路 | ✅ | `Manual source switch for CCTV-11 to 2/4` |
| 数字选台 | ✅ | 输入 `061` → `Playing 广东卫视4K source 1/1` |
| 解码模式切换 | ✅ | `sw` → `software upload: oes_frames=0 cpu_uploads=1`；切回 `auto` → `oes_frames=1 cpu_uploads=0` |
| 音频增益 | ✅ | `audioGain -> 2.5`，随 `play url=... audioGain=2.5` 下发内核 |
| 换台浮层 | ✅ | `06 CCTV-05+ · 共 76 个频道 · 线路 1/3` |
| 网速浮层 | ✅ | `1.85 MB/s` |
| 诊断浮层 | ✅ | `Detected IP: 10.0.2.15` / `Admin URL: http://10.0.2.15:5220/` / `Active source: 内置源` |
| 退后台恢复 | ✅ | `resume playback after background: CCTV-03` → `onPrepared` |
| 连续快速切台 | ✅ | 5 次连切 CCTV-08→09→10 依次 `onPrepared`，无崩溃 |
| Web 后台 | ✅ | `/api/state` 返回 `gain:1.6` / `decoder:"auto"`；`/audio/gain`、`/decoder/mode` 生效 |
| 崩溃 | ✅ | 全程无 FATAL / OutOfMemoryError / SIGSEGV |

### 原「已知问题」复测

| 原问题 | 结论 | 依据 |
|---|---|---|
| HEVC 4K 硬解不稳定（旧 IJK：`SDL_AMediaCodecJava_dequeueOutputBuffer: Exception`） | **未复现** | 4K 频道硬解下 `oes_frames=300 cpu_uploads=0`；FSPlayer 的 GLES3 后端不走旧 IJK 的 dequeue 异常路径 |
| HLS timeline 不连续（`fmt=ts2hls` 源 `currentPosition` 卡住） | **未复现** | 内置列表 **187 条线路全部**是 `fmt=ts2hls`；帧差法实测画面持续变化（帧1→2 变化 64.52%，帧2→3 变化 3.88%），证明时间轴在推进，ready-stall 未触发 |

### 未能覆盖的部分（需真机）

1. **S905L3 真机 RAM 占用**：项目目标 ≤60MB。模拟器实测 TOTAL PSS 178MB，但这是 x86_64 上
   ARM 转译（libhoudini）的开销，**不代表真机 ARM 路径**。
2. **真机 HEVC 4K 硬解稳定性**：模拟器的 MediaCodec 是软件仿真，真机硬解行为可能不同。
3. **真机 Vulkan / AHB 能力**：本项目显式 `opengl` 不依赖 Vulkan，故无出画风险，
   但真机上的 Vulkan 支持情况未测。

---

## 7. 已知限制

1. **CI 构建耗时明显增加**：源码编译内核需 NDK 全量编译 native 层，比下载 AAR 慢约 10–20 分钟。
2. **首次构建需下载 FFToolChain 预编译库**（FFmpeg Android universal 约 67MB + libass + libyuv），
   网络不佳时可能失败。
3. **嵌套 submodule 需递归拉取**：本地若手动编译内核，须
   `git submodule update --init --recursive`。
4. **Vulkan 直出未启用**：若后续在 S905L3 实机确认 Vulkan + AHB 可用，可将
   `OPT_VIDEO_RENDERER` 改为 `"auto"` 走 Vulkan 硬解直出（上游保证失败会回退 ES3，风险可控）。
5. **编译工具链版本需与上游对齐**：NDK `r27c`、CMake `3.22.1` 必须与
   `app/fsplayer-kernel/ijkmedia/wrapper/android/fsplayer/build.gradle` 中的
   `ndkVersion` 一致，否则 CMake 链接会失败。
6. **数字选台 900ms 提交窗口**：连续按数字键需在 900ms 内完成，否则按已输入的数字提前切台。
   遥控器连按通常满足；用 adb 逐个 `input keyevent` 测试时因每次调用有约 1s 开销，
   容易超出窗口导致数字被拆开——这是**测试方法问题，不是应用缺陷**。

---

## 8. 复现步骤

```bash
# 1) 触发云端编译（推分支或手动触发 workflow）
git push origin fsplayer
# 或在 GitHub Actions 页面手动 dispatch

# 2) 下载 CI 产出的 APK
gh run download --repo yufanpin/AndroidTV <run-id> -n TiviMateLite-debug-apk

# 3) 安装到 MuMu 模拟器
adb connect 127.0.0.1:16384
adb -s 127.0.0.1:16384 install -r app-debug.apk
adb -s 127.0.0.1:16384 shell monkey -p com.tivimatelite 1

# 4) 观察渲染后端与播放状态（注意用正确的 logcat tag）
adb -s 127.0.0.1:16384 logcat -s TiviMateLite FSGLESRenderer FSPlayer

# 期望看到：
#   "PlayerManager: createPlayer: FSPlayer renderer=opengl"
#   "FSGLESRenderer: OES setup: essl3=1 legacy=1 shader=300 mediacodec=1"
#   "FSGLESRenderer: MediaCodec OES consumed: oes_frames=300 cpu_uploads=0"
```

本地若要自行编译内核（需 JDK 17 + NDK r27c + CMake 3.22.1）：

```bash
git submodule update --init --recursive
cd app/fsplayer-kernel
./FFToolChain/main.sh install -p android -l 'ass yuv ffmpeg'
cd ijkmedia/wrapper/android
./gradlew :fsplayer:assembleRelease -PabiFilters=arm64-v8a,armeabi-v7a
# 产物拷到 App 模块
cp fsplayer/build/outputs/aar/fsplayer-release.aar ../../../libs/fsplayer.aar
```

---

## 9. 相关提交

| commit | 说明 |
|---|---|
| `6f84d26` | （历史）迁移到 FSPlayer 1.1.1，实验分支 |
| `a6bc9b5` | （历史）加固：容忍构造失败不崩溃 |
| `c82db30` | （历史）回退到 IJKPlayer AAR |
| `c26bbf1` | 迁移 FSPlayer 内核（改包名/类名、显式 GLES3 渲染后端、熔断加固） |
| `ef64454` | 修复内核 AAR 下载 404 与 API 限流（改走 `releases/download` 直链 + `releases/latest` 重定向解析版本） |
| `618beec` | 内核源码纳入 git submodule，云端从源码编译（新增 `build-kernel` job） |
