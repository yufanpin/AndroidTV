package com.tivimatelite.migu

/**
 * 咪咕解析内核的 Kotlin 侧唯一入口。
 *
 * 内核用 Go 写（仓库根目录 `migu.go`），经 `gomobile bind` 编成 `app/libs/migu.aar` 内嵌进 APK。
 * 解析全程在本进程内完成：**没有外部服务、没有端口、没有 IP 需要配置**，换机器 / 换网络 /
 * 换盒子都不影响，订阅地址从此不再需要"跟着环境改"。
 *
 * 线程约定：全量解析是秒级阻塞操作（84 台并发 12，冷态数秒、热态 1~2s），
 * 只能在后台线程调用。App 内的调用点：
 * - `SplashActivity` 启动时预热一次；
 * - `PlaylistStore.loadFromUrl` 在 `Dispatchers.IO` 上按需拉取；
 * - `LocalAdminServer` 的 `/migu.m3u` 由 NanoHTTPD 工作线程承载。
 */
object MiguBridge {

    /** 内核是否可用：AAR 漏打进包时为 false，供后台/日志提示，不抛异常。 */
    val available: Boolean by lazy {
        runCatching { Migu.channelCount() > 0 }.getOrDefault(false)
    }

    /** 频道表规模（当前 84），供自检与日志。gomobile 把 Go int 映射为 Java long，此处收窄。 */
    fun channelCount(): Int = Migu.channelCount().toInt()

    /** 生成按需 m3u 清单：84 行的 streamUrl 全部指向本机 /play?id=N，生成本身零上游请求。 */
    fun buildOnDemandPlaylist(baseURL: String): String = Migu.buildPlaylistOnDemand(baseURL)

    /** 单台解析（按需入口）：15 分钟内命中缓存直接返回，超期才打上游。 */
    fun resolveOnDemand(id: String): String = Migu.resolveOnDemand(id)

    /** 兼容旧接口：生成全量预解析清单（on-demand 分支不再使用）。 */
    fun buildPlaylist(): String = Migu.buildPlaylist()

    /** 单台解析（id "1"~"84"），便于后台逐个排障。 */
    fun resolveOne(id: String): String = Migu.resolveOne(id)

    /** 全部频道最近一次解析结果的 JSON 快照，供后台「存活状态」面板渲染。 */
    fun statusJson(): String = Migu.statusJSON()

    /** 内核最近日志（<=0 取全部），供后台回看。gomobile 的 Go int 映射为 long。 */
    fun logsText(maxLines: Int): String = Migu.logText(maxLines.toLong())
}
