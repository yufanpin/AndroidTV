# FSPlayer 内核迁移说明（TiviMateLite / `fsplayer` 分支）

- 更新日期：2026-12-08
- 分支：`fsplayer`（基于 `main`）
- 内核来源：<https://github.com/yufanpin/fsplayer>（`debugly/fsplayer` 的 fork，与上游同步）
- 结论一句话：**本次迁移采用「构建期自动解析上游最新 Release 并下载 AAR」的方式接入 FSPlayer 内核，
> 渲染后端显式锁定 OpenGL ES 3，绕开了旧版 FSPlayer 的 Vulkan-only 限制；上游内核更新后无需改代码，
> 重新触发云端编译即产出含最新内核的 APK。**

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
| 依赖方式 | **不走 Maven 坐标**。`app/fsplayer.gradle.kts` 在 Gradle 配置期调 GitHub API 解析 `debugly/fsplayer` 最新正式版 Release，下载 `fsplayer-<tag>.aar` 到 `app/libs/fsplayer.aar` |
| 删除 | `app/libs/ijkplayer-cmake-release.aar`（10MB 二进制，已从版本库移除） |
| 渲染后端 | 新增 `video-renderer=opengl` 选项 |
| 熔断加固 | 新增 `playerUnavailable` 标志：构造失败不再上报 `onError`，避免递归重试风暴 |
| 无需改动 | `MainActivity.kt`、`ChannelSwitcher.kt`、`ReadyStallWatch.kt` 等均只调用 `PlayerManager` 封装 API |

改动文件：
- `app/fsplayer.gradle.kts`（新增）：版本解析 + AAR 下载 + 缓存 + `updateFsplayer` 任务
- `app/build.gradle.kts`：接入上述脚本、依赖改为 `files("libs/fsplayer.aar")`
- `app/src/main/java/com/tivimatelite/player/PlayerManager.kt`：import / 类型 / 选项前缀 / 渲染后端 / 熔断
- `app/src/test/java/com/tivimatelite/player/PlayerManagerSourceTest.kt`：断言同步 + 新增渲染后端与熔断断言
- `.github/workflows/android.yml`：`fsplayer` 分支纳入触发；构建摘要打印实际内核版本
- `.gitignore`：排除下载的 AAR 与版本标记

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

## 5. 内核版本自动跟进机制

这是本次迁移的核心诉求：**上游内核更新后，只要云端编译，出来的就是最新内核的包。**

### 工作方式

```
Gradle 配置期
  └─ app/fsplayer.gradle.kts
       ├─ 查 GitHub API：GET /repos/{repo}/releases?per_page=30
       ├─ 选版本：锁定值 → 最新正式版（排除 prerelease）→ 网络失败时回退本地缓存版本
       ├─ 下载 fsplayer-<tag>.aar → app/libs/fsplayer.aar（约 22MB，含 armeabi-v7a + arm64-v8a）
       └─ 写版本标记 app/libs/fsplayer-version.txt
```

### 配置项

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `fsplayer.version` | 空（自动） | 锁定具体 tag，设置后忽略自动解析，便于复现与排查 |
| `fsplayer.repo` | `debugly/fsplayer` | 内核仓库，可改为自己的 fork（如 `yufanpin/fsplayer`） |
| `fsplayer.allowPrerelease` | `false` | 是否接受预发布版 |
| `fsplayer.githubApiHost` | `https://api.github.com` | GitHub API 宿主，便于内网镜像 |

### 使用

```bash
# 手动刷新到上游最新内核
./gradlew :app:updateFsplayer

# 锁定到指定版本（复现问题用）
./gradlew assembleDebug -Pfsplayer.version=1.1.4
```

### 设计取舍

- **不走 Maven Central**：该仓库上只有 1.1.1，与 Releases 严重滞后，且 1.1.1 尚无 GLES3 回退。
- **AAR 不入库**：入库就固化了版本，"实时跟进"无从谈起；改为构建期下载 + 版本标记文件，
  同时 CI 摘要打印本次实际使用的内核版本，便于溯源。
- **缓存复用**：版本未变则不重复下载 22MB，避免每次构建都对 GitHub API 施压。
- **离线兜底**：网络不可用且本地已有 AAR 时，回退到本地记录版本，不阻断构建。

---

## 6. 已知限制

1. **首次构建必须联网**（需访问 GitHub API 与 Release 资产）。
2. **Release 资产名变化**需同步 `app/fsplayer.gradle.kts` 中的匹配规则（当前按 `.aar` 后缀匹配，
   不写死具体文件名，对上游改名有一定容忍度）。
3. **Vulkan 直出未启用**：若后续在 S905L3 实机确认 Vulkan + AHB 可用，可将
   `OPT_VIDEO_RENDERER` 改为 `"auto"` 走 Vulkan 硬解直出（上游保证失败会回退 ES3，风险可控）。
4. **`fsplayer.repo` 默认指向上游 `debugly/fsplayer`**：若希望优先使用自己的 fork，
   在 `gradle.properties` 里设 `fsplayer.repo=yufanpin/fsplayer` 即可
   （前提是该 fork 已发布 Release 资产）。

---

## 7. 复现步骤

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

# 4) 观察渲染后端与播放状态
adb -s 127.0.0.1:16384 logcat -d | grep -E "PlayerManager|FSPlayer|gles|vulkan"
```

---

## 8. 相关提交

| commit | 说明 |
|---|---|
| `6f84d26` | （历史）迁移到 FSPlayer 1.1.1，实验分支 |
| `a6bc9b5` | （历史）加固：容忍构造失败不崩溃 |
| `c82db30` | （历史）回退到 IJKPlayer AAR |
| 本分支 | 再次迁移 FSPlayer：构建期自动解析上游版本 + 显式 GLES3 渲染后端 + 熔断加固 |
