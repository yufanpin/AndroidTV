# TiviMateLite

Android TV IPTV 播放器，面向晶晨 S905L3（2GB RAM、Android 9）等低端机顶盒。
像素级致敬 TiviMate 的操作体验，目标常驻内存 ≤60MB、秒切台、不掉帧。

> **播放内核：FSPlayer**（debugly/fsplayer，ijkplayer 的活跃维护后继，基于 FFmpeg 8.x）。
> 渲染后端显式指定 **OpenGL ES 3**（`video-renderer=opengl`），不依赖 Vulkan，
> 可在无 Vulkan 驱动的设备（含 S905L3 机顶盒、MuMu 模拟器）上正常出画。
>
> **内核源码同仓**：FSPlayer 以 git submodule 形式放在 `app/fsplayer-kernel`，
> 云端 CI 直接从这份源码编译出内核 AAR。更新内核 = 推进 submodule 指针，
> 重新触发云端编译，产出的 APK 即为那份源码的内核——不受上游 Release 发布节奏影响。

---

## 功能特性

| 特性 | 说明 |
|---|---|
| 左右键切源 | 上下键换台；左右键在当前频道的多条线路间循环切换（300ms 防抖，悬浮显示"线路 x/N"） |
| 智能线路记忆 | 播放成功记录域名，切台 / 故障转移时优先选记忆中可播放的源，失败自动移除 |
| 多源自动故障转移 | 当前源出错 / 加载超时 / 缓冲超时 / 播放结束 → 依次尝试该频道其它源；单源频道退化为重试 |
| 加载超时保护 | 15s 内未 READY → 自动切下一源 |
| 缓冲超时 | BUFFERING 且播放中持续 35s → 切下一源 |
| Ready-stall 监控 | READY 但位置与缓冲均停滞 300s → 切源（60s 预热 + 300s 恢复冷却） |
| 退后台自动恢复 | `onStop` 暂停后回到前台自动重放当前源（直播流 pause 久了缓冲已失效，重新 prepare 更可靠） |
| 无画面自愈 | 期望播放却既没画面也没流量持续 15s → 自动重播当前源；连续 3 次无效则停止，避免无限重播 |
| 上次播放记忆 | 重启后恢复上次频道及其线路 |
| 换台浮层 | 换台/输号时左下角显示补零序号 + 台名 + `共 N 个频道 · 线路 x/y`，2.4s 自动淡出；数字输入预览用琥珀色强调条，并即时提示"无此频道" |
| 音频增益（Web 可调） | Web 后台滑块调增益（1.00–3.00 倍，默认 1.60）：avfilter `volume + alimiter` 抬响度且不削波；保存即重播当前频道生效并持久化到 `audio_prefs` |
| 解码模式可切换 | Web 后台「硬解优先 / 仅软解」两档，落盘 `decoder_prefs`，切换即重播当前频道生效。只做两档：`mediacodec=1` 只是"允许硬解"，不支持时内部必回退软解，外部无法强制 |
| Web 后台 | NanoHTTPD（端口 5220）：切换内置/自定义源、增删源、粘贴源、音频增益、解码模式、开机自启开关、实时日志 |
| 文件日志持久化 | 写入 `cacheDir/tivimate_diag.txt`（512KB 上限），含未捕获异常处理器，ADB 断开后仍可拉取 |
| 内存日志 | `AppLogStore` 环形缓冲 500 行，供 Web 后台实时查看 |
| 网速悬浮层 | 每秒刷新实时下行速率 |
| 心跳日志 | 每 10s 写一条 `HEARTBEAT`，用于判定进程存活 |
| 开机自启 | `BootReceiver` + Web 后台开关 |

---

## 快速开始

### 使用 GitHub Actions 构建

1. 把项目推送到 GitHub 仓库。
2. 打开仓库 `Actions` → 自动触发 `Android CI`。
3. 等待任务完成后下载 `TiviMateLite-debug-apk` artifact。
4. 解压得到 `app-debug.apk`。

CI 配置（`.github/workflows/android.yml`）分两个 job：

| Job | 作用 |
|---|---|
| `build-kernel` | 拉取内核 submodule → 下载 FFmpeg/ass/yuv 的 Android 预编译库 → NDK `r27c` + CMake `3.22.1` 编译出 `fsplayer-release.aar` |
| `debug-apk` | 下载上一步的 AAR → 构建 debug APK 并运行单元测试 |

推送 `main` / `master` / `fsplayer`、开 PR 或手动触发。
产物 artifact：`TiviMateLite-debug-apk`（含 `app-debug.apk`）与 `fsplayer-kernel-aar`。

本地构建（需 JDK 17 + Android SDK）：

```bash
gradle assembleDebug --no-daemon --stacktrace
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

> 本地构建需要 `app/libs/fsplayer.aar` 就位：缺失时 `app/fsplayer.gradle.kts` 会自动从
> GitHub Releases 下载上游正式版；要改用本地编译的内核，见「内核版本管理」。

### 准备直播源

默认从 asset 读取：

```text
app/src/main/assets/channels.m3u
```

也可改为远程源（`app/build.gradle.kts`）：

```kotlin
buildConfigField("String", "PLAYLIST_URL", "\"http://your-server/channels.m3u\"")
```

启动时的源加载优先级（见 `RemotePlaylistRepository.buildCandidateUrls()`）：

1. `BuildConfig.PLAYLIST_URL`（若已配置）
2. 本机 Web 后台候选：`http://<ip>:5220/channels.m3u`、`http://<ip>:5220/playlist`
   （随后回退 `127.0.0.1` 的同一路径）——后台会按"内置 / 自定义源"模式返回生效播放列表
3. asset 兜底：`app/src/main/assets/channels.m3u`

示例：

```m3u
#EXTM3U
#EXTINF:-1 tvg-name="CCTV 1" tvg-logo="https://example.com/logo.png" group-title="Test",CCTV 1
http://example.com/live/cctv1.m3u8
```

> 同名频道会合并为一个"频道组"，其下多个 URL 即为可切换的"线路"。

### 安装到机顶盒

```bash
adb connect BOX_IP:5555
adb install -r app-debug.apk
adb shell monkey -p com.tivimatelite 1
```

---

## 按键映射

| 按键 | 动作 |
|---|---|
| 上 / 下 | 换台（300ms 防抖） |
| 左 / 右 | 切换当前频道线路（300ms 防抖，悬浮显示"线路 x/N"） |
| 数字键 0-9 | 数字选台（最长 4 位，900ms 无输入后确认） |
| MENU / SETTINGS / INFO | 切换后台诊断浮层（显示 IP / 后台地址 / 生效源，4s 自动隐藏） |
| OK / ENTER | 已消费（无动作） |

---

## 核心架构

```
MainActivity（唯一 Activity）
  ├─ dispatchKeyEvent：上下换台、左右切源、数字选台、MENU 切诊断浮层
  ├─ SurfaceHolder.Callback → PlayerManager.setSurface(holder.surface)
  │     （直接绑定 holder.surface，绕过 Amlogic phantom-surface bug）
  ├─ PlayerManager.Events：onError→移除记忆域名并切下一源；
  │     STATE_READY→取消超时/启动 ready-stall 监控/记录可播放域名
  ├─ ChannelLoader：拉取→分组→按上次播放恢复选中
  ├─ ChannelSwitcher：选源 + 多源故障转移
  ├─ ReadyStallWatch：ready-stall / 网速 / 心跳 / 播放列表变更监听
  └─ InputHandler：数字选台缓冲与防抖

PlayerManager（object，全局单例 FSPlayer）
  ├─ 懒构造 + 原生库加载失败永久置位 + playerUnavailable 熔断（避免重试风暴）
  ├─ play()：reset → applyOptions → setSurface → setDataSource → prepareAsync
  │     （FSPlayer 的 reset() 会重建 native 实例，选项必须在 reset 之后下发）
  └─ 状态机 IDLE / BUFFERING / READY / ENDED（由 FSPlayer 回调驱动）

ChannelSwitcher
  ├─ 频道切换（上下）与线路切换（左右）各自 300ms 防抖
  ├─ 智能选源（记忆域名优先）
  ├─ 15s 加载超时 / 35s 缓冲超时 / 单源重试（最多 3 次，间隔递增 5-15s）
  └─ playNextSourceForCurrentChannel()：优先切到记忆中的好域名

PlayableHostStore      （SharedPreferences `playable_hosts`）
  └─ addHost / removeHost / getHosts / extractHost（记录可播放域名）

PlaybackHistoryStore   （SharedPreferences `playback_history`）
  └─ 记录上次频道名 / 线路索引 / URL，用于重启恢复

PlaylistStore          （SharedPreferences `playlist_admin`）
  └─ 内置/自定义源模式、自定义源增删选、粘贴源内容、配置指纹

AudioGainPrefs         （SharedPreferences `audio_prefs`）
  └─ 音频增益读写；范围与钳位复用 PlayerManager.clampAudioGain（单一真源）

ReadyStallWatch
  ├─ ready-stall 检测（READY 停滞 → 切源）
  ├─ 播放列表变更监听（配置指纹变化 → 热重载）
  ├─ 音频增益监听（轮询 audio_prefs，变化 → 通知重播当前频道）
  ├─ 网速监控（每秒）
  └─ 心跳（每 10s）

LocalAdminServer / LocalAdminServerManager （NanoHTTPD, 端口 5220）
  └─ Web 后台 + `/channels.m3u` 供本机回环拉取

FileLogStore（cacheDir/tivimate_diag.txt）/ AppLogStore（内存 500 行环形缓冲）
```

### 包结构（`com.tivimatelite`）

| 文件 | 职责 |
|---|---|
| `SplashActivity.kt` | 启动闪屏，约 900ms 后跳转 MainActivity |
| `MainActivity.kt` | 唯一 Activity：按键分发、切台/切源、故障转移、ready-stall 监控 |
| `BootReceiver.kt` | 开机自启广播（受 Web 后台开关控制） |
| `model/Channel.kt` | 频道数据类（name, logoUrl, groupName, streamUrl） |
| `parser/M3U8Parser.kt` | 流式 M3U8 解析器（`BufferedReader.lineSequence()` + Kotlin Flow） |
| `player/PlayerManager.kt` | **全局单例 FSPlayer 封装** + 播放选项 + 状态机 + 事件回调 |
| `player/PlayableHostStore.kt` | 智能线路记忆（可播放域名集合） |
| `player/PlaybackHistoryStore.kt` | 上次播放频道/线路持久化 |
| `switcher/ChannelSwitcher.kt` | 选源、切台/切源防抖、多源故障转移、加载/缓冲超时 |
| `monitor/ReadyStallWatch.kt` | ready-stall、网速、心跳、播放列表变更监听 |
| `input/InputHandler.kt` | 数字选台缓冲（防抖 900ms）与悬浮层 |
| `loader/ChannelLoader.kt` | 拉取 + 同名合并为频道组 + 恢复上次选中 |
| `data/RemotePlaylistRepository.kt` | 远程/本机候选源探测与拉取 |
| `util/HttpFetcher.kt` | HTTP 拉取工具 |
| `web/LocalAdminServer.kt` | NanoHTTPD Web 后台（端口 5220）：路由 + 状态快照，页面在 `assets/web/` |
| `assets/web/` | 后台前端：`index.html` / `logs.html` / `admin.css` / `app.js` / `logs.js` |
| `web/LocalAdminServerManager.kt` | 后台生命周期与候选 URL |
| `web/PlaylistStore.kt` | 直播源管理模式（内置 / 自定义 / 粘贴） |
| `web/AudioGainPrefs.kt` | 音频增益持久化（SharedPreferences `audio_prefs`），供 Web 后台调节 |
| `web/BootPrefs.kt` | 开机自启开关 |
| `web/FileLogStore.kt` | 文件日志（`cacheDir/tivimate_diag.txt`）+ 未捕获异常处理器 |
| `web/AppLogStore.kt` | 内存环形缓冲日志（500 行），供 Web 后台查看 |

### 播放内核（FSPlayer）选项

在 `PlayerManager.applyOptions()` 中设置（category：1=FORMAT, 2=CODEC, 4=PLAYER）：

- **PLAYER（渲染后端）**：`video-renderer=opengl` —— 显式走 OpenGL ES 3，绕开 Vulkan 初始化
  及其失败回退路径。目标机 S905L3 盒子普遍无 Vulkan HAL，用 `auto` 会先试 Vulkan 再回退，
  拖慢起播且产生误导性告警
- **PLAYER**：`mediacodec` 与 `mediacodec-all-videos/-avc/-hevc/-mpeg2/-mpeg4` 硬解，
  `mediacodec-handle-resolution-change`（分辨率切换），`framedrop`（丢帧策略），
  `overlay-format=RV32`，`packet-buffering=0`（低延迟）
  —— 其中 `mediacodec` 由后台的**解码模式**控制：`auto` 置 1、`sw` 置 0（其余 mediacodec-* 仅在 auto 下设置）
- **FORMAT**：`user_agent=SYTV/1.6`，`probesize` / `analyzeduration`，
  `reconnect=1`（自动重连）
- **PLAYER（音频增益）**：`af=volume=<gain>,alimiter=limit=0.95:attack=5:release=50:level=0`
  ——增益 >1.0 时挂载：`volume` 先整体抬电平，`alimiter` 再把峰值砖墙限幅在 0.95 防削波；
  `gain<=1.0` 直通不挂滤镜（默认 1.60，范围 1.00–3.00，见 `buildAudioFilterChain()`）
- **CODEC**：`skip_loop_filter=48`（解码加速）

> 未在 `libfsplayer.so` 中注册的选项会被 `av_opt_set_dict` 静默忽略，故代码中已剔除无效项；
> 上述选项名均已逐一在 so 内核对存在。

### 内核版本管理

内核源码以 **git submodule** 形式引入 `app/fsplayer-kernel`（默认指向 `yufanpin/fsplayer`），
云端 CI 分两个 job：

| Job | 作用 |
|---|---|
| `build-kernel` | 拉取 submodule（含 FFToolChain 嵌套子模块）→ 下载 FFmpeg/ass/yuv 的 Android 预编译库 → NDK 编译出 `fsplayer-release.aar` |
| `debug-apk` | 下载上一步的 AAR → 构建 App APK 并跑单元测试 |

因此**更新内核的流程**是：

```bash
cd app/fsplayer-kernel
git fetch origin && git checkout origin/main   # 跟到内核最新源码
cd ../..
git add app/fsplayer-kernel && git commit -m "chore(kernel): 更新 FSPlayer 到 <版本>"
git push origin fsplayer                        # 云端编译出新内核的 APK
```

`app/fsplayer.gradle.kts` 只负责「确保 `app/libs/fsplayer.aar` 存在」：
CI 已经把源码编译的 AAR 放到位时直接使用（不联网）；AAR 缺失时回退到
GitHub Releases 下载上游最新正式版，保证任何人 clone 下来都能直接构建。

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `fsplayer.version` | 空（自动） | 锁定下载版本；仅在走下载路径时生效 |
| `fsplayer.repo` | `debugly/fsplayer` | 下载路径的内核仓库，可改为自己的 fork |
| `fsplayer.allowPrerelease` | `false` | 是否接受预发布版 |

需要手动刷新下载路径的内核：`gradle :app:updateFsplayer`

### 关键设计

- **单 FSPlayer 实例**：切台/切源只 `reset()` + 重新 `setDataSource` + `prepareAsync`，不重建播放器。
  注意 FSPlayer 的 `reset()` 会重建 native 实例，因此全部选项必须在 `reset()` 之后重新下发，
  否则渲染后端与解码参数会退化为默认值。
  唯一例外是**退后台回前台**：实测 HEVC 4K 在 surface 重建后只 prepare 会得到"READY 但不出帧"的半死状态，
  故恢复时先 `release()` 再重放（见上文「功能特性」表的"退后台自动恢复"）
- **SurfaceView**：裸 `SurfaceView`（`setZOrderMediaOverlay(true)`），直接绑定 `holder.surface`，消除切台黑闪
- **纯黑背景**：`#000000`，无动画过渡
- **硬解/原生库异常**：只记录日志不崩溃；原生库加载失败永久置位，避免重试风暴
- **非削波音频增益**：增益走 avfilter `volume + alimiter` 链（而非直接放大 PCM），峰值被砖墙限幅在 0.95，避免爆音
- **Ready-stall 兜底**：应对 HLS timeline 不连续导致 `currentPosition` 卡死

---

## 调试命令

### 基础检查

```bash
adb shell dumpsys meminfo com.tivimatelite
adb shell top -o PID,CPU,RES,ARGS | grep tivimatelite
```

### 功能验证

应用日志统一走 logcat tag **`TiviMateLite`**（消息内再带类名前缀，如 `PlayerManager:`、
`MainActivity:`）；文件日志走 tag `FileLogStore`。

> 注意：`adb logcat -s PlayerManager MainActivity` **无效**——这两个是消息前缀而非 logcat tag，
> 按 tag 过滤抓不到。要先按 tag 过滤再在消息里找关键字：

```bash
# 切源（左右键）
adb logcat -s TiviMateLite | grep "Manual source switch"

# 加载超时
adb logcat -s TiviMateLite | grep "Load timeout"
# → "MainActivity: Load timeout (15000ms), trying next source"

# 线路记忆
adb logcat -s TiviMateLite | grep "playable hosts"
# → "MainActivity: Removed failed host from playable hosts: http://..."

# 音频增益（Web 后台保存后，链路顺序如下）
adb logcat -s TiviMateLite | grep "audioGain"
# → "AudioGainPrefs: Audio gain set to 2.2"
#   "PlayerManager: audioGain -> 2.2"
#   "MainActivity: Audio gain -> 2.2, replaying current source"
#   "PlayerManager: play url=... audioGain=2.2"

# 内核侧渲染后端与零拷贝计数（FSPlayer 原生日志，不走 TiviMateLite tag）
adb logcat -s FSGLESRenderer FSPlayer
# → "FSGLESRenderer: OES setup: essl3=1 legacy=1 shader=300 mediacodec=1"
#   "FSGLESRenderer: MediaCodec OES consumed: oes_frames=300 cpu_uploads=0"   ← 硬解零拷贝
#   "FSGLESRenderer: software upload: oes_frames=0 cpu_uploads=1"              ← 已切软解

# 设备端日志文件（ADB 断开后仍可用）
adb shell cat /data/data/com.tivimatelite/cache/tivimate_diag.txt
```

### Web 后台

在浏览器打开 `http://<盒子IP>:5220/`（避免 ADB，直接局域网访问）。
经 ADB 转发时：

```bash
adb forward tcp:5220 tcp:5220
# 然后访问 http://127.0.0.1:5220/
```

后台页面与样式脚本已从 Kotlin 字符串抽离到 `app/src/main/assets/web/`，服务端只保留路由与数据：

| 资源 / 路由 | 说明 |
|---|---|
| `GET /`、`GET /logs` | 控制台首页、运行日志页（`index.html` / `logs.html`） |
| `GET /admin.css`、`/app.js`、`/logs.js` | 静态资源，白名单路由，无任何 CDN / 远程字体依赖 |
| `GET /api/state` | 状态快照 JSON：模式、源列表、增益区间、解码模式、自启、内置频道数、端口、版本 |
| `POST /mode`、`/source/add`、`/source/add-content`、`/source/select`、`/source/delete`、`/audio/gain`、`/decoder/mode`、`/boot/toggle`、`/logs/clear` | 写操作。带 `Accept: application/json` 时返回 JSON；普通表单提交仍 302 跳转，旧链接与 curl 继续可用 |
| `POST /source/detail`、`/source/update` | 编辑自定义源：`detail` 回填名称/地址/粘贴内容，`update` 落盘并触发节目单热重载 |
| `GET /channels.m3u`、`/playlist` | 生效节目单（播放器与本机回环拉取） |
| `GET /logs/raw` | 内存日志纯文本，日志页每 2s 轮询 |

控制台为深/浅色自适应响应式布局，交互走同源 fetch 无刷新提交；`/api/state` 刻意不触发远程源拉取，
避免轮询被网络超时拖慢。

后台首页提供**音频增益**滑块（`POST /audio/gain`，字段 `gain`，范围 1.00–3.00）：

- 保存后落盘 `audio_prefs`；`ReadyStallWatch` 约每 1.2s 轮询，检测到变化即重播当前频道使新增益生效
  （FSPlayer 的 `af` 选项只在 prepare 时读取，播放中不重播不生效）；未播放时于下次播放生效。
- 越界值自动钳位（`>3.00→3.00`、`<1.00→1.00`）；非法/空输入被忽略并记一条 `audio/gain ignored` 警告。
- 开机先应用持久化增益再首次 prepare，确保开机首个频道即带正确滤镜。

### 编辑自定义源

后台「自定义源」列表每一行都有**编辑**按钮，点开即在行内展开编辑面板：

- 粘贴源可改**名称**与**节目单内容**（内容原文回填，保存时整段覆盖）；
- 远程源可改**名称**与 **M3U 地址**；
- 内容/地址留空表示**保留原值**（只改名称不必重传整段节目单）；
- **源类型不可更改**（粘贴 ⇄ 远程），需要换类型请删除后重建；
- 保存后 `PlaylistStore` 落盘，播放列表指纹随之变化，`ReadyStallWatch` 立即重载节目单并重播当前频道；
- 编辑器里的输入会实时保留，20s 的状态轮询不会把正在编辑的内容冲掉。

对应接口：`POST /source/detail`（参数 `id`）与 `POST /source/update`（参数 `id`、`name`，粘贴源传 `content`，远程源传 `url`；后两者留空即保留原值）。

### 长测与恢复

```bash
# ADB over TCP 约 3 分钟无活动断开，长测必开 keepalive
powershell -c "while(1){sleep 5; adb shell echo alive > $null}"

# 恢复命令
adb shell am force-stop com.tivimatelite
adb shell pm clear com.tivimatelite
adb uninstall com.tivimatelite
```

---

## 构建约束

- AGP 8.7.3 + Kotlin 2.0.21，Gradle 8.10.2
- `compileSdk = 35`、`targetSdk = 28`（Android 9）、`minSdk = 24`
- `abiFilters`：`armeabi-v7a` + `arm64-v8a`（内核 AAR 编译时经 `-PabiFilters=arm64-v8a,armeabi-v7a` 指定）
- ViewBinding + BuildConfig 均已开启，JVM target 17

### 主要依赖

| 依赖 | 版本 | 用途 |
|---|---|---|
| `androidx.core:core-ktx` | 1.13.1 | Kotlin 扩展 |
| `androidx.appcompat:appcompat` | 1.7.0 | AppCompat |
| `fsplayer.aar` | 跟随 submodule 源码 | **播放内核**（云端 CI 从 `app/fsplayer-kernel` 源码编译，见「内核版本管理」） |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | 1.9.0 | 协程 |
| `org.nanohttpd:nanohttpd` | 2.3.1 | Web 后台 |

---

## 已知问题

### 换核后已实测（MuMu 12 / Android 12 / x86_64，ARM 转译）

FSPlayer 内核迁移后逐条复测原有问题，结论如下：

| 原问题 | 现状 | 依据 |
|---|---|---|
| **HEVC 4K 硬解不稳定**（旧 IJK 下"有声音无画面"、logcat 刷 `SDL_AMediaCodecJava_dequeueOutputBuffer: Exception`） | **未复现**。硬解下 `北京卫视4K` / `广东卫视4K` 均正常出画，`oes_frames=300 cpu_uploads=0`（MediaCodec 零拷贝） | 换核后该报错路径已不存在；FSPlayer 的 GLES3 后端对 MediaCodec 帧走 OES 直采，不经旧 IJK 的 dequeue 异常路径 |
| **HLS timeline 不连续**（`fmt=ts2hls` 源 `currentPosition` 卡住） | **未复现**。内置播放列表 187 条线路**全部**是 `fmt=ts2hls` 格式，实测各频道 `currentPosition` 正常推进、看门狗未触发 | 见下方「当前播放列表」说明 |
| 单源频道重试 | 逻辑未变（5-15s 递增重试，最多 3 次）。实测单源频道 `广东卫视4K`（1/1）正常播放 | — |

### 仍需真机验证（MuMu 无法覆盖）

- **S905L3 真机的 Vulkan 与 AHB 能力**：本项目显式 `video-renderer=opengl`，不依赖 Vulkan，
  因此无论真机有无 Vulkan HAL 都能出画；但**未在真机上确认过**具体表现。
- **真机 RAM 占用**：项目目标 ≤60MB。模拟器实测 TOTAL PSS 178MB，但那是 x86_64 上的
  ARM 转译开销（libhoudini）所致，**不代表真机 ARM 路径的真实占用**，需在 S905L3 上实测。
- **真机 HEVC 4K 硬解稳定性**：模拟器为软件 MediaCodec 仿真，真机硬解行为可能不同。

### 设计上的已知限制

- **单源频道**：所有源失败后按 5-15s 递增间隔重试，最多 3 次，之后放弃直到用户切台。
- **数字选台 900ms 提交窗口**：超过 900ms 无输入即按当前已输入的数字切台。
  连续按数字键需在 900ms 内完成（遥控器连按通常满足）。
- **ADB over TCP 约 3 分钟无活动断开**：长测需后台 keepalive。

### 当前播放列表

`app/src/main/assets/channels.m3u` 为**简化的两列 CSV**（非标准 M3U），格式：

```text
频道名,直播地址
```

例如：

```text
CCTV-01,http://example.com/live/cctv1.m3u8?fmt=ts2hls
CCTV-01,http://example.com/live/cctv1-backup.m3u8
```

同名频道自动合并为一个「频道组」，其下多条地址即为可切换的「线路」；
内置列表共 **76 个频道组 / 187 条线路**，其中 17 个频道为单源（仅 1 条线路）。

---

## 开发约定

- 仓库根目录 `要求.txt` 为原始架构需求文档（历史，播放内核已由该文档描述的 ExoPlayer 迁移为 IJKPlayer，再迁移为 FSPlayer）
- `AGENTS.md` 为面向 AI/开发者的精简指南
- **PowerShell 中 `$pid` 为只读自动变量**，不可赋值，改用 `$currentProcId` 等
- 修改 `app/build.gradle.kts` 中的 `PLAYLIST_URL` 切换远程直播源
