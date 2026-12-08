package com.tivimatelite.player

import android.content.Context
import android.view.Surface
import com.debugly.fsplayer.player.FSPlayer
import com.debugly.fsplayer.player.IMediaPlayer
import com.tivimatelite.web.AppLogStore
import java.util.Locale

/**
 * FSPlayer 内核封装（debugly/fsplayer，源码级跟随上游）。
 *
 * 与旧版 IJKPlayer 的差异与对齐说明：
 *
 * 1. **渲染后端**：FSPlayer 的 Android 视频输出优先 Vulkan，但内置 OpenGL ES 3 回退
 *    （`video-renderer` 选项：`auto` / `opengl` / `vulkan`）。本项目目标机为晶晨 S905L3
 *    （Mali-G31，Android 9），低价盒子常缺 Vulkan HAL，因此统一显式指定
 *    `video-renderer=opengl`，直接走 ES3 路径，避免"先试 Vulkan 再回退"带来的
 *    初始化失败与首帧延迟。`auto` 亦可回退，但显式 opengl 路径更短更稳。
 *
 * 2. **选项分类常量**：`OPT_CATEGORY_FORMAT(1)` / `OPT_CATEGORY_CODEC(2)` /
 *    `OPT_CATEGORY_SWS(3)` / `OPT_CATEGORY_PLAYER(4)`，与旧 IJK 完全一致，
 *    已逐项核对 `libfsplayer.so` 内注册名，全部有效。
 *
 * 3. **API 形态**：`FSPlayer` 与 `IjkMediaPlayer` 同为 `IMediaPlayer` 实现，
 *    `setOption` / `setSurface` / `setDataSource` / `prepareAsync` / `reset` /
 *    `getVideoCachedDuration` 等签名一致，迁移为"改包名 + 改类名"级别。
 *
 * 4. **实例生命周期**：FSPlayer 的 `reset()` 会释放并重建 native 实例，
 *    因此每次 prepare 前都必须重新下发全部选项（见 [applyOptions]）。
 */
object PlayerManager {
    private const val TAG = "PlayerManager"

    // ---- 播放选项（沿用 DIYP 对内 JS 移植而来的 IPTV 播放参数）----
    private const val USER_AGENT = "SYTV/1.6"
    private const val OPT_PROBESIZE = "1024000"
    private const val OPT_ANALYZEDURATION = "2000000"
    private const val OPT_SKIP_LOOP_FILTER = 48L               // 0x30, CODEC 类别
    private const val OPT_FRAMEDROP = 5L
    private const val OPT_OVERLAY_FORMAT_RV32 = 842225234L     // SDL_FCC_RV32

    /**
     * 视频渲染后端。固定用 OpenGL ES 3 而非 `auto`：
     * 目标机 S905L3 盒子普遍没有 Vulkan HAL，`auto` 会先尝试 Vulkan、失败再回退，
     * 既拖慢起播又在部分机型上产生误导性告警；显式 opengl 直接命中可用路径。
     * 若后续确认目标机具备可用 Vulkan，可放开为 "auto" 走 Vulkan 硬解直出。
     */
    private const val OPT_VIDEO_RENDERER = "opengl"

    // ---- 音频增益（avfilter）----
    // 前提：FSPlayer 基于 FFmpeg 8.x 构建，已启用 avfilter（`af` 选项已注册，
    // volume/alimiter/dynaudnorm 等滤镜可用，已在 libfsplayer.so 中核对字符串）。
    // 不失真增益思路：volume 先把整体电平抬起来，再用 alimiter 做"砖墙"限幅，
    // 峰值被钳在 0.95(-0.45dBFS) 以内 —— 因此不会发生硬削波（削顶失真）；
    // level=0 关闭 alimiter 的自动回补，避免自适应增益来回抖动（音量忽大忽小）。
    // 备选（拉平响度而非单纯提增益）：dynaudnorm=f=250:g=15:p=0.9 —— 自适应、同样无削波风险，
    // 但对音乐类节目会有轻微"抽气"感，故不作默认。
    private const val AUDIO_GAIN_FILTER = "volume=%s,alimiter=limit=0.95:attack=5:release=50:level=0"

    /** 默认音频增益倍数（1.0 = 原始音量；<=1.0 表示直通、不挂滤镜）。 */
    const val DEFAULT_AUDIO_GAIN = 1.6f

    /**
     * 后台可调增益范围（含端点）。下界 1.0：低于原始音量不走本增益链，
     * 日常音量由电视/遥控控制；上界 3.0 约 +9.5dB，再高只会被 alimiter 压扁、
     * 白白损失动态范围。Web 后台滑块范围与此保持一致。
     */
    const val AUDIO_GAIN_MIN = 1.0f
    const val AUDIO_GAIN_MAX = 3.0f

    /**
     * 钳位到后台可调范围。纯函数：不写日志、不触碰 Android API，
     * 便于被 [com.tivimatelite.web.AudioGainPrefs] 的读写两端同时复用。
     */
    fun clampAudioGain(value: Float): Float = value.coerceIn(AUDIO_GAIN_MIN, AUDIO_GAIN_MAX)

    enum class PlaybackState { IDLE, BUFFERING, READY, ENDED }

    /**
     * 视频解码模式。
     *
     * 只有两档，因为内核没有"强制硬解"这个能力：`mediacodec=1` 的语义是"允许使用硬解"，
     * 一旦某路流的编码或设备不支持，它内部会自己退回 ffmpeg 软解，外部关不掉这个回退。
     * 所以对外只暴露"硬解优先"与"仅软解"，后者把 `mediacodec` 关掉，用于排查花屏/黑屏。
     */
    enum class DecoderMode(val key: String) {
        AUTO("auto"),
        SOFTWARE("sw");

        companion object {
            fun fromKey(value: String?): DecoderMode {
                return values().firstOrNull { it.key == value } ?: AUTO
            }
        }
    }

    /** 播放事件回调（替代 ExoPlayer 的 Player.Listener）。 */
    interface Events {
        fun onError(errorWhat: Int, errorExtra: Int)
        fun onStateChanged(state: PlaybackState)
        fun onIsPlayingChanged(isPlaying: Boolean)
        fun onVideoSizeChanged(width: Int, height: Int, sarNum: Int, sarDen: Int)
    }

    @Volatile
    private var player: FSPlayer? = null

    /**
     * 若原生库加载失败（例如 APK 未打包对应 ABI 的 `libfsplayer.so`），构造会抛
     * `UnsatisfiedLinkError`。一旦失败即置位，避免 channelSwitcher 每换一次源就重建
     * 播放器导致重试风暴——ABI 缺失不会在运行期自愈。
     */
    @Volatile
    private var playerCreationFailed = false

    /**
     * 播放器不可用熔断标志。
     *
     * 旧版 FSPlayer 实验里，`getPlayer()` 构造失败会走 `events.onError(...)` 上报，
     * 而上层 `channelSwitcher` 收到 onError 后立刻切下一条源并再次 `play()` →
     * 再次 `getPlayer()` → 再次失败，形成递归重试风暴（实测 13 次后才随源耗尽停止）。
     *
     * 这里把"构造失败"与"播放失败"两种语义分开：构造失败属于**不可恢复**的
     * 设备/打包问题，直接置位熔断并静默返回 null，不再向上抛 onError，
     * 从而彻底切断递归链路。真正的播放失败（解码错误、连不上源）仍走 onError，
     * 由切源逻辑正常兜底。
     */
    @Volatile
    private var playerUnavailable = false

    @Volatile
    private var events: Events? = null

    @Volatile
    private var currentSurface: Surface? = null

    @Volatile
    var playbackState: PlaybackState = PlaybackState.IDLE
        private set

    @Volatile
    var playWhenReady: Boolean = false
        private set

    @Volatile
    var currentUrl: String? = null
        private set

    /**
     * 音频增益倍数（线性，1.0 = 原始音量）。选项须在 prepare 之前设置，
     * 因此修改后于下一次 [play] 生效。
     *
     * 只读对外暴露：全部写入走 [setAudioGain]，保证越界钳位与日志不被绕过。
     */
    @Volatile
    var audioGain: Float = DEFAULT_AUDIO_GAIN
        private set

    /**
     * 设置音频增益（越界先钳位再生效）。只更新后续 [play] 会读取的值——
     * 已在播放的流要重新 prepare 才会套用新滤镜，Web 后台的改动由
     * `ReadyStallWatch.startAudioGainWatcher` 观察到后触发重播完成生效。
     */
    fun setAudioGain(value: Float) {
        val clamped = clampAudioGain(value)
        if (audioGain == clamped) return
        audioGain = clamped
        AppLogStore.i(TAG, "audioGain -> $clamped")
    }

    fun getPlayer(context: Context): FSPlayer? {
        player?.let { return it }
        if (playerCreationFailed || playerUnavailable) return null

        var created: FSPlayer? = null
        var failure: Throwable? = null
        synchronized(this) {
            created = player
            if (created == null && !playerCreationFailed && !playerUnavailable) {
                try {
                    created = createPlayer().also { player = it }
                } catch (t: Throwable) {
                    // 构造失败通常源于原生库加载失败（UnsatisfiedLinkError），
                    // 或渲染后端初始化失败。兜住 Error 防止整个 App 崩溃。
                    // 两种情况都属不可恢复，置位永久失败标志并熔断重试。
                    playerCreationFailed = true
                    playerUnavailable = true
                    failure = t
                }
            }
        }

        failure?.let {
            AppLogStore.e(TAG, "FSPlayer 创建失败：原生库加载或渲染后端初始化异常（检查 ABI / 渲染后端）", it)
            // 注意：此处**不**回调 events.onError —— 构造失败不可恢复，
            // 上报会导致 onError → 切源 → play() → 构造失败 的递归重试风暴。
        }
        return created
    }

    fun setEvents(value: Events?) {
        events = value
    }

    /**
     * 视频解码模式。选项只在 prepare 时读取，因此修改后需重播当前频道才生效。
     */
    @Volatile
    var decoderMode: DecoderMode = DecoderMode.AUTO
        private set

    /** 设置解码模式并记日志；越界/未知值由 [DecoderMode.fromKey] 兜底成 AUTO。 */
    fun setDecoderMode(mode: DecoderMode) {
        if (decoderMode == mode) return
        decoderMode = mode
        AppLogStore.i(TAG, "decoder mode -> ${mode.key}")
    }

    fun play(context: Context, url: String) {
        val p = getPlayer(context) ?: run {
            AppLogStore.e(TAG, "play() aborted: FSPlayer 不可用，url=$url")
            return
        }
        currentUrl = url
        playWhenReady = true
        AppLogStore.i(TAG, "play url=$url decoder=${decoderMode.key} audioGain=$audioGain")
        setState(PlaybackState.BUFFERING)
        runCatching {
            p.reset()
            // FSPlayer 的 reset() 会重建 native 实例，选项必须在 reset 之后重新下发，
            // 否则渲染后端与解码参数都会丢失（退化为默认行为）。
            applyOptions(p)
            currentSurface?.let { p.setSurface(it) }
            p.setDataSource(url)
            p.prepareAsync()
        }.onFailure {
            AppLogStore.e(TAG, "play() failed for $url", it)
            events?.onError(IMediaPlayer.MEDIA_ERROR_UNKNOWN, 0)
        }
    }

    fun pause() {
        playWhenReady = false
        player?.pause()
    }

    fun release() {
        synchronized(this) {
            player?.release()
            player = null
            // 释放后允许下次 getPlayer 重新尝试构造（例如 Activity 重建 / App 重启）。
            playerCreationFailed = false
            playerUnavailable = false
        }
        currentUrl = null
        playWhenReady = false
        setState(PlaybackState.IDLE)
    }

    fun setSurface(surface: Surface?) {
        currentSurface = surface
        player?.setSurface(surface)
    }

    fun currentPositionMs(): Long = runCatching { player?.currentPosition ?: 0L }.getOrDefault(0L)

    /** FSPlayer 的视频缓存时长(ms)，作为 bufferedPosition 的近似。 */
    fun bufferedPositionMs(): Long = runCatching { player?.videoCachedDuration ?: 0L }.getOrDefault(0L)

    fun isPlaying(): Boolean = runCatching { player?.isPlaying ?: false }.getOrDefault(false)

    private fun setState(next: PlaybackState) {
        if (playbackState == next) return
        playbackState = next
        events?.onStateChanged(next)
    }

    private fun createPlayer(): FSPlayer {
        AppLogStore.i(TAG, "createPlayer: FSPlayer renderer=$OPT_VIDEO_RENDERER")
        val p = FSPlayer()
        runCatching { FSPlayer.native_setLogLevel(FSPlayer.IJK_LOG_WARN) }

        p.setOnPreparedListener { mp ->
            AppLogStore.i(TAG, "onPrepared")
            setState(PlaybackState.READY)
            runCatching { mp.start() }
        }
        p.setOnErrorListener { _, what, extra ->
            AppLogStore.w(TAG, "onError what=$what extra=$extra")
            setState(PlaybackState.IDLE)
            events?.onError(what, extra)
            true
        }
        p.setOnCompletionListener {
            AppLogStore.i(TAG, "onCompletion")
            setState(PlaybackState.ENDED)
        }
        p.setOnInfoListener { _, what, extra ->
            when (what) {
                IMediaPlayer.MEDIA_INFO_BUFFERING_START -> setState(PlaybackState.BUFFERING)
                IMediaPlayer.MEDIA_INFO_BUFFERING_END -> setState(PlaybackState.READY)
            }
            true
        }
        p.setOnVideoSizeChangedListener { _, width, height, sarNum, sarDen ->
            AppLogStore.i(TAG, "videoSize ${width}x$height sar=$sarNum:$sarDen")
            events?.onVideoSizeChanged(width, height, sarNum, sarDen)
        }
        return p
    }

    /**
     * FSPlayer 的 IPTV 播放选项：音频增益 + 直播低延迟 + 自动重连 + 可切换的硬/软解。
     *
     * 必须在 [FSPlayer.reset] 之后、prepare 之前调用：FSPlayer 的 reset 会重建
     * native 实例，旧选项不会被保留。
     */
    private fun applyOptions(p: FSPlayer) {
        // 渲染后端：必须在 prepare 前设定，且须早于解码器选择。
        // 显式 opengl = 直接走 OpenGL ES 3，绕开 Vulkan 初始化与其失败回退路径。
        p.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "video-renderer", OPT_VIDEO_RENDERER)

        // PLAYER(4)
        // mediacodec=0 时全程走 ffmpeg 软解，用于排查硬解花屏/黑屏；
        // 置 1 后若某路流硬解不可用，内部仍会自动回退软解，外部无法强制。
        val hardwarePreferred = decoderMode == DecoderMode.AUTO
        p.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "mediacodec", if (hardwarePreferred) 1L else 0L)
        if (hardwarePreferred) {
            p.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "mediacodec-all-videos", 1L)
            p.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "mediacodec-avc", 1L)
            p.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "mediacodec-hevc", 1L)
            p.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "mediacodec-mpeg2", 1L)
            p.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "mediacodec-mpeg4", 1L)
            p.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "mediacodec-handle-resolution-change", 1L)
        }
        p.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "framedrop", OPT_FRAMEDROP)
        p.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "overlay-format", OPT_OVERLAY_FORMAT_RV32)
        p.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "packet-buffering", 0L)
        // 音频增益：avfilter 链（`af` 同属 PLAYER(4) 类别，仅在 CONFIG_AVFILTER 下注册）
        buildAudioFilterChain()?.let {
            p.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "af", it)
        }

        // FORMAT(1)
        p.setOption(FSPlayer.OPT_CATEGORY_FORMAT, "user_agent", USER_AGENT)
        p.setOption(FSPlayer.OPT_CATEGORY_FORMAT, "probesize", OPT_PROBESIZE)
        p.setOption(FSPlayer.OPT_CATEGORY_FORMAT, "analyzeduration", OPT_ANALYZEDURATION)
        p.setOption(FSPlayer.OPT_CATEGORY_FORMAT, "reconnect", 1L)

        // CODEC(2)
        p.setOption(FSPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", OPT_SKIP_LOOP_FILTER)
    }

    /**
     * 组装 avfilter 音频增益链：`volume=<gain>,alimiter=...`。
     *
     * 返回 null 表示直通：gain<=1.0 时不挂滤镜，避免对本身已足够响的源做无谓限幅。
     * 语法按 ffmpeg 校验（内核为 FFmpeg 8.x），滤镜名与选项均已在 libfsplayer.so 中确认存在。
     */
    private fun buildAudioFilterChain(): String? {
        if (audioGain <= 1.0f) return null
        val gain = String.format(Locale.US, "%.2f", audioGain)
        return String.format(Locale.US, AUDIO_GAIN_FILTER, gain)
    }
}
