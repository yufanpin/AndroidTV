package com.tivimatelite.web

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 后台功能回归测试。
 *
 * 历史做法是扫描 LocalAdminServer.kt 里内嵌的 HTML 字符串；重构后页面搬到了
 * `src/main/assets/web/`，断言对象随之转到资源文件，但覆盖的功能点保持一致：
 * 路由注册、开机自启开关、粘贴源入口、音频增益滑块、零外网依赖。
 */
class AdminFeatureSourceTest {

    private fun source(path: String): String = File(path).readText()

    private val serverSource by lazy { source("src/main/java/com/tivimatelite/web/LocalAdminServer.kt") }
    private val indexHtml by lazy { source("src/main/assets/web/index.html") }
    private val appJs by lazy { source("src/main/assets/web/app.js") }
    private val adminCss by lazy { source("src/main/assets/web/admin.css") }

    @Test
    fun localAdminServer_servesAssetPagesAndJsonState() {
        assertTrue(serverSource.contains("web/index.html"))
        assertTrue(serverSource.contains("web/logs.html"))
        assertTrue(serverSource.contains("/api/state"))
        assertTrue(serverSource.contains("web/admin.css"))
    }

    @Test
    fun localAdminServer_keepsLegacyFormRoutesForCompatibility() {
        assertTrue(serverSource.contains("/boot/toggle"))
        assertTrue(serverSource.contains("/source/add-content"))
        assertTrue(serverSource.contains("/audio/gain"))
        assertTrue(serverSource.contains("/source/select"))
        assertTrue(serverSource.contains("/source/delete"))
    }

    @Test
    fun webAssets_containBootToggleAndPasteContentEntry() {
        assertTrue(indexHtml.contains("bootToggle"))
        assertTrue(indexHtml.contains("开机自动启动"))
        assertTrue(indexHtml.contains("粘贴内容"))
        assertTrue(appJs.contains("/source/add-content"))
        assertTrue(appJs.contains("/boot/toggle"))
    }

    @Test
    fun localAdminServer_exposesDecoderModeSwitch() {
        assertTrue(serverSource.contains("/decoder/mode"))
        assertTrue(serverSource.contains("DecoderPrefs.load"))
        assertTrue(indexHtml.contains("decoderSwitch"))
        assertTrue(appJs.contains("/decoder/mode"))
    }

    @Test
    fun webAssets_containAdjustableAudioGainControl() {
        assertTrue(indexHtml.contains("type=\"range\""))
        assertTrue(indexHtml.contains("gainRange"))
        assertTrue(indexHtml.contains("音频增益"))
        assertTrue(appJs.contains("/audio/gain"))
    }

    @Test
    fun webAssets_areLinkedAndStylingIsBundled() {
        assertTrue(indexHtml.contains("/admin.css"))
        assertTrue(indexHtml.contains("/app.js"))
        assertTrue(adminCss.contains("--accent"))
        // 零外网依赖：不得通过 src/href/url() 引用任何远程资源
        assertTrue(!indexHtml.contains("src=\"http"))
        assertTrue(!indexHtml.contains("href=\"http"))
        assertTrue(!adminCss.contains("url(http"))
    }

    @Test
    fun playlistStore_containsPastedContentSupport() {
        val source = File(
            "src/main/java/com/tivimatelite/web/PlaylistStore.kt"
        ).readText()

        assertTrue(source.contains("addCustomSourceWithContent"))
        assertTrue(source.contains("KEY_PASTED_CONTENT_JSON"))
        assertTrue(source.contains("loadFromStoredContent"))
        assertTrue(source.contains("savePastedContent"))
    }

    @Test
    fun audioGainPrefs_persistsClampedGainViaPlayerManager() {
        val source = File(
            "src/main/java/com/tivimatelite/web/AudioGainPrefs.kt"
        ).readText()

        assertTrue(source.contains("audio_prefs"))
        assertTrue(source.contains("\"gain\""))
        assertTrue(source.contains("fun loadGain"))
        assertTrue(source.contains("fun saveGain"))
        assertTrue(source.contains("PlayerManager.clampAudioGain"))
    }

    @Test
    fun localAdminServer_exposesSourceEditingRoutes() {
        assertTrue(serverSource.contains("/source/detail"))
        assertTrue(serverSource.contains("/source/update"))
        assertTrue(serverSource.contains("PlaylistStore.updateCustomSource"))
        assertTrue(appJs.contains("/source/detail"))
        assertTrue(appJs.contains("/source/update"))
        assertTrue(indexHtml.contains("编辑"))
        assertTrue(adminCss.contains(".source-editor"))
    }

    @Test
    fun playlistStore_supportsUpdatingExistingSource() {
        val source = File(
            "src/main/java/com/tivimatelite/web/PlaylistStore.kt"
        ).readText()

        assertTrue(source.contains("fun updateCustomSource"))
        assertTrue(source.contains("fun getPastedContent"))
    }

    @Test
    fun playlistStore_seedsBuiltInSourceOnceOnFirstLaunch() {
        val store = source("src/main/java/com/tivimatelite/web/PlaylistStore.kt")
        val splash = source("src/main/java/com/tivimatelite/SplashActivity.kt")

        assertTrue(store.contains("fun seedDefaultSourceIfNeeded"))
        assertTrue(store.contains("KEY_DEFAULT_SOURCE_SEEDED"))
        assertTrue(store.contains("BuildConfig.MIGU_LIST_URL"))
        assertTrue(splash.contains("seedDefaultSourceIfNeeded"))
        assertTrue(source("build.gradle.kts").contains("MIGU_LIST_URL"))
    }

    @Test
    fun miguKernel_isEmbeddedAndServedLocally() {
        val store = source("src/main/java/com/tivimatelite/web/PlaylistStore.kt")
        val server = source("src/main/java/com/tivimatelite/web/LocalAdminServer.kt")
        val bridge = source("src/main/java/com/tivimatelite/migu/MiguBridge.kt")
        val splash = source("src/main/java/com/tivimatelite/SplashActivity.kt")

        // 默认源走进程内伪协议，不再依赖外部 IP
        assertTrue(store.contains("migu-local://"))
        assertTrue(store.contains("MiguBridge.buildOnDemandPlaylist"))
        assertTrue(store.contains("LEGACY_DEFAULT_URL_PREFIX"))
        // 后台直出 + 外部播放器可订阅
        assertTrue(server.contains("/migu.m3u"))
        assertTrue(server.contains("/play"))
        assertTrue(bridge.contains("Migu.buildPlaylistOnDemand"))
        assertTrue(bridge.contains("Migu.resolveOnDemand"))
        assertTrue(server.contains("MiguBridge.buildPlaylist"))
        // 绑定面与预热
        assertTrue(bridge.contains("Migu.buildPlaylist"))
        assertTrue(splash.contains("MiguBridge.buildPlaylist"))
        // 后台可观测：存活状态 / 内核日志 / 强制重检
        assertTrue(server.contains("/api/migu/status"))
        assertTrue(server.contains("/api/migu/logs"))
        assertTrue(server.contains("/api/migu/refresh"))
        assertTrue(bridge.contains("Migu.statusJSON"))
        assertTrue(indexHtml.contains("miguList"))
    }

    @Test
    fun manifest_containsBootReceiverPermissionAndRegistration() {
        val source = File(
            "src/main/AndroidManifest.xml"
        ).readText()

        assertTrue(source.contains("android.permission.RECEIVE_BOOT_COMPLETED"))
        assertTrue(source.contains("android.intent.action.BOOT_COMPLETED"))
        assertTrue(source.contains(".BootReceiver"))
    }
}
