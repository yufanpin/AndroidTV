# MiguTV（migu 主线 · 纯按需解析）

Android TV IPTV 播放器，面向晶晨 S905L3（2GB RAM、Android 9）等低端机顶盒。
像素级致敬 TiviMate 的操作体验，目标常驻内存 ≤60MB、秒切台、不掉帧。

> **分支定位**：`migu` 主线 = 内置migu解析内核的发行版，应用名 **MiguTV**，
> 包名 `com.tivimatelite.migu`（可与 main / parental-control 分支并存）。
> 架构为**纯按需解析**：清单零上游请求，用户点台才解析并 302 到 CDN，
> 不依赖外部服务、不需要填 IP。

> 真机实测（Smart Box @ 192.168.10.240，adb 直连）：
>
> | 指标 | 旧版预解析 | 纯按需 |
> |---|---|---|
> | 清单加载 | 4.3s 冷 / 1.3s 热 | **45~54ms** |
> | 首次点台（冷） | 0ms（已提前解析） | **410~490ms** |
> | 再切回同台（命中 15 分钟缓存） | 1.3s 验证 | **55ms** |
> | 启动后已解析台数 | 84/84 | **4/84**（上游请求降 95%） |
>
> 连续切台 5 次全部 `onPrepared`、1280x720 出画；302 由 IJK 自动跟随，播放器无需改动。


> **播放内核：IJKPlayer**（debugly/ijkplayer k0.8.9 预编译 AAR，OpenGL ES 渲染后端，
> 自带 `armeabi-v7a` / `arm64-v8a` 原生库）。不依赖 Vulkan，可在无 Vulkan 驱动的设备
> （含 S905L3 机顶盒、MuMu 模拟器）上正常出画。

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
| 解码模式可切换 | Web 后台「硬解优先 / 仅软解」两档，落盘 `decoder_prefs`，切换即重播当前频道生效。只做两档：IJK 的 `mediacodec=1` 只是"允许硬解"，不支持时内部必回退软解，外部无法强制 |
| 内置咪咕源 | 首次启动自动播种 `migu-local://builtin` 进程内源，解析由内嵌 Go 内核（AAR）完成，装完即用、换机零配置 |
| 频道存活面板 | Web 后台展示 84 台的存活状态（绿/红/灰点 + 耗时 + 失败原因 + 检查时间），可一键重检 |
| 内核日志 | 后台可直接回看内嵌内核最近 80 行日志，排障不必连 ADB |
| Web 后台 | NanoHTTPD（端口 5221）：切换内置/自定义源、增删源、粘贴源、音频增益、解码模式、开机自启开关、实时日志、咪咕存活状态 |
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
3. 等待任务完成后下载 `TiviMateLite-debug-apk` artifact（名称保留，避免打断既有下载脚本）。
4. 解压得到 `app-debug.apk`。

CI 是两个作业串行（`android.yml`）：

1. **migu-aar**：`gomobile bind` 把 `migu.go` 编成 `app/libs/migu.aar`（Go + NDK 26.1）；
2. **debug-apk**：下载该 AAR 后 `assembleDebug` + 单元测试。

推送 `main`/`master`/`migu` 或手动 `workflow_dispatch` 触发。

**本地构建前置**：必须先自行生成 AAR，否则 Kotlin 找不到 `com.tivimatelite.migu.Migu`：

```bash
go get golang.org/x/mobile/cmd/gobind@latest
go install golang.org/x/mobile/cmd/gomobile@latest
gomobile bind -target=android/arm,android/arm64 -androidapi 24 \
  -javapkg=com.tivimatelite -o app/libs/migu.aar .
gradle assembleDebug --no-daemon --stacktrace
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

### 直播源

默认走**进程内migu源**（`migu-local://builtin`）：不联网取清单，直接由内嵌 Go 内核生成，
84 台全自动，装完即可播。首次启动播种一次，之后在 Web 后台可随意增删改。

需要接外部源时有三条路：

| 方式 | 做法 | 适用 |
|---|---|---|
| 内嵌内核（默认） | 无 | 只想看咪咕，不想维护任何服务 |
| 独立 migu-lnss 服务 | 构建时 `-PmiguListUrl=http://<ip>:5560/list?token=...` | 多台设备共用一个解析器 |
| 任意 M3U | Web 后台「添加源 → 远程地址」 | 自备源、朋友的源 |

启动时的源加载优先级（`RemotePlaylistRepository.buildCandidateUrls()`）：

1. `BuildConfig.PLAYLIST_URL`（默认空，一般不用）
2. 本机 Web 后台候选：`http://<ip>:5221/channels.m3u`、`/playlist`（随后回退 `127.0.0.1`）
   —— 后台按「内置 / 自定义源」模式返回生效清单，内嵌内核就在这里被调用
3. asset 兜底：`app/src/main/assets/channels.m3u`

示例（任意 M3U 源格式）：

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
adb shell monkey -p com.tivimatelite.migu 1   # migu 分支包名带 .migu，可与 main 分支并存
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

PlayerManager（object，全局单例 IjkMediaPlayer）
  ├─ 懒构造 + 原生库加载失败永久置位（避免重试风暴）
  ├─ play()：reset → applyOptions → setSurface → setDataSource → prepareAsync
  └─ 状态机 IDLE / BUFFERING / READY / ENDED（由 IjkMediaPlayer 回调驱动）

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

LocalAdminServer / LocalAdminServerManager （NanoHTTPD, 端口 5221）
  ├─ `/channels.m3u`：生效清单（可能来自内嵌内核或自定义源）
  ├─ `/migu.m3u`：内嵌内核直出，供局域网其它播放器订阅
  └─ `/api/migu/{status,logs,refresh}`：存活状态 / 内核日志 / 强制重检

MiguBridge（com.tivimatelite.migu）
  └─ 直接调用 app/libs/migu.aar 中的 Go 内核（`package migu`，见 migu.go）
     解析全程在本进程内：签名 → playurl → 302 跟链 → 校验 → 缓存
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
| `player/PlayerManager.kt` | **全局单例 IJKPlayer 封装** + 播放选项 + 状态机 + 事件回调 |
| `player/PlayableHostStore.kt` | 智能线路记忆（可播放域名集合） |
| `player/PlaybackHistoryStore.kt` | 上次播放频道/线路持久化 |
| `switcher/ChannelSwitcher.kt` | 选源、切台/切源防抖、多源故障转移、加载/缓冲超时 |
| `monitor/ReadyStallWatch.kt` | ready-stall、网速、心跳、播放列表变更监听 |
| `input/InputHandler.kt` | 数字选台缓冲（防抖 900ms）与悬浮层 |
| `loader/ChannelLoader.kt` | 拉取 + 同名合并为频道组 + 恢复上次选中 |
| `data/RemotePlaylistRepository.kt` | 远程/本机候选源探测与拉取 |
| `util/HttpFetcher.kt` | HTTP 拉取工具（读超时可覆盖；本机后台给 30s） |
| `migu/MiguBridge.kt` | **内嵌 Go 内核的 Kotlin 唯一入口**（buildPlaylist / statusJson / logsText） |
| `web/LocalAdminServer.kt` | NanoHTTPD Web 后台（端口 5221）：路由 + 状态快照，页面在 `assets/web/` |
| `assets/web/` | 后台前端：`index.html` / `logs.html` / `admin.css` / `app.js` / `logs.js` |
| `web/LocalAdminServerManager.kt` | 后台生命周期与候选 URL |
| `web/PlaylistStore.kt` | 直播源管理模式（内置 / 自定义 / 粘贴） |
| `web/AudioGainPrefs.kt` | 音频增益持久化（SharedPreferences `audio_prefs`），供 Web 后台调节 |
| `web/BootPrefs.kt` | 开机自启开关 |
| `web/FileLogStore.kt` | 文件日志（`cacheDir/tivimate_diag.txt`）+ 未捕获异常处理器 |
| `web/AppLogStore.kt` | 内存环形缓冲日志（500 行），供 Web 后台查看 |

### 播放内核（IJKPlayer）选项

在 `PlayerManager.applyOptions()` 中设置（category：1=FORMAT, 2=CODEC, 4=PLAYER）：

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

> 未在本 AAR 的 `libijkplayer.so` 中注册的选项会被 `av_opt_set_dict` 静默忽略，故代码中已剔除无效项。

### 关键设计

- **单 IJKPlayer 实例**：切台/切源只 `reset()` + 重新 `setDataSource` + `prepareAsync`，不重建播放器。
  唯一例外是**退后台回前台**：实测 HEVC 4K 在 surface 重建后只 prepare 会得到"READY 但不出帧"的半死状态，
  故恢复时先 `release()` 再重放（见「退后台自动恢复」）
- **SurfaceView**：裸 `SurfaceView`（`setZOrderMediaOverlay(true)`），直接绑定 `holder.surface`，消除切台黑闪
- **纯黑背景**：`#000000`，无动画过渡
- **硬解/原生库异常**：只记录日志不崩溃；原生库加载失败永久置位，避免重试风暴
- **非削波音频增益**：增益走 avfilter `volume + alimiter` 链（而非直接放大 PCM），峰值被砖墙限幅在 0.95，避免爆音
- **Ready-stall 兜底**：应对 HLS timeline 不连续导致 `currentPosition` 卡死

---

## 调试命令

> 应用名已改为 MiguTV，但 **logcat tag 仍沿用 `TiviMateLite`**（历史调试脚本与文档通用，
> 改 tag 会让既有 findstr/grep 命令全部失效）。内嵌 Go 内核的日志在 **`GoLog`** tag 下。

### 基础检查

```bash
adb shell dumpsys meminfo com.tivimatelite
adb shell top -o PID,CPU,RES,ARGS | grep tivimatelite
adb logcat -s TiviMateLite
```

### 功能验证

```bash
# 应用日志统一走 tag `TiviMateLite`，消息内再带类名前缀；先按 tag 过滤再 findstr 关键字
# 切源（左右键）
adb logcat -s TiviMateLite | findstr "Manual source switch"

# 加载超时
adb logcat -s TiviMateLite | findstr "Load timeout"
# → "MainActivity: Load timeout (15000ms), trying next source"

# 线路记忆
adb logcat -s TiviMateLite | findstr "playable hosts"
# → "MainActivity: Removed failed host from playable hosts: http://..."

# 音频增益（Web 后台保存后，链路顺序如下）
adb logcat -s TiviMateLite | findstr "audioGain"
# → "AudioGainPrefs: Audio gain set to 2.2"
#   "PlayerManager: audioGain -> 2.2"
#   "MainActivity: Audio gain -> 2.2, replaying current source"
#   "PlayerManager: play url=... audioGain=2.2"

# 设备端日志文件（ADB 断开后仍可用）
adb shell cat /data/data/com.tivimatelite/cache/tivimate_diag.txt
```

### Web 后台

在浏览器打开 `http://<盒子IP>:5221/`（避免 ADB，直接局域网访问）。
经 ADB 转发时：

```bash
adb forward tcp:5221 tcp:5221
# 然后访问 http://127.0.0.1:5221/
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
| `GET /api/migu/status`、`/api/migu/logs`、`POST /api/migu/refresh`、`GET /migu.m3u` | 内嵌咪咕内核：频道存活快照、最近日志、强制重检、清单直出 |
| `GET /logs/raw` | 内存日志纯文本，日志页每 2s 轮询 |

控制台为深/浅色自适应响应式布局，交互走同源 fetch 无刷新提交；`/api/state` 刻意不触发远程源拉取，
避免轮询被网络超时拖慢。

后台首页提供**音频增益**滑块（`POST /audio/gain`，字段 `gain`，范围 1.00–3.00）：

- 保存后落盘 `audio_prefs`；`ReadyStallWatch` 约每 1.2s 轮询，检测到变化即重播当前频道使新增益生效
  （IJK 的 `af` 选项只在 prepare 时读取，播放中不重播不生效）；未播放时于下次播放生效。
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
- `abiFilters`：`armeabi-v7a` + `arm64-v8a`（IJKPlayer AAR 两种原生库均提供）
- ViewBinding + BuildConfig 均已开启，JVM target 17

### 主要依赖

| 依赖 | 版本 | 用途 |
|---|---|---|
| `androidx.core:core-ktx` | 1.13.1 | Kotlin 扩展 |
| `androidx.appcompat:appcompat` | 1.7.0 | AppCompat |
| `ijkplayer-cmake-release.aar` | k0.8.9 | **播放内核**（本地 AAR） |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | 1.9.0 | 协程 |
| `org.nanohttpd:nanohttpd` | 2.3.1 | Web 后台 |

---

## 已知问题

- **CI 每次 run 生成新的 debug keystore**：不同 run 的 APK 签名不同，`adb install -r` 会报
  `signatures do not match`，只能卸载重装（应用配置清空）。要让升级可覆盖，需在仓库固定 keystore
  并配置 `signingConfigs`。
- **咪咕频道水位随上游波动（81~83/84）**：`CCTV中学生` 长期死台；`广东卫视`、`海峡卫视`
  会被上游阶段性限流。判据：同一时刻 PC 端服务与 app 内嵌解出的台数一致即属上游状态。
- **HEVC 4K 硬解不稳定**（部分设备的 MediaCodec 实例异常）：表现为**有声音、无画面**或画面卡住，
  logcat 持续刷 `SDL_AMediaCodecJava_dequeueOutputBuffer: Exception`，而 IJK 仍报 READY、`isPlaying` 为 true，
  看门狗按状态判断不到。规避：Web 后台把**解码模式**切到「仅软解」后同一路流即可正常出画。
  该问题与解码开关无关——开关是探测与规避手段。
- **HLS timeline 不连续**（部分 `fmt=ts2hls` 实时转码源）：`currentPosition` 卡住时，先由 15s 无画面自愈兜底，
  仍未恢复则 300s ready-stall 切源
- **单源频道**：所有源失败后按 5-15s 递增间隔重试，最多 3 次，之后放弃直到用户切台
- **ADB over TCP 约 3 分钟无活动断开**：长测需后台 keepalive

---

## 开发约定

- 仓库根目录 `要求.txt` 为原始架构需求文档（历史，播放内核已由该文档描述的 ExoPlayer 迁移为 IJKPlayer）
- `AGENTS.md` 为面向 AI/开发者的精简指南
- **PowerShell 中 `$pid` 为只读自动变量**，不可赋值，改用 `$currentProcId` 等
- 修改 `app/build.gradle.kts` 中的 `PLAYLIST_URL` 切换远程直播源
- 根目录的 `main.go` / `go.mod` **不属于 Android 应用**，是独立服务 `migu-lnss` 的源码，
  不参与 APK 构建、不进 `app/` 模块；改它不影响 Android 端，反之亦然
- 该服务由 `.github/workflows/migu-lnss.yml` 独立编译与发布，与 `android.yml` 路径过滤互不重叠

---

## 附：migu-lnss（咪咕直播订阅解析服务）

> 应用图标由 `霓虹渐变播放进度图标.png` 生成：源图四周黑边与圆角外黑区已在生成阶段裁除/透明化，
> 各密度 `mipmap-*/ic_launcher*.png` 已入库（`.gitignore` 对 `app/src/main/res/**/*.png` 开了例外）。

> **标注**：本节描述的 `main.go`、`go.mod`、`.github/workflows/migu-lnss.yml` 是**仓库内的独立服务**，
> 与 TiviMateLite 应用**没有代码耦合**——它不参与 Gradle 构建，不打包进 APK，不占用应用进程。
> 删掉这三个文件，Android 端一切照旧；保留它们，是为了有一个开箱可用的咪咕订阅源。

### 两种形态（同一份 `migu.go`）

| 形态 | 入口 | 说明 |
|---|---|---|
| **AAR 内嵌（默认）** | `gomobile bind` → `app/libs/migu.aar` | 解析在 app 进程内完成，**不需要外部服务、不需要 IP**，换机器/换网络零配置 |
| 独立服务 | `cmd/migu-lnss` → 单二进制 | 部署在服务器/路由器，供多个播放器共用；APK 用 `-PmiguListUrl=` 指过去 |

app 侧默认源是进程内伪协议 `migu-local://builtin`，`PlaylistStore.loadFromUrl` 见到该协议
直接调 `MiguBridge.buildPlaylist()`（Go 内核），不经过任何 socket。

### 它做什么

把咪咕视频的 84 个直播频道（央视 26 / 卫视 21 / 地方 31 / 轮播 6）解析成标准 m3u 清单；
当前上游水位 **83 台**（`CCTV中学生` 已死，详见下文「踩过的坑」）。
**只产出清单，不播放、不转码、不代理分片**：

```
播放器 ──HTTP GET /list──> migu-lnss ──签名请求 + 302 跟链 + 拉 m3u8──> 咪咕 CDN
                              └── 返回 m3u（每台一条直连 CDN 地址）
```

分片直连咪咕 CDN，本服务不在播放链路上，故播放稳定性和它无关。

### 文件与分区

| 文件 | 说明 |
|---|---|
| `main.go` | 单文件 9 分区：1 配置 / 2 频道表 / 3 签名 / 4 ddCalcu / 5 解析 / 6 m3u8 工具 / 7 缓存 / 8 并发构建 / 9 HTTP |
| `go.mod` | `module migu-lnss`，go 1.21，**零第三方依赖**（仅标准库 + 内嵌 `time/tzdata`） |
| `.github/workflows/migu-lnss.yml` | 独立服务 CI：`go vet` + 交叉编译 + 产物上传 + tag 发布 |
| `cmd/migu-lnss/main.go` | CLI 入口，仅调 `Serve()`；`package main` 无法被 gomobile 绑定，故逻辑在库包里 |
| `migu.go` 末尾「分区 10」 | Android 绑定面：`BuildPlaylist` / `ResolveOne` / `ChannelCount` / `SetToken` |

改签名算法只看分区 3，增删频道只看分区 2，调端口/并发/超时只看分区 1。

### 构建（两段式：先 AAR，后 APK）

APK 依赖内嵌内核，所以 `android.yml` 拆成两个作业：`migu-aar`（gomobile 编 AAR）→
`debug-apk`（下载 AAR 到 `app/libs/` 再 assembleDebug）。

**本地构建前置**：先手动生成 `app/libs/migu.aar`（需要 Go + gomobile + NDK），否则
Kotlin 侧找不到 `com.tivimatelite.migu.Migu` 会编译失败：

```bash
go get golang.org/x/mobile/cmd/gobind@latest
go install golang.org/x/mobile/cmd/gomobile@latest
gomobile bind -target=android/arm,android/arm64 -androidapi 24 \
  -javapkg=com.tivimatelite -o app/libs/migu.aar .
```

独立服务（`migu-lnss.yml`）的产物在 Actions → Artifacts：

- `migu-lnss-linux-amd64`
- `migu-lnss-linux-arm64`
- `migu-lnss-windows-amd64.exe`（便于在 Windows 宿主常驻）

本仓库的约定是**不在本地编译这个服务**，避免为了一个旁路工具在各台机器上装 Go 工具链。
本分支**不自动发 Release**：二进制与 APK 都从 Actions 的 Artifacts 下载（各 run 保留 90 天）。

### 运行

| 环境变量 | 默认 | 说明 |
|---|---|---|
| `MIGU_TOKEN` | `migu-lnss-placeholder-token` | `/list` 门禁 token，**必须自己设置**；源码不硬编码真实 token |
| `MIGU_ADDR` | `:5560` | 监听地址（**不用 5221**，避免与 Web 后台端口冲突） |
| `MIGU_REFRESH` | 开 | 每小时后台预热刷新全部频道，`0/false/off/no` 关闭 |

```bash
set MIGU_TOKEN=你的私有token
migu-lnss-windows-amd64.exe
# [boot] migu-lnss 启动 addr=:5560 频道=84 并发=12 验证间隔=900s 后台刷新=true
```

### 接口

| 请求 | 说明 |
|---|---|
| `GET /list?token=…` | 84 台完整清单（`application/vnd.apple.mpegurl`、`no-store`、允许跨域） |
| `GET /list?token=…&id=5` | 单台清单，用于逐个排障 |
| `GET /healthz` | `200 ok`，不触发任何上游请求 |

token 也支持 `X-Migu-Token` 与 `Authorization: Bearer`。状态码：403 token 不符 / 404 频道不存在 /
405 非 GET/HEAD / 502 上游整体不可用（响应体带简要原因）。

### 缓存语义：验证间隔 ≠ 信任有效期

咪咕流地址带时间戳签名，CDN 侧到期即 403，**本地缓存无法让它继续可播**。因此：

1. 900s 只是"允许复用"的最短间隔，命中后仍会**真拉一次**校验（master 清单取最高码率变体，
   媒体清单至少有一个分片），通过才复用；
2. 校验失败立即丢弃并重新签名解析（**失效自愈**），端侧无感；
3. 同 pid 并发请求由手写 singleflight 收敛为一次上游调用，避免失效瞬间被轮询打爆；
4. 每小时后台预热一遍，让端侧常态命中热缓存。

### 接入本应用（已内置默认源）

应用**首次启动会自动播种**一条名为「咪咕直播」的远程自定义源并直接启用，地址取自构建期
`app/build.gradle.kts` 的 `MIGU_LIST_URL`（顶层 `miguListUrl` 变量，可用 `-PmiguListUrl=...` 覆盖）：

```kotlin
// app/build.gradle.kts 顶层
val miguListUrl: String = (project.findProperty("miguListUrl") as String?)
    ?.trim()?.takeIf { it.isNotEmpty() }
    ?: "http://10.0.2.2:5560/list?token=migu-lnss-placeholder-token"
```

| 部署形态 | 该填什么 |
|---|---|
| 模拟器（MuMu / AVD） | `http://10.0.2.2:5560/list?token=<MIGU_TOKEN>`（`10.0.2.2` 是宿主别名） |
| 局域网机顶盒 | `http://<服务器IP>:5560/list?token=<MIGU_TOKEN>` |

播种逻辑的边界（`PlaylistStore.seedDefaultSourceIfNeeded`）：

- **每个安装只播种一次**（`default_source_seeded` 落盘为凭），用户之后在后台删掉不会被塞回来；
- 已有自定义源时**直接跳过**，绝不覆盖用户既有配置；
- `MIGU_LIST_URL` 置空则只写标记、不播种，等于关闭该特性；
- 纯偏好写入、不联网，耗时约 0ms，故放在 `SplashActivity.onCreate` 里同步执行。

之后仍可按老流程在后台手动增删改（下面这段是后台操作的完整说明，播种只是省掉了第一次手填）：

后台地址 `http://<设备IP>:5221/`（或 `adb forward tcp:5221 tcp:5221` 后 `http://127.0.0.1:5221/`）：

1. 「添加源」→「远程地址」，**源名称**随意（如 `咪咕直播`），**M3U 地址**填
   `http://<服务地址>:5560/list?token=<MIGU_TOKEN>`；
2. 保存后在「自定义源」列表点该行圆点启用 —— 即 `POST /source/select`，同时把模式切到自定义；
3. 应用侧 `ReadyStallWatch` 检测到节目单指纹变化，自动重载并重播当前频道，**不需要重启应用**。

等价命令行（`Accept: application/json` 时返回 JSON，否则 302 回首页）：

```bash
curl -s -X POST "http://127.0.0.1:5221/source/add" \
  -H "Accept: application/json" \
  --data-urlencode "name=咪咕直播" \
  --data-urlencode "url=http://192.168.1.10:5560/list?token=你的私有token"
# → {"ok":true,"id":"<uuid>"}，再用该 id 调 /source/select
```

**已知约束**：应用侧 `HttpFetcher` 的连接超时 3.5s、读取超时 7s，而 `/list` 首刷需并发解析 84 台
（冷缓存最坏可达数秒）。若超过 7s，`PlaylistStore` 会**静默回退内置源**（日志出现
`自定义源拉取失败`），表现为"填了没生效"。规避：先手工 `curl` 一次把缓存热起来，或保持
`MIGU_REFRESH` 开启由后台预热，必要时调大 `HttpFetcher` 的 `READ_TIMEOUT_MS`。

### 踩过的坑（勿回退）

1. **上游 CDN 是连接级反爬，不是地址失效。**
   咪咕 `hlsz/gslb` 系列对**同一条 keep-alive 连接上的后续请求**回 `400 Bad Request`，
   而同一 URL 走全新连接必定 `200`（curl / 裸 socket / `DisableKeepAlives` 三方验证）。
   旧 PHP 版没事，是因为 `fetchUrl()` 每次 `curl_init`+`curl_close`，**天然一次一连接**；
   移植时按"连接池复用"做反而踩雷，首版实测 84 台只出 1 台。
   现在 `doGet()` 对非 playurl 主机一律 `Connection: close`，用一次建连换正确性。

2. **不要对同一地址二次请求。**
   跟链终点已经拿到清单正文，校验直接复用（`miguResolveChain` + `validatePlaylistBody`），
   单台请求数 4 → 3，也顺带绕开上面的连接复用陷阱。

3. **频道水位 81~83 随上游波动，不是代码缺台。**
   `CCTV中学生`（`708869532`）长期是死台；`广东卫视`（`608831231`）、`海峡卫视`（`849119120`）
   会阶段性地被上游限流/下架。判据：**同一时刻 PC 端服务与 app 内嵌解出的台数完全一致**，
   说明是上游状态而非实现差异。`playurl` 返回 200 但无 `urlInfo.url` 时已加一次退避重试。

### 实测结论（MuMu + Windows 宿主）

| 项 | 结果 |
|---|---|
| 冷启动全量 | 4.3s（84 台并发 12） |
| 热缓存全量 | 1.7s（低于应用 `HttpFetcher` 7s 读超时） |
| 接口回归 | 12/12 通过（403 / 404 / 405 / 三种 token 方式 / 分组完整） |
| 真机播放 | CCTV-1~6 连续切台均 `onPrepared`，1280x720 出画，0 报错 |

### 与旧 PHP 版的差异

| 项 | `miguPHP/migu_lnss.php` | `migu-lnss` |
|---|---|---|
| 输出 | 频道行指向本件 `?id=`，播放时再解析 | 直接给最终 CDN 地址，播放零跳转 |
| 缓存 | 文件 JSON，900s 内直接信任 | 内存 `sync.Map`，命中仍真拉验证 |
| 并发 | 逐台串行 | 84 台并发 12 路 |
| 端侧播放是否打上游 | 是（每次播放都解析） | 否（只有 `/list` 打上游） |

---
