package com.tivimatelite.web

import android.content.Context
import android.content.SharedPreferences
import com.tivimatelite.BuildConfig
import com.tivimatelite.migu.MiguBridge
import com.tivimatelite.util.HttpFetcher
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

object PlaylistStore {
    private const val PREFS_NAME = "playlist_admin"
    private const val KEY_MODE = "mode"
    private const val KEY_SOURCES_JSON = "sources_json"
    private const val KEY_SELECTED_ID = "selected_id"
    private const val KEY_PASTED_CONTENT_JSON = "pasted_content_json"
    private const val KEY_DEFAULT_SOURCE_SEEDED = "default_source_seeded"

    /** 内置订阅源的显示名，仅在首次播种时使用，之后以用户改名为准。 */
    private const val DEFAULT_SOURCE_NAME = "咪咕直播"

    /**
     * 进程内解析源的伪协议：不经过任何网络与端口，直接调内嵌的 Go 内核生成清单。
     * 用它当默认源，换机器、换网络、换盒子都不需要改地址。
     */
    private const val LOCAL_SOURCE_SCHEME = "migu-local://"
    private const val LOCAL_SOURCE_URL = LOCAL_SOURCE_SCHEME + "builtin"

    /** 旧版默认源（指向宿主机的 migu-lnss 服务），升级时迁移成本地源。 */
    private const val LEGACY_DEFAULT_URL_PREFIX = "http://10.0.2.2:5560"

    private const val MODE_BUILTIN = "builtin"
    private const val MODE_CUSTOM = "custom"

    data class CustomSource(
        val id: String,
        val name: String,
        val url: String,
        val usesPastedContent: Boolean = false
    )

    data class EffectivePlaylist(
        val content: String,
        val mode: String,
        val activeSourceLabel: String
    )

    fun setModeBuiltin(context: Context) = setMode(context, MODE_BUILTIN)
    fun setModeCustom(context: Context) = setMode(context, MODE_CUSTOM)

    fun isCustomMode(context: Context): Boolean {
        return getPrefs(context).getString(KEY_MODE, MODE_BUILTIN) == MODE_CUSTOM
    }

    /**
     * 首次启动准备内置订阅源，做到「装完即用」。分两种情况：
     *
     * 1. **播种**：没有任何自定义源时，登记一条进程内源（[LOCAL_SOURCE_SCHEME]）并选中。解析由
     *    内嵌的 Go 内核（gomobile AAR）在同进程完成，不依赖外部服务、不需要填 IP；
     * 2. **迁移**：旧版本播下过指向宿主机（`10.0.2.2:5560`）的远程源，就地改成本地源，
     *    避免老用户升级后仍然拉不到东西。
     *
     * 三条保护：
     * - 每个安装只执行一次（[KEY_DEFAULT_SOURCE_SEEDED] 落盘为凭），用户删掉后不会被塞回来；
     * - 已有自定义源时不新增，绝不覆盖用户既有配置；
     * - `BuildConfig.MIGU_LIST_URL` 非空时优先用它（保留"接外部 migu-lnss 服务"的玩法）。
     */
    fun seedDefaultSourceIfNeeded(context: Context) {
        val prefs = getPrefs(context)
        if (prefs.getBoolean(KEY_DEFAULT_SOURCE_SEEDED, false)) return
        prefs.edit().putBoolean(KEY_DEFAULT_SOURCE_SEEDED, true).apply()

        val sources = getCustomSources(context).toMutableList()
        val target = BuildConfig.MIGU_LIST_URL.trim().ifEmpty { LOCAL_SOURCE_URL }

        val legacyIndex = sources.indexOfFirst { it.url.startsWith(LEGACY_DEFAULT_URL_PREFIX) }
        if (legacyIndex >= 0) {
            val legacy = sources[legacyIndex]
            sources[legacyIndex] = legacy.copy(url = target)
            saveCustomSources(context, sources)
            setSelectedSourceId(context, legacy.id)
            setMode(context, MODE_CUSTOM)
            AppLogStore.i("PlaylistStore", "旧默认源已迁移到内嵌解析: $target")
            return
        }

        if (sources.isNotEmpty()) return

        val source = CustomSource(
            id = UUID.randomUUID().toString(),
            name = DEFAULT_SOURCE_NAME,
            url = target
        )
        saveCustomSources(context, listOf(source))
        setSelectedSourceId(context, source.id)
        setMode(context, MODE_CUSTOM)
        AppLogStore.i("PlaylistStore", "内置默认源已播种: ${source.name} ${source.url}")
    }

    /** 新增 URL 型自定义源；地址为空返回 null，供后台向用户回传失败原因。 */
    fun addCustomSource(context: Context, name: String, url: String): CustomSource? {
        val trimmedName = name.trim().ifEmpty { "自定义源" }
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) return null

        val sources = getCustomSources(context).toMutableList()
        val source = CustomSource(
            id = UUID.randomUUID().toString(),
            name = trimmedName,
            url = trimmedUrl
        )
        sources.add(source)
        saveCustomSources(context, sources)

        val selected = getSelectedSourceId(context)
        if (selected == null) setSelectedSourceId(context, source.id)
        AppLogStore.i("PlaylistStore", "新增自定义源: ${source.name}")
        return source
    }

    /** 新增粘贴内容型自定义源；内容为空返回 null。 */
    fun addCustomSourceWithContent(context: Context, name: String, content: String): CustomSource? {
        val trimmedName = name.trim().ifEmpty { "粘贴源" }
        val trimmedContent = content.trim()
        if (trimmedContent.isEmpty()) return null

        val sources = getCustomSources(context).toMutableList()
        val source = CustomSource(
            id = UUID.randomUUID().toString(),
            name = trimmedName,
            url = "pasted-content://${System.currentTimeMillis()}",
            usesPastedContent = true
        )
        sources.add(source)
        saveCustomSources(context, sources)
        savePastedContent(context, source.id, trimmedContent)

        val selected = getSelectedSourceId(context)
        if (selected == null) setSelectedSourceId(context, source.id)
        AppLogStore.i("PlaylistStore", "新增粘贴源: ${source.name}")
        return source
    }

    /**
     * 读取某个粘贴源已保存的节目单内容，供后台编辑框回填。
     * 非粘贴源或内容缺失返回 null。
     */
    fun getPastedContent(context: Context, id: String): String? {
        return loadFromStoredContent(context, id)
    }

    /**
     * 编辑已有自定义源：改名称，并按源类型改写其内容——
     * 粘贴源改节目单文本，远程源改 M3U 地址。
     *
     * 对应字段留空表示**保留原值**（只改名称时不必重传整段节目单）。
     * 源类型不可变：粘贴源不能改成远程源，反之亦然（两种类型的存储位置不同，
     * 混用会让「地址」与「内容」语义打架）。需要换类型请删了重建。
     * 源不存在返回 null，供后台回传失败原因。
     */
    fun updateCustomSource(
        context: Context,
        id: String,
        name: String,
        url: String?,
        content: String?
    ): CustomSource? {
        val sources = getCustomSources(context).toMutableList()
        val index = sources.indexOfFirst { it.id == id }
        if (index < 0) return null

        val old = sources[index]
        val trimmedName = name.trim().ifEmpty { old.name }

        val updated: CustomSource
        val newContent: String?
        if (old.usesPastedContent) {
            val body = content?.trim().orEmpty()
            updated = old.copy(name = trimmedName)
            newContent = body.ifEmpty { null }
        } else {
            val target = url?.trim().orEmpty()
            updated = old.copy(name = trimmedName, url = target.ifEmpty { old.url })
            newContent = null
        }

        sources[index] = updated
        saveCustomSources(context, sources)
        if (newContent != null) savePastedContent(context, id, newContent)
        AppLogStore.i("PlaylistStore", "编辑自定义源: ${updated.name}")
        return updated
    }

    fun deleteCustomSource(context: Context, id: String) {
        val sources = getCustomSources(context).filterNot { it.id == id }
        saveCustomSources(context, sources)
        removePastedContent(context, id)

        val selected = getSelectedSourceId(context)
        if (selected == id) {
            setSelectedSourceId(context, sources.firstOrNull()?.id)
        }
        AppLogStore.i("PlaylistStore", "删除自定义源: $id")
    }

    fun selectCustomSource(context: Context, id: String) {
        val exists = getCustomSources(context).any { it.id == id }
        if (!exists) return
        setSelectedSourceId(context, id)
        AppLogStore.i("PlaylistStore", "启用自定义源: $id")
    }

    fun getCustomSources(context: Context): List<CustomSource> {
        val raw = getPrefs(context).getString(KEY_SOURCES_JSON, "[]") ?: "[]"
        val array = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())

        val result = ArrayList<CustomSource>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val id = item.optString("id").trim()
            val name = item.optString("name").trim()
            val url = item.optString("url").trim()
            val usesPastedContent = item.optBoolean("usesPastedContent", false)
            if (id.isEmpty() || url.isEmpty()) continue
            result.add(CustomSource(id, if (name.isEmpty()) "自定义源" else name, url, usesPastedContent))
        }
        return result
    }

    fun getSelectedSourceId(context: Context): String? {
        return getPrefs(context).getString(KEY_SELECTED_ID, null)
    }

    fun getConfigFingerprint(context: Context): String {
        val prefs = getPrefs(context)
        val mode = prefs.getString(KEY_MODE, MODE_BUILTIN).orEmpty()
        val selectedId = prefs.getString(KEY_SELECTED_ID, "").orEmpty()
        val sourcesJson = prefs.getString(KEY_SOURCES_JSON, "[]").orEmpty()
        val pastedJson = prefs.getString(KEY_PASTED_CONTENT_JSON, "{}").orEmpty()
        return "$mode|$selectedId|$sourcesJson|$pastedJson"
    }

    fun loadEffectivePlaylist(context: Context): EffectivePlaylist {
        if (isCustomMode(context)) {
            val sources = getCustomSources(context)
            val selectedId = getSelectedSourceId(context)
            val selected = sources.firstOrNull { it.id == selectedId }
            if (selected != null) {
                val remote = if (selected.usesPastedContent) {
                    loadFromStoredContent(context, selected.id)
                } else {
                    loadFromUrl(selected.url)
                }
                if (!remote.isNullOrBlank()) {
                    return EffectivePlaylist(
                        content = remote,
                        mode = MODE_CUSTOM,
                        activeSourceLabel = "自定义: ${selected.name}"
                    )
                }
                AppLogStore.w("PlaylistStore", "自定义源拉取失败: ${selected.url}")
            }
        }

        val builtin = loadBuiltinPlaylist(context)
        return EffectivePlaylist(
            content = builtin,
            mode = MODE_BUILTIN,
            activeSourceLabel = "内置源"
        )
    }

    private fun loadBuiltinPlaylist(context: Context): String {
        return runCatching {
            context.assets.open("channels.m3u").bufferedReader().use { it.readText() }
        }.getOrDefault("")
    }

    private fun loadFromUrl(url: String): String? {
        // 进程内源：只拼按需清单（零上游请求）；真正解析发生在播放器请求 /play?id=N 时
        if (url.startsWith(LOCAL_SOURCE_SCHEME)) {
            return runCatching { MiguBridge.buildOnDemandPlaylist("http://127.0.0.1:5221") }
                .onFailure { AppLogStore.w("PlaylistStore", "内嵌解析失败", it) }
                .getOrNull()
        }
        return runCatching {
            val connection = HttpFetcher.openConnection(url)
            connection.inputStream.bufferedReader().use { it.readText() }
        }.onFailure {
            AppLogStore.w("PlaylistStore", "Custom source fetch failed for $url", it)
        }.getOrNull()
    }

    private fun saveCustomSources(context: Context, sources: List<CustomSource>) {
        val array = JSONArray()
        for (source in sources) {
            array.put(
                JSONObject()
                    .put("id", source.id)
                    .put("name", source.name)
                    .put("url", source.url)
                    .put("usesPastedContent", source.usesPastedContent)
            )
        }
        getPrefs(context).edit().putString(KEY_SOURCES_JSON, array.toString()).apply()
    }

    private fun loadFromStoredContent(context: Context, id: String): String? {
        val raw = getPrefs(context).getString(KEY_PASTED_CONTENT_JSON, "{}") ?: "{}"
        val json = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        return json.optString(id).trim().ifEmpty { null }
    }

    private fun savePastedContent(context: Context, id: String, content: String) {
        val raw = getPrefs(context).getString(KEY_PASTED_CONTENT_JSON, "{}") ?: "{}"
        val json = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        json.put(id, content)
        getPrefs(context).edit().putString(KEY_PASTED_CONTENT_JSON, json.toString()).apply()
    }

    private fun removePastedContent(context: Context, id: String) {
        val raw = getPrefs(context).getString(KEY_PASTED_CONTENT_JSON, "{}") ?: "{}"
        val json = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        json.remove(id)
        getPrefs(context).edit().putString(KEY_PASTED_CONTENT_JSON, json.toString()).apply()
    }

    private fun setMode(context: Context, mode: String) {
        getPrefs(context).edit().putString(KEY_MODE, mode).apply()
        AppLogStore.i("PlaylistStore", "切换模式: $mode")
    }

    private fun setSelectedSourceId(context: Context, id: String?) {
        getPrefs(context).edit().putString(KEY_SELECTED_ID, id).apply()
    }

    private fun getPrefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
