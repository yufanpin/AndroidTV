package com.tivimatelite

import android.net.TrafficStats
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.SurfaceHolder
import androidx.appcompat.app.AppCompatActivity
import com.tivimatelite.data.RemotePlaylistRepository
import com.tivimatelite.databinding.ActivityMainBinding
import com.tivimatelite.input.InputHandler
import com.tivimatelite.loader.ChannelGroup
import com.tivimatelite.loader.ChannelLoader
import com.tivimatelite.monitor.PlayerSnapshot
import com.tivimatelite.monitor.ReadyStallWatch
import com.tivimatelite.player.PlayableHostStore
import com.tivimatelite.player.PlayerManager
import com.tivimatelite.player.PlaybackHistoryStore
import com.tivimatelite.switcher.ChannelSwitcher
import com.tivimatelite.ui.ChannelOverlay
import com.tivimatelite.ysp.YspResolver
import com.tivimatelite.web.AppLogStore
import com.tivimatelite.web.AudioGainPrefs
import com.tivimatelite.web.DecoderPrefs
import com.tivimatelite.web.FileLogStore
import com.tivimatelite.web.LocalAdminServerManager
import com.tivimatelite.web.PlaylistStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val scope = MainScope()

    private var channelGroups: List<ChannelGroup> = emptyList()
    private var currentChannelIndex = -1
    private var currentSourceIndex = 0
    private var backendInfoHideJob: Job? = null
    private var reloadChannelsJob: Job? = null
    // YSP 央视频源异步解析任务：快速切台时取消上一次未完成的解析，避免竞态
    private var yspResolveJob: Job? = null
    private lateinit var inputHandler: InputHandler
    private lateinit var channelOverlay: ChannelOverlay
    private lateinit var channelLoader: ChannelLoader
    private lateinit var channelSwitcher: ChannelSwitcher
    private lateinit var readyStallWatch: ReadyStallWatch
    private var readyStallIgnoreUntilMs = 0L
    private var lastReadyStallRecoveryAtMs = 0L
    private var lastPlaylistFingerprint: String? = null
    private var activePlaylistSource = "local assets/channels.m3u"

    /** 本次退到后台是否是我们主动暂停了播放；回到前台据此决定要不要接着播 */
    private var pausedByLifecycle = false

    /** SurfaceHolder.Callback ȷ�����洴��/�ؽ�ʱ������ʱ��棬�ƹ� Amlogic HWC ������� bug */
    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            PlayerManager.getPlayer(this@MainActivity)
            PlayerManager.setSurface(holder.surface)
            // surface 重建（切后台回来、Activity 重建）后同样需要把播放接上
            resumePlaybackIfPaused()
        }
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {}
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            PlayerManager.setSurface(null)
        }
    }

    /**
     * 智能播放入口：普通地址直接播放；ysp:// / webview://央视频 源先异步解析成真实 m3u8。
     * 解析期间保留 ChannelSwitcher 的加载超时（12s），失败则走既有故障转移切下一源。
     * 快速切台时取消上一次解析，避免旧结果覆盖新频道。
     */
    private fun playSmartUrl(url: String) {
        if (!YspResolver.isYspUrl(url)) {
            PlayerManager.play(this, url)
            return
        }
        yspResolveJob?.cancel()
        AppLogStore.i(TAG, "YSP resolving: $url")
        yspResolveJob = scope.launch {
            val resolved = try {
                withTimeout(YSP_RESOLVE_TIMEOUT_MS) { YspResolver.resolve(url) }
            } catch (t: Throwable) {
                AppLogStore.w(TAG, "YSP resolve timeout/error: ${t.message}")
                null
            }
            if (!isActive) return@launch
            if (resolved != null) {
                AppLogStore.i(TAG, "YSP resolved -> ${resolved.take(160)}")
                PlayerManager.play(this@MainActivity, resolved)
            } else {
                AppLogStore.w(TAG, "YSP resolve failed, failover to next source")
                channelSwitcher.playNextSourceForCurrentChannel("ysp_resolve_failed")
            }
        }
    }

    private val playerListener = object : PlayerManager.Events {
        override fun onError(errorWhat: Int, errorExtra: Int) {
            FileLogStore.w(TAG, "onError what=$errorWhat extra=$errorExtra")
            cancelReadyStallWatch()
            // P0: 记忆移除——线路播放失�?
            val currentUrl = PlayerManager.currentUrl
            if (currentUrl != null) {
                PlayableHostStore.removeHost(this@MainActivity, currentUrl)
                AppLogStore.i(TAG, "Removed failed host from playable hosts: $currentUrl")
            }
            AppLogStore.w(TAG, "Playback error, trying next source")
            channelSwitcher.playNextSourceForCurrentChannel("player_error")
        }

        override fun onStateChanged(state: PlayerManager.PlaybackState) {
            FileLogStore.i(TAG, "onStateChanged: $state")
            when (state) {
                PlayerManager.PlaybackState.BUFFERING -> {
                    cancelReadyStallWatch()
                    channelSwitcher.scheduleBufferingFailover()
                }
                PlayerManager.PlaybackState.READY -> {
                    channelSwitcher.cancelBufferingFailover()
                    channelSwitcher.cancelLoadTimeout()
                    startReadyStallWatch()
                    // P0: 线路播放成功→记忆域�?
                    val url = PlayerManager.currentUrl
                    if (url != null) {
                        PlayableHostStore.addHost(this@MainActivity, url)
                    }
                }
                PlayerManager.PlaybackState.ENDED -> {
                    cancelReadyStallWatch()
                    channelSwitcher.playNextSourceForCurrentChannel("state_ended")
                }
                PlayerManager.PlaybackState.IDLE -> {}
            }
        }

        override fun onVideoSizeChanged(width: Int, height: Int, sarNum: Int, sarDen: Int) {
            FileLogStore.i(TAG, "onVideoSizeChanged: ${width}x$height sar=$sarNum:$sarDen")
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            FileLogStore.i(TAG, "onIsPlayingChanged: $isPlaying")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileLogStore.init(this)
        FileLogStore.i(TAG, "onCreate savedInstanceState=$savedInstanceState")
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.playerSurface.setZOrderMediaOverlay(true)
        binding.backendInfoText.bringToFront()
        binding.channelBadge.root.bringToFront()
        binding.netSpeedText.bringToFront()

        LocalAdminServerManager.start(this)
        AppLogStore.i(TAG, "Admin ready at ${LocalAdminServerManager.getAdminUrl()}")

        channelOverlay = ChannelOverlay(
            scope = scope,
            root = binding.channelBadge.root,
            numberText = binding.channelBadge.channelBadgeNumber,
            nameText = binding.channelBadge.channelBadgeName,
            metaText = binding.channelBadge.channelBadgeMeta,
            accent = binding.channelBadge.channelBadgeAccent
        )

        channelLoader = ChannelLoader(this)
        channelSwitcher = ChannelSwitcher(
            scope = scope,
            getChannelGroups = { channelGroups },
            getCurrentChannelIndex = { currentChannelIndex },
            setCurrentChannelIndex = { currentChannelIndex = it },
            getCurrentSourceIndex = { currentSourceIndex },
            setCurrentSourceIndex = { currentSourceIndex = it },
            getActivePlaylistSource = { activePlaylistSource },
            showChannelOverlay = { info -> channelOverlay.show(info) },
            onReadyStallWarmup = {
                cancelReadyStallWatch()
                readyStallIgnoreUntilMs = System.currentTimeMillis() + READY_STALL_WARMUP_MS
            },
            savePlayback = { channelName, sourceIndex, url ->
                PlaybackHistoryStore.saveLastPlayedChannel(this, channelName, sourceIndex, url)
            },
            playUrl = { url -> playSmartUrl(url) },
            logInfo = { message ->
                AppLogStore.i(TAG, message)
                FileLogStore.i(TAG, message)
            },
            logWarning = { message -> AppLogStore.w(TAG, message) },
            logError = { message ->
                FileLogStore.e(TAG, message)
                AppLogStore.e(TAG, message)
            },
            getNowMs = { System.currentTimeMillis() },
            isPlayerBufferingAndPlaying = {
                PlayerManager.playbackState == PlayerManager.PlaybackState.BUFFERING && PlayerManager.playWhenReady
            },
            getPlayableHosts = { PlayableHostStore.getHosts(this@MainActivity) }
        )
        readyStallWatch = ReadyStallWatch(
            scope = scope,
            getPlayerSnapshot = {
                PlayerSnapshot(
                    isReady = PlayerManager.playbackState == PlayerManager.PlaybackState.READY,
                    playWhenReady = PlayerManager.playWhenReady,
                    currentPositionMs = PlayerManager.currentPositionMs(),
                    isPlaying = PlayerManager.isPlaying(),
                    bufferedPositionMs = PlayerManager.bufferedPositionMs()
                )
            },
            getNowMs = { System.currentTimeMillis() },
            getTotalRxBytes = { TrafficStats.getTotalRxBytes() },
            getPlaylistFingerprint = { PlaylistStore.getConfigFingerprint(this) },
            onPlaylistChanged = {
                lastPlaylistFingerprint = PlaylistStore.getConfigFingerprint(this)
                AppLogStore.i(TAG, "Playlist config changed, reloading channels")
                reloadChannelsKeepingCurrent()
            },
            getAudioGain = { AudioGainPrefs.loadGain(this) },
            onAudioGainChanged = { newGain ->
                PlayerManager.setAudioGain(newGain)
                if (PlayerManager.currentUrl != null && PlayerManager.playWhenReady) {
                    // IJK 的 af 选项只在 prepare 时读取，播放中必须重播才会套用新增益
                    AppLogStore.i(TAG, "Audio gain -> $newGain, replaying current source")
                    FileLogStore.i(TAG, "Audio gain -> $newGain, replaying current source")
                    channelSwitcher.playCurrentSource(resetAttempts = true)
                } else {
                    AppLogStore.i(TAG, "Audio gain -> $newGain, will apply on next play")
                    FileLogStore.i(TAG, "Audio gain -> $newGain, will apply on next play")
                }
            },
            onReadyStallDetected = { reason ->
                lastReadyStallRecoveryAtMs = System.currentTimeMillis()
                channelSwitcher.playNextSourceForCurrentChannel(reason)
            },
            onSpeedText = { text -> binding.netSpeedText.text = text },
            onHeartbeat = { message -> FileLogStore.i(TAG, message) },
            logWarning = { message -> AppLogStore.w(TAG, message) },
            onPlaybackStalled = { reason ->
                AppLogStore.w(TAG, "Playback stall recovery: $reason, replaying current source")
                FileLogStore.w(TAG, "Playback stall recovery: $reason, replaying current source")
                channelSwitcher.playCurrentSource(resetAttempts = true)
            },
            getDecoderMode = { DecoderPrefs.load(this).key },
            onDecoderModeChanged = { key ->
                val mode = PlayerManager.DecoderMode.fromKey(key)
                PlayerManager.setDecoderMode(mode)
                AppLogStore.i(TAG, "Decoder mode -> ${mode.key}, replaying current source")
                FileLogStore.i(TAG, "Decoder mode -> ${mode.key}, replaying current source")
                channelSwitcher.playCurrentSource(resetAttempts = true)
            }
        )
        inputHandler = InputHandler(
            scope = scope,
            channelCountProvider = { channelGroups.size },
            onChannelRequest = { targetIndex -> channelSwitcher.switchChannelImmediately(targetIndex) },
            // 输入预览沿用浮层，但隐藏时机由 InputHandler 自己按"输入缓冲"续期
            showOverlay = { info -> channelOverlay.show(info, autoHideMs = 0) },
            hideOverlay = { channelOverlay.hide() },
            channelNameProvider = { index -> channelGroups.getOrNull(index)?.name }
        )

        PlayerManager.setEvents(playerListener)
        // Register SurfaceHolder.Callback ONCE �� never removed, ensures surface lifecycle is tracked
        binding.playerSurface.holder.addCallback(surfaceCallback)
        attachPlayerSurface()

        // 先于首次 prepare 应用持久化增益与解码模式，保证开机首个频道就用对配置
        PlayerManager.setAudioGain(AudioGainPrefs.loadGain(this))
        PlayerManager.setDecoderMode(DecoderPrefs.load(this))
        lastPlaylistFingerprint = PlaylistStore.getConfigFingerprint(this)
        loadChannels()
        readyStallWatch.startPlaylistWatcher(lastPlaylistFingerprint.orEmpty())
        readyStallWatch.startNetworkSpeedMonitor()
        readyStallWatch.startHeartbeat()
        readyStallWatch.startAudioGainWatcher(AudioGainPrefs.loadGain(this))
        readyStallWatch.startDecoderModeWatcher(DecoderPrefs.load(this).key)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)

        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                requestSwitchByDelta(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                requestSwitchByDelta(1)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                channelSwitcher.requestSourceSwitchByDelta(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                channelSwitcher.requestSourceSwitchByDelta(1)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> true
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_INFO -> {
                toggleBackendInfo()
                true
            }
            KeyEvent.KEYCODE_0,
            KeyEvent.KEYCODE_1,
            KeyEvent.KEYCODE_2,
            KeyEvent.KEYCODE_3,
            KeyEvent.KEYCODE_4,
            KeyEvent.KEYCODE_5,
            KeyEvent.KEYCODE_6,
            KeyEvent.KEYCODE_7,
            KeyEvent.KEYCODE_8,
            KeyEvent.KEYCODE_9,
            KeyEvent.KEYCODE_NUMPAD_0,
            KeyEvent.KEYCODE_NUMPAD_1,
            KeyEvent.KEYCODE_NUMPAD_2,
            KeyEvent.KEYCODE_NUMPAD_3,
            KeyEvent.KEYCODE_NUMPAD_4,
            KeyEvent.KEYCODE_NUMPAD_5,
            KeyEvent.KEYCODE_NUMPAD_6,
            KeyEvent.KEYCODE_NUMPAD_7,
            KeyEvent.KEYCODE_NUMPAD_8,
            KeyEvent.KEYCODE_NUMPAD_9 -> {
                inputHandler.handleKeyCode(event.keyCode)
            }
            else -> super.dispatchKeyEvent(event)
        }
    }

    override fun onStart() {
        super.onStart()
        FileLogStore.i(TAG, "onStart")
        attachPlayerSurface()
    }

    override fun onStop() {
        FileLogStore.i(TAG, "onStop")
        // Keep SurfaceHolder.Callback registered - it will receive surfaceCreated on resume
        super.onStop()
        // 只记录"我们自己暂停过"，避免把本来就没在播的状态也算进来
        pausedByLifecycle = PlayerManager.playWhenReady
        readyStallWatch.setPlaybackExpected(false)
        PlayerManager.pause()
    }

    override fun onDestroy() {
        FileLogStore.i(TAG, "onDestroy isFinishing=$isFinishing")
        pausedByLifecycle = false
        readyStallWatch.setPlaybackExpected(false)
        PlayerManager.setEvents(null)
        PlayerManager.setSurface(null)
        binding.playerSurface.alpha = 0f
        backendInfoHideJob?.cancel()
        reloadChannelsJob?.cancel()
        inputHandler.cancel()
        channelSwitcher.cancel()
        readyStallWatch.cancel()
        scope.cancel()
        if (isFinishing) {
            PlayerManager.release()
            LocalAdminServerManager.stop()
        }
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            FileLogStore.w(TAG, "onTrimMemory CRITICAL: $level")
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        FileLogStore.w(TAG, "onLowMemory")
    }

    private fun loadChannels() {
        scope.launch {
            val result = channelLoader.loadInitial()
            if (result == null) {
                AppLogStore.e(TAG, "No channels available")
                FileLogStore.e(TAG, "No channels available")
                return@launch
            }

            channelGroups = result.channelGroups
            currentChannelIndex = result.selection.channelIndex
            currentSourceIndex = result.selection.sourceIndex
            activePlaylistSource = result.activePlaylistSource

            val msg = "Loaded ${channelGroups.size} channel groups"
            AppLogStore.i(TAG, msg)
            FileLogStore.i(TAG, msg)
            readyStallWatch.setPlaybackExpected(true)
            channelSwitcher.playCurrentSource(resetAttempts = true)
        }
    }

    private fun reloadChannelsKeepingCurrent() {
        if (reloadChannelsJob?.isActive == true) return

        reloadChannelsJob = scope.launch {
            val result = channelLoader.reloadKeepingCurrent(
                currentGroups = channelGroups,
                currentChannelIndex = currentChannelIndex,
                currentSourceIndex = currentSourceIndex
            )

            if (result == null) {
                AppLogStore.e(TAG, "Reload failed: no channels available")
                return@launch
            }

            channelGroups = result.channelGroups
            currentChannelIndex = result.selection.channelIndex
            currentSourceIndex = result.selection.sourceIndex
            activePlaylistSource = result.activePlaylistSource
            result.fallbackChannelName?.let { fallbackName ->
                AppLogStore.w(TAG, "Previous channel not found after reload, switched to $fallbackName")
            }
            channelSwitcher.playCurrentSource(resetAttempts = true)
        }
    }

    private fun requestSwitchByDelta(delta: Int) {
        channelSwitcher.requestSwitchByDelta(delta)
    }

    private fun startReadyStallWatch() {
        readyStallWatch.setReadyStallIgnoreUntilMs(readyStallIgnoreUntilMs)
        readyStallWatch.startReadyStallWatch(lastReadyStallRecoveryAtMs)
    }

    private fun cancelReadyStallWatch() {
        readyStallWatch.cancelReadyStallWatch()
    }

    private fun attachPlayerSurface() {
        // post ensures the SurfaceView surface is fully created before we bind
        // Using setVideoSurface(holder.surface) directly instead of setVideoSurfaceView()
        // to bypass the Amlogic phantom-surface bug where holder.getSurface() returns stale surface
        binding.playerSurface.post {
            PlayerManager.getPlayer(this@MainActivity)
            binding.playerSurface.requestFocus()
            val surface = binding.playerSurface.holder.surface
            if (surface?.isValid == true) {
                PlayerManager.setSurface(surface)
                // surface 就绪之后再决定是否恢复播放，否则会 bind 到失效的 surface 上
                resumePlaybackIfPaused()
            }
            // surface 还没就绪时不在这里恢复：等 surfaceCreated 回调再接上，避免无画面地"假装在播"
        }
    }

    /**
     * 回到前台时恢复播放。
     *
     * 之前的实现只在 onStop 里 pause()，onStart 只重绑 surface，于是一次短暂的后台切换
     * 就会让画面永久停在黑屏（解码器还在空转刷异常）。
     *
     * 这里不仅重放当前源，还要先把播放器释放掉重建。实测 HEVC 4K 频道在 surface 重新绑定后
     * 只 reset+prepare 会得到"READY 但不出帧、解码器每秒抛 dequeueOutputBuffer 异常"的半死状态，
     * 而 isPlaying 仍为 true，看门狗也看不出来；换一个全新的 MediaCodec 实例才干净。
     * 代价是起播多花 1–2 秒。
     */
    private fun resumePlaybackIfPaused() {
        if (!pausedByLifecycle) return
        pausedByLifecycle = false

        if (channelGroups.isEmpty() || currentChannelIndex !in channelGroups.indices) {
            FileLogStore.i(TAG, "resume skipped: no channel loaded yet")
            return
        }

        val name = channelGroups[currentChannelIndex].name
        FileLogStore.i(TAG, "resume playback after background: $name")
        AppLogStore.i(TAG, "resume playback after background: $name")
        PlayerManager.release()
        readyStallWatch.setPlaybackExpected(true)
        channelSwitcher.switchChannelImmediately(currentChannelIndex)
    }

    private fun toggleBackendInfo() {
        if (binding.backendInfoText.visibility == View.VISIBLE) {
            hideBackendInfo()
            return
        }

        val probe = RemotePlaylistRepository.getLastProbeInfo()
        val text = buildString {
            append("Detected IP: ")
            append(probe.localIp ?: "unknown")
            append('\n')
            append("Admin URL: ")
            append(LocalAdminServerManager.getAdminUrl())
            append('\n')
            append("Active source: ")
            append(channelSwitcher.describeActiveSource())
        }

        binding.backendInfoText.text = text
        AppLogStore.i(TAG, text.replace('\n', ' '))
        binding.backendInfoText.bringToFront()
        binding.backendInfoText.visibility = View.VISIBLE

        backendInfoHideJob?.cancel()
        backendInfoHideJob = scope.launch {
            delay(BACKEND_INFO_AUTO_HIDE_MS)
            hideBackendInfo()
        }
    }

    private fun hideBackendInfo() {
        backendInfoHideJob?.cancel()
        binding.backendInfoText.visibility = View.GONE
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val BACKEND_INFO_AUTO_HIDE_MS = 4000L
        private const val READY_STALL_WARMUP_MS = 60000L
        // YSP 私有接口解析超时：留出 ChannelSwitcher 15s 加载超时内的余量
        private const val YSP_RESOLVE_TIMEOUT_MS = 12000L
    }
}
