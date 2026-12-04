package com.tivimatelite.web

import android.content.Context
import com.tivimatelite.BuildConfig
import com.tivimatelite.migu.MiguBridge
import com.tivimatelite.player.PlayerManager
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本地管理后台：NanoHTTPD 上的极简 HTTP 服务。
 *
 * 架构约定（重构后）：
 * - 页面与样式脚本放在 `assets/web/`，本类只负责路由与数据，不再内嵌大段 HTML 字符串。
 * - 所有写操作同时支持两种响应：表单提交回 302 跳转（兼容旧链接 / curl），
 *   带 `Accept: application/json` 的 fetch 请求回 JSON，前端据此做无刷新交互。
 * - 读接口 `GET /api/state` 返回后台所需的全部状态快照，前端拉一次即可渲染整页。
 *
 * 注意：状态快照**刻意不调用** [PlaylistStore.loadEffectivePlaylist]，因为该方法对远程
 * 自定义源会发起网络请求，轮询场景下会造成秒级阻塞。这里只按配置推导生效源标签，代价为零。
 */
class LocalAdminServer(
    context: Context,
    port: Int
) : NanoHTTPD("0.0.0.0", port) {
    private val appContext = context.applicationContext

    /** 静态资源白名单：uri -> (asset 相对路径, MIME)。只暴露明确列出的文件，杜绝路径穿越。 */
    private val staticAssets: Map<String, Pair<String, String>> = mapOf(
        "/admin.css" to ("web/admin.css" to "text/css; charset=utf-8"),
        "/app.js" to ("web/app.js" to "application/javascript; charset=utf-8"),
        "/logs.js" to ("web/logs.js" to "application/javascript; charset=utf-8")
    )

    /**
     * 内置源频道数：assets 只读一次，进程内缓存，避免每次请求都读盘。
     *
     * 计数口径是「非空且不以 # 开头的行」——内置清单实际是 `频道名,播放地址` 的简明格式，
     * 没有 #EXTINF；而标准扩展 M3U 里非 # 行恰好就是每个频道的地址行，两种格式都成立。
     */
    private val builtinChannelCount: Int by lazy {
        runCatching {
            appContext.assets.open("channels.m3u").bufferedReader().useLines { lines ->
                lines.count { line -> line.isNotBlank() && !line.trimStart().startsWith("#") }
            }
        }.getOrDefault(0)
    }

    override fun serve(session: IHTTPSession): Response {
        return runCatching {
            when (session.method) {
                Method.GET -> handleGet(session)
                Method.POST -> handlePost(session)
                else -> plain(Response.Status.METHOD_NOT_ALLOWED, "Method not allowed")
            }
        }.getOrElse { throwable ->
            AppLogStore.e("AdminServer", "request failed: ${session.method} ${session.uri}", throwable)
            plain(Response.Status.INTERNAL_ERROR, "Internal error: ${throwable.message}")
        }
    }

    // ---------------------------------------------------------------- GET

    private fun handleGet(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"

        staticAssets[uri]?.let { (path, mime) -> return staticAsset(path, mime) }

        return when (uri) {
            "/", "/index.html" -> page("web/index.html")
            "/logs", "/logs.html" -> page("web/logs.html")
            "/api/state" -> api(buildState())
            // 按需解析入口：播放器点台时才请求；命中缓存直接 302 到 CDN，
            // 未命中在工作线程现场解析（0.3~1s，不阻塞主线程）。
            "/play" -> onDemandPlay(session)
            "/api/migu/status" -> rawJson(MiguBridge.statusJson())
            "/api/migu/logs" -> plain(Response.Status.OK, MiguBridge.logsText(queryInt(session, "n", 80)))
            "/logs/raw" -> plain(Response.Status.OK, AppLogStore.dump())
            "/channels.m3u", "/playlist" -> playlistResponse()
            // 内嵌解析内核直出：不依赖外部服务，可给同一局域网的其它播放器直接订阅
            "/migu.m3u" -> miguPlaylistResponse()
            "/favicon.ico" -> newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, "")
            else -> plain(Response.Status.NOT_FOUND, "Not found: $uri")
        }
    }

    /**
     * 直出内嵌内核生成的清单。
     *
     * 与 `/channels.m3u` 的区别：那条走「生效源」逻辑（可能被自定义源覆盖），本路由永远
     * 代表内嵌咪咕源本身，供调试与局域网内其它播放器订阅。
     * 解析是秒级阻塞，跑在 NanoHTTPD 的工作线程上，不影响主线程。
     */
    private fun miguPlaylistResponse(): Response {
        return runCatching {
            // 与 /channels.m3u 同构：只拼按需清单，零上游请求
            val body = MiguBridge.buildOnDemandPlaylist("http://127.0.0.1:5221")
            val response = newFixedLengthResponse(Response.Status.OK, "application/x-mpegURL", body)
            response.addHeader("X-Playlist-Source", "migu-embedded")
            response.addHeader("Cache-Control", "no-store")
            response
        }.getOrElse { throwable ->
            AppLogStore.e("AdminServer", "migu playlist failed", throwable)
            plain(Response.Status.INTERNAL_ERROR, "migu upstream error: ${throwable.message}")
        }
    }

    /**
     * 单台按需解析并 302 到真实 CDN 地址。
     * 返回 302 而不是代理内容——分片仍由播放器直连 CDN，本服务不占带宽。
     */
    private fun onDemandPlay(session: IHTTPSession): Response {
        val id = param(session, "id")
        if (id.isEmpty()) {
            return plain(Response.Status.BAD_REQUEST, "missing id (1~84)")
        }
        return runCatching { MiguBridge.resolveOnDemand(id) }
            .map { target ->
                val response = newFixedLengthResponse(
                    Response.Status.REDIRECT, MIME_PLAINTEXT, "redirecting to CDN"
                )
                response.addHeader("Location", target)
                response.addHeader("Cache-Control", "no-store")
                response
            }
            .getOrElse { throwable ->
                AppLogStore.e("AdminServer", "按需解析失败 id=$id", throwable)
                plain(Response.Status.INTERNAL_ERROR, "resolve failed: ${throwable.message}")
            }
    }

    private fun playlistResponse(): Response {
        val effective = PlaylistStore.loadEffectivePlaylist(appContext)
        val response = newFixedLengthResponse(Response.Status.OK, "application/x-mpegURL", effective.content)
        response.addHeader("X-Playlist-Mode", effective.mode)
        response.addHeader("X-Playlist-Active", effective.activeSourceLabel)
        return response
    }

    // --------------------------------------------------------------- POST

    private fun handlePost(session: IHTTPSession): Response {
        runCatching { session.parseBody(HashMap()) }
            .onFailure { AppLogStore.w("AdminServer", "POST parseBody failed", it) }

        return when (session.uri) {
            "/boot/toggle" -> {
                BootPrefs.setAutoStartEnabled(appContext, param(session, "enabled") == "1")
                respond(session, JSONObject().put("ok", true))
            }

            "/mode" -> {
                val mode = param(session, "mode")
                if (mode == "custom") PlaylistStore.setModeCustom(appContext) else PlaylistStore.setModeBuiltin(appContext)
                respond(session, JSONObject().put("ok", true))
            }

            "/source/add" -> {
                val created = PlaylistStore.addCustomSource(appContext, param(session, "name"), param(session, "url"))
                if (created == null) {
                    reject(session, "直播源地址不能为空")
                } else {
                    respond(session, JSONObject().put("ok", true).put("id", created.id))
                }
            }

            "/source/add-content" -> {
                val created = PlaylistStore.addCustomSourceWithContent(appContext, param(session, "name"), param(session, "content"))
                if (created == null) {
                    reject(session, "直播源内容不能为空")
                } else {
                    respond(session, JSONObject().put("ok", true).put("id", created.id))
                }
            }

            "/source/detail" -> {
                val id = param(session, "id")
                val source = PlaylistStore.getCustomSources(appContext).firstOrNull { it.id == id }
                if (source == null) {
                    reject(session, "源不存在")
                } else {
                    respond(
                        session,
                        JSONObject()
                            .put("ok", true)
                            .put("id", source.id)
                            .put("name", source.name)
                            .put("url", source.url)
                            .put("pasted", source.usesPastedContent)
                            .put(
                                "content",
                                if (source.usesPastedContent) {
                                    PlaylistStore.getPastedContent(appContext, source.id).orEmpty()
                                } else {
                                    ""
                                }
                            )
                    )
                }
            }

            "/source/update" -> {
                val id = param(session, "id")
                val updated = PlaylistStore.updateCustomSource(
                    appContext,
                    id,
                    param(session, "name"),
                    param(session, "url"),
                    param(session, "content")
                )
                if (updated == null) {
                    reject(session, "源不存在")
                } else {
                    respond(session, JSONObject().put("ok", true).put("id", updated.id).put("name", updated.name))
                }
            }

            "/source/select" -> {
                val id = param(session, "id")
                PlaylistStore.selectCustomSource(appContext, id)
                PlaylistStore.setModeCustom(appContext)
                respond(session, JSONObject().put("ok", true))
            }

            "/source/delete" -> {
                PlaylistStore.deleteCustomSource(appContext, param(session, "id"))
                respond(session, JSONObject().put("ok", true))
            }

            "/audio/gain" -> {
                val raw = param(session, "gain")
                val parsed = raw.toFloatOrNull()
                if (parsed == null) {
                    // 只落盘：生效链路由 ReadyStallWatch 观察到变化后触发重播
                    AppLogStore.w("AdminServer", "audio/gain ignored: raw=$raw")
                    reject(session, "增益值无效")
                } else {
                    AudioGainPrefs.saveGain(appContext, parsed)
                    respond(session, JSONObject().put("ok", true).put("gain", roundTo2(AudioGainPrefs.loadGain(appContext))))
                }
            }

            "/api/migu/refresh" -> {
                // 按需模式没有"全量重检"：清掉缓存即可，用户下次点台时会自然重新解析。
                // 后台存活面板会显示这些台为"未检查"，符合真实状态。
                val result = runCatching { MiguBridge.clearCache() }
                val failure = result.exceptionOrNull()
                if (failure == null) {
                    respond(session, JSONObject().put("ok", true).put("mode", "cache-cleared"))
                } else {
                    AppLogStore.e("AdminServer", "migu clear cache failed", failure)
                    reject(session, failure.message ?: "清缓存失败")
                }
            }

            "/logs/clear" -> {
                AppLogStore.clear()
                AppLogStore.i("AdminServer", "日志已清空")
                respond(session, JSONObject().put("ok", true))
            }

            "/decoder/mode" -> {
                val mode = PlayerManager.DecoderMode.fromKey(param(session, "mode"))
                DecoderPrefs.save(appContext, mode)
                respond(session, JSONObject().put("ok", true).put("decoder", mode.key))
            }

            else -> plain(Response.Status.NOT_FOUND, "Not found: ${session.uri}")
        }
    }

    // --------------------------------------------------------- 状态快照

    private fun buildState(): JSONObject {
        val sources = PlaylistStore.getCustomSources(appContext)
        val selectedId = PlaylistStore.getSelectedSourceId(appContext)
        val customMode = PlaylistStore.isCustomMode(appContext)
        val selected = sources.firstOrNull { it.id == selectedId }
        val customActive = customMode && selected != null

        val sourceArray = JSONArray()
        for (source in sources) {
            sourceArray.put(
                JSONObject()
                    .put("id", source.id)
                    .put("name", source.name)
                    .put("url", source.url)
                    .put("pasted", source.usesPastedContent)
                    .put("selected", source.id == selectedId)
            )
        }

        val active = JSONObject()
            .put("mode", if (customActive) "custom" else "builtin")
            .put("label", if (customActive) "自定义: ${selected?.name}" else "内置源")
            .put("fallbackToBuiltin", customMode && selected == null)

        return JSONObject()
            .put("mode", if (customMode) "custom" else "builtin")
            .put("active", active)
            .put("selectedId", selectedId ?: "")
            .put("sources", sourceArray)
            .put("gain", roundTo2(AudioGainPrefs.loadGain(appContext)))
            .put("gainMin", roundTo2(PlayerManager.AUDIO_GAIN_MIN))
            .put("gainMax", roundTo2(PlayerManager.AUDIO_GAIN_MAX))
            .put("gainDefault", roundTo2(PlayerManager.DEFAULT_AUDIO_GAIN))
            .put("autoStart", BootPrefs.isAutoStartEnabled(appContext))
            .put("decoder", DecoderPrefs.load(appContext).key)
            .put("builtinChannelCount", builtinChannelCount)
            .put("port", listeningPort)
            .put("version", BuildConfig.VERSION_NAME)
            .put("playlistPath", "/channels.m3u")
    }

    // ------------------------------------------------------------- 工具

    /** 取整数型 query 参数，非法或缺省时回退默认值。 */
    private fun queryInt(session: IHTTPSession, name: String, fallback: Int): Int {
        return session.parameters[name]?.firstOrNull()?.trim()?.toIntOrNull() ?: fallback
    }

    /** 直接吐一段已序列化好的 JSON（状态快照由 Go 内核生成，不再二次包装）。 */
    private fun rawJson(body: String): Response {
        val response = newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", body)
        response.addHeader("Cache-Control", "no-store")
        return response
    }

    private fun param(session: IHTTPSession, name: String): String {
        return session.parameters[name]?.firstOrNull()?.trim().orEmpty()
    }

    /** Float 转 JSON 会带出 1.600000023841858 这类二进制尾差，统一收敛到两位小数。 */
    private fun roundTo2(value: Float): Double {
        return Math.round(value * 100.0) / 100.0
    }

    /** fetch 请求（声明要 JSON）走 JSON 响应；普通表单提交仍保持 302 跳转。 */
    private fun wantsJson(session: IHTTPSession): Boolean {
        val accept = session.headers["accept"].orEmpty()
        if (accept.contains("application/json")) return true
        return session.headers["x-requested-with"].equals("fetch", ignoreCase = true)
    }

    private fun respond(
        session: IHTTPSession,
        payload: JSONObject,
        status: Response.Status = Response.Status.OK
    ): Response {
        if (!wantsJson(session)) {
            return redirect(if (session.uri == "/logs/clear") "/logs" else "/")
        }
        val response = newFixedLengthResponse(status, "application/json; charset=utf-8", payload.toString())
        response.addHeader("Cache-Control", "no-store")
        return response
    }

    private fun reject(session: IHTTPSession, message: String): Response {
        return respond(session, JSONObject().put("ok", false).put("error", message), Response.Status.BAD_REQUEST)
    }

    private fun api(payload: JSONObject): Response {
        val response = newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", payload.toString())
        response.addHeader("Cache-Control", "no-store")
        return response
    }

    private fun redirect(path: String): Response {
        val response = newFixedLengthResponse(Response.Status.REDIRECT, MIME_PLAINTEXT, "")
        response.addHeader("Location", path)
        return response
    }

    private fun page(assetPath: String): Response {
        val html = readAsset(assetPath) ?: return plain(Response.Status.NOT_FOUND, "Missing asset: $assetPath")
        val response = newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
        response.addHeader("Cache-Control", "no-store")
        response.addHeader("X-Content-Type-Options", "nosniff")
        response.addHeader(
            "Content-Security-Policy",
            "default-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self'; img-src 'self' data:; connect-src 'self'"
        )
        return response
    }

    private fun staticAsset(assetPath: String, mime: String): Response {
        val body = readAsset(assetPath) ?: return plain(Response.Status.NOT_FOUND, "Missing asset: $assetPath")
        val response = newFixedLengthResponse(Response.Status.OK, mime, body)
        response.addHeader("Cache-Control", "no-cache")
        response.addHeader("X-Content-Type-Options", "nosniff")
        return response
    }

    private fun plain(status: Response.Status, body: String): Response {
        val response = newFixedLengthResponse(status, "text/plain; charset=utf-8", body)
        response.addHeader("Cache-Control", "no-store")
        return response
    }

    private fun readAsset(path: String): String? {
        return runCatching {
            appContext.assets.open(path).bufferedReader().use { it.readText() }
        }.getOrNull()
    }
}
