package com.tivimatelite.player

import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerManagerSourceTest {

    private val source: String by lazy {
        java.io.File("src/main/java/com/tivimatelite/player/PlayerManager.kt").readText()
    }

    @Test
    fun source_uses_fsplayer_instead_of_ijkplayer() {
        assertTrue(source.contains("FSPlayer"))
        assertTrue(source.contains("com.debugly.fsplayer.player"))
        // 旧 IJK 内核不应再出现在 import 里
        assertTrue(!source.contains("import tv.danmaku.ijk.media.player"))
    }

    @Test
    fun source_copies_diyp_player_options() {
        // PLAYER(4)
        assertTrue(source.contains("OPT_CATEGORY_PLAYER, \"mediacodec\""))
        assertTrue(source.contains("OPT_CATEGORY_PLAYER, \"framedrop\""))
        assertTrue(source.contains("OPT_CATEGORY_PLAYER, \"packet-buffering\""))
        assertTrue(source.contains("OPT_CATEGORY_PLAYER, \"overlay-format\""))
    }

    @Test
    fun source_copies_diyp_format_options() {
        // FORMAT(1)
        assertTrue(source.contains("OPT_CATEGORY_FORMAT, \"user_agent\""))
        assertTrue(source.contains("OPT_CATEGORY_FORMAT, \"reconnect\""))
        assertTrue(source.contains("OPT_CATEGORY_FORMAT, \"probesize\""))
        assertTrue(source.contains("OPT_CATEGORY_FORMAT, \"analyzeduration\""))
        // CODEC(2)
        assertTrue(source.contains("OPT_CATEGORY_CODEC, \"skip_loop_filter\""))
    }

    @Test
    fun source_sets_diy_user_agent() {
        assertTrue(source.contains("\"SYTV/1.6\""))
    }

    @Test
    fun source_enables_avfilter_audio_gain() {
        // 音频增益：avfilter 链 volume(提增益) + alimiter(砖墙限幅，防削波)
        assertTrue(source.contains("OPT_CATEGORY_PLAYER, \"af\""))
        assertTrue(source.contains("volume=%s"))
        assertTrue(source.contains("alimiter=limit=0.95"))
    }

    @Test
    fun source_exposes_switchable_decoder_mode() {
        // 解码模式：两档枚举 + 唯一写入入口 + 软解时关闭 mediacodec
        assertTrue(source.contains("enum class DecoderMode"))
        assertTrue(source.contains("fun setDecoderMode"))
        assertTrue(source.contains("decoderMode == DecoderMode.AUTO"))
        assertTrue(source.contains("\"mediacodec\", if (hardwarePreferred) 1L else 0L"))
    }

    @Test
    fun source_exposes_clamped_adjustable_audio_gain() {
        // 后台可调：范围常量 + 钳位纯函数 + 唯一写入入口
        assertTrue(source.contains("AUDIO_GAIN_MIN"))
        assertTrue(source.contains("AUDIO_GAIN_MAX"))
        assertTrue(source.contains("fun clampAudioGain"))
        assertTrue(source.contains("fun setAudioGain"))
        assertTrue(source.contains("coerceIn(AUDIO_GAIN_MIN, AUDIO_GAIN_MAX)"))
    }

    @Test
    fun source_forces_opengl_renderer() {
        // 渲染后端必须显式走 OpenGL ES 3：目标机（S905L3 盒子）普遍无 Vulkan HAL，
        // 而 auto 会先试 Vulkan 再回退，拖慢起播且产生误导性告警。
        assertTrue(source.contains("\"video-renderer\""))
        assertTrue(source.contains("OPT_VIDEO_RENDERER = \"opengl\""))
    }

    @Test
    fun source_reapplies_options_after_reset() {
        // FSPlayer 的 reset() 会重建 native 实例，选项必须在 reset 之后重新下发，
        // 否则渲染后端与解码参数全部退化为默认值。
        val resetIdx = source.indexOf("p.reset()")
        val optionsIdx = source.indexOf("applyOptions(p)")
        assertTrue("play() 中应存在 reset() 调用", resetIdx > 0)
        assertTrue("applyOptions 必须在 reset() 之后调用", optionsIdx > resetIdx)
    }

    @Test
    fun source_has_player_unavailable_circuit_breaker() {
        // 构造失败属于不可恢复问题，必须熔断，不能上报 onError，
        // 否则会形成 onError → 切源 → play() → 构造失败 的递归重试风暴。
        assertTrue(source.contains("playerUnavailable"))
        assertTrue(source.contains("playerCreationFailed = true"))
        assertTrue(source.contains("playerUnavailable = true"))
    }
}
