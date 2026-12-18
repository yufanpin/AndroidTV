# YSP 央视频直播移植说明（ysp 分支）

本分支把 LNSS Player v1.5.0 逆向得到的**央视频私有直播接口解析能力**移植到 TiviMateLite，
可在晶晨 S905L3 等低端机顶盒上播放央视频频道。

## 原理（与 LNSS 原版的区别）

LNSS 原版播放 `webview://` 频道时依赖 WebView + JS 注入（本工程禁止 WebView，也不适合低端机）。
本移植**只保留其私有 API 直连解析**这一条路线：

- 订阅里的频道地址写成 `ysp://<pid>`，App 在播放前调用私有接口
  `https://bkliveinfo.ysp.cctv.cn/` 换取真实 m3u8 地址，再交给 IJKPlayer 播放。
- 接口的 TEA/XOR 加密、设备签名（`cKey`/`guid`/`fntick`/`flowid`）、40+ 请求参数
  全部在 `app/src/main/java/com/tivimatelite/ysp/YspResolver.kt` 中实现，无 WebView、无新增依赖。

> 前提：`channelId`（cnlid）无法从 pid 反推，因此需要一个「pid → channelId」映射表，
> 见 `YspChannels.kt`。已内置央视频全部 CCTV + 卫视 + 部分 CGTN 共 60+ 频道。

## 如何维护（只改订阅，不动代码）

订阅文件按本工程既有格式（远程 URL / Web 后台 / 本地 channels.m3u 均可）。央视频频道这样写：

```
央视频道,#genre#
CCTV1-综合,ysp://600001859
CCTV4-中文国际,ysp://600001814
湖南卫视,ysp://600002475
```

- `ysp://` 后面跟的是频道的 **pid**（就是央视频网页 `yangshipin.cn/tv/home?pid=` 后面的数字）。
- 也兼容原版地址：`CCTV1-综合,webview://https://yangshipin.cn/tv/home?pid=600001859`
- 普通 m3u8 地址照旧直连播放，不受影响。

**日常换频道、加频道、排序、改名，只改订阅即可**，无需重新编译。

### 新增一个内置表之外的频道

若某频道的 pid 不在 `YspChannels.kt` 里（例如新开播频道），需要补一行映射才能解析：

```kotlin
YspChannel("slug", "频道名", "channelId", "pid")
```

其中 `channelId`(cnlid) 需要从该频道央视频页面接口里取一次。这是唯一需要改代码的场景。

## 涉及文件

| 文件 | 作用 |
|---|---|
| `ysp/YspChannels.kt` | pid → channelId 频道映射表（维护入口） |
| `ysp/YspResolver.kt` | 加密签名 + 私有接口请求 + m3u8 解析 |
| `parser/M3U8Parser.kt` | 订阅解析支持 ysp:// / webview:// 频道行 |
| `MainActivity.kt` | `playSmartUrl()`：ysp 源异步解析后播放，失败走既有故障转移 |
| `.github/workflows/android.yml` | CI 增加 ysp 分支触发 |

## 故障转移与超时

- ysp 解析在协程 `Dispatchers.IO` 中执行，超时 12s；解析失败自动切下一源（复用既有 failover）。
- 快速切台会取消上一次未完成的解析，避免旧结果覆盖新频道。
- 私有接口若返回 `liveali` CDN 组（实测会 403），自动换线重试最多 3 次。

## 测试

```bash
.\gradlew.bat testDebugUnitTest --tests "*YspResolverTest*" --tests "*M3U8ParserTest*"
```

`YspResolverTest` 覆盖：pid 提取、scheme 识别、频道表完整性、签名 URL 参数生成（纯 JVM，无需设备）。

## 风险提示

该接口属于央视频 App 的私有协议，密钥/参数/算法可能随官方版本更新而失效。
若某天全部 ysp 频道无法播放，多半是接口或签名算法变更，需重新逆向对齐 `YspResolver.kt` 中的
`APP_VER`、`CK_*` 密钥和请求参数——这不影响普通 m3u8 频道。
