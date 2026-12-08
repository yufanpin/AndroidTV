package com.tivimatelite.monitor

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

data class PlayerSnapshot(
    val isReady: Boolean,
    val playWhenReady: Boolean,
    val currentPositionMs: Long,
    val isPlaying: Boolean = false,
    val bufferedPositionMs: Long = 0L
)

class ReadyStallWatch(
    private val scope: CoroutineScope,
    private val getPlayerSnapshot: () -> PlayerSnapshot,
    private val getNowMs: () -> Long,
    private val getTotalRxBytes: () -> Long,
    private val getPlaylistFingerprint: () -> String,
    private val onPlaylistChanged: () -> Unit,
    private val getAudioGain: () -> Float,
    private val onAudioGainChanged: (Float) -> Unit,
    private val onReadyStallDetected: (String) -> Unit,
    private val onSpeedText: (String) -> Unit,
    private val onHeartbeat: (String) -> Unit,
    private val logWarning: (String) -> Unit,
    /** 期望播放但完全没有画面的兜底恢复（见 [setPlaybackExpected]） */
    private val onPlaybackStalled: (String) -> Unit = {},
    /** 读取当前解码模式（Web 后台落盘值） */
    private val getDecoderMode: () -> String = { "auto" },
    /** 解码模式变化后的回调：应用新模式并重播当前频道 */
    private val onDecoderModeChanged: (String) -> Unit = {}
) {
    private var readyStallWatchJob: Job? = null
    private var playlistWatchJob: Job? = null
    private var audioGainWatchJob: Job? = null
    private var decoderModeWatchJob: Job? = null
    private var netSpeedJob: Job? = null
    private var heartbeatJob: Job? = null
    private var readyStallIgnoreUntilMs = 0L

    /**
     * 用户是否期望"现在应该在播"。
     *
     * 播放器被 onStop 暂停后 `playWhenReady` 变为 false，此时"没画面"既可能是正常暂停，
     * 也可能是解码器卡死。只有调用方声明"期望播放"时，才把"无画面且无流量"判为故障，
     * 避免把正常暂停误判成卡死反复重播。
     */
    @Volatile
    private var playbackExpected = false

    private var noPlaybackDurationMs = 0L
    private var lastRxBytesForStall = -1L
    private var consecutiveStallRecoveries = 0

    /**
     * 上次自动恢复的时刻；`null` 表示还没恢复过。
     *
     * 不能用 0 当哨兵：测试里时钟从 0 开始，`nowMs - 0` 会被误判成"刚恢复过"而永远不触发。
     * 生产环境的时钟是 epoch 毫秒，这个坑不会暴露出来，但语义本身就是错的。
     */
    private var lastStallRecoveryAtMs: Long? = null

    fun setPlaybackExpected(expected: Boolean) {
        playbackExpected = expected
    }


    fun setReadyStallIgnoreUntilMs(value: Long) {
        readyStallIgnoreUntilMs = value
    }

    fun startPlaylistWatcher(initialFingerprint: String) {
        playlistWatchJob?.cancel()
        var lastPlaylistFingerprint = initialFingerprint
        playlistWatchJob = scope.launch {
            while (true) {
                delay(PLAYLIST_WATCH_INTERVAL_MS)
                val currentFingerprint = getPlaylistFingerprint()
                if (currentFingerprint == lastPlaylistFingerprint) continue
                lastPlaylistFingerprint = currentFingerprint
                onPlaylistChanged()
            }
        }
    }

    /**
     * 轮询 Web 后台落盘的音频增益；值一变就回调，由调用方应用并重播当前频道
     * （FSPlayer 的 `af` 选项只在 prepare 时读取，不重播不生效）。
     */
    fun startAudioGainWatcher(initialGain: Float) {
        audioGainWatchJob?.cancel()
        decoderModeWatchJob?.cancel()
        var lastGain = initialGain
        audioGainWatchJob = scope.launch {
            while (true) {
                delay(PLAYLIST_WATCH_INTERVAL_MS)
                val currentGain = getAudioGain()
                if (currentGain == lastGain) continue
                lastGain = currentGain
                onAudioGainChanged(currentGain)
            }
        }
    }

    /**
     * 轮询 Web 后台的解码模式开关；值一变就回调，由调用方应用并重播当前频道
     * （FSPlayer 的 mediacodec 选项只在 prepare 时读取）。
     */
    fun startDecoderModeWatcher(initialMode: String) {
        decoderModeWatchJob?.cancel()
        var lastMode = initialMode
        decoderModeWatchJob = scope.launch {
            while (true) {
                delay(PLAYLIST_WATCH_INTERVAL_MS)
                val currentMode = getDecoderMode()
                if (currentMode == lastMode) continue
                lastMode = currentMode
                onDecoderModeChanged(currentMode)
            }
        }
    }

    fun startNetworkSpeedMonitor() {
        netSpeedJob?.cancel()
        netSpeedJob = scope.launch {
            var lastBytes = getTotalRxBytes()
            var lastTimeMs = getNowMs()

            while (true) {
                delay(NET_SPEED_UPDATE_MS)
                val nowBytes = getTotalRxBytes()
                val nowTimeMs = getNowMs()
                val byteDiff = (nowBytes - lastBytes).coerceAtLeast(0L)
                val timeDiffMs = (nowTimeMs - lastTimeMs).coerceAtLeast(1L)
                val bytesPerSecond = byteDiff * 1000.0 / timeDiffMs
                onSpeedText(formatSpeed(bytesPerSecond))
                lastBytes = nowBytes
                lastTimeMs = nowTimeMs
            }
        }
    }

    fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (true) {
                delay(HEARTBEAT_INTERVAL_MS)
                onHeartbeat("HEARTBEAT")
            }
        }
    }

    fun startReadyStallWatch(lastRecoveryAtMs: Long) {
        cancelReadyStallWatch()
        noPlaybackDurationMs = 0L
        lastRxBytesForStall = getTotalRxBytes()
        readyStallWatchJob = scope.launch {
            val initialSnapshot = getPlayerSnapshot()
            var lastPositionMs = initialSnapshot.currentPositionMs
            var lastBufferedPositionMs = initialSnapshot.bufferedPositionMs
            var stagnantDurationMs = 0L
            var lastReadyStallRecoveryAtMs = lastRecoveryAtMs

            while (true) {
                delay(READY_STALL_CHECK_INTERVAL_MS)
                val snapshot = getPlayerSnapshot()
                val nowMs = getNowMs()

                if (nowMs < readyStallIgnoreUntilMs) {
                    lastPositionMs = snapshot.currentPositionMs
                    lastBufferedPositionMs = snapshot.bufferedPositionMs
                    stagnantDurationMs = 0L
                    noPlaybackDurationMs = 0L
                    lastRxBytesForStall = getTotalRxBytes()
                    continue
                }

                // 兜底：期望播放却完全没画面也没流量（解码器卡死、连接假活）
                if (detectPlaybackStall(snapshot, nowMs)) return@launch

                if (!snapshot.isReady || !snapshot.playWhenReady) {
                    lastPositionMs = snapshot.currentPositionMs
                    lastBufferedPositionMs = snapshot.bufferedPositionMs
                    stagnantDurationMs = 0L
                    continue
                }

                if (snapshot.isPlaying) {
                    lastPositionMs = snapshot.currentPositionMs
                    lastBufferedPositionMs = snapshot.bufferedPositionMs
                    stagnantDurationMs = 0L
                    continue
                }

                val isAdvancing = snapshot.currentPositionMs > lastPositionMs + READY_STALL_ADVANCE_TOLERANCE_MS
                val isBufferGrowing = snapshot.bufferedPositionMs > lastBufferedPositionMs + READY_STALL_ADVANCE_TOLERANCE_MS
                if (isAdvancing || isBufferGrowing) {
                    lastPositionMs = snapshot.currentPositionMs
                    lastBufferedPositionMs = snapshot.bufferedPositionMs
                    stagnantDurationMs = 0L
                    continue
                }

                stagnantDurationMs += READY_STALL_CHECK_INTERVAL_MS
                if (stagnantDurationMs < READY_STALL_TIMEOUT_MS) continue

                if (nowMs - lastReadyStallRecoveryAtMs < READY_STALL_RECOVERY_COOLDOWN_MS) {
                    stagnantDurationMs = 0L
                    continue
                }

                logWarning(
                    "Detected ready stall: state=READY, " +
                        "isPlaying=${snapshot.isPlaying}, " +
                        "playWhenReady=${snapshot.playWhenReady}, " +
                        "position=${snapshot.currentPositionMs}, " +
                        "buffered=${snapshot.bufferedPositionMs}, " +
                        "lastHealthyAgo=$stagnantDurationMs"
                )
                lastReadyStallRecoveryAtMs = nowMs
                onReadyStallDetected("ready_stall")
                return@launch
            }
        }
    }

    fun cancelReadyStallWatch() {
        readyStallWatchJob?.cancel()
        readyStallWatchJob = null
    }

    /**
     * 无画面看门狗。
     *
     * 判据是三个条件同时成立：用户期望在播、播放器确实没有 isPlaying、这段时间几乎没有流量进账。
     * 只看"位置不前进"不够——暂停和卡死在位置上无法区分，流量才是分水岭。
     *
     * @return true 表示已触发恢复回调，调用方应结束当前监听循环（重播会重新启动它）。
     */
    private fun detectPlaybackStall(snapshot: PlayerSnapshot, nowMs: Long): Boolean {
        if (snapshot.isPlaying) {
            noPlaybackDurationMs = 0L
            consecutiveStallRecoveries = 0
            lastRxBytesForStall = getTotalRxBytes()
            return false
        }

        if (!playbackExpected) {
            noPlaybackDurationMs = 0L
            lastRxBytesForStall = getTotalRxBytes()
            return false
        }

        val rxBytes = getTotalRxBytes()
        val rxDelta = (rxBytes - lastRxBytesForStall).coerceAtLeast(0L)
        lastRxBytesForStall = rxBytes

        // 还有数据在进来，说明只是加载/缓冲慢，交给既有的 15s 加载超时处理
        if (rxDelta >= NO_DATA_BYTES_THRESHOLD) {
            noPlaybackDurationMs = 0L
            return false
        }

        noPlaybackDurationMs += READY_STALL_CHECK_INTERVAL_MS
        if (noPlaybackDurationMs < NO_PLAYBACK_TIMEOUT_MS) return false

        // 刚恢复过就别连着再来一次，等重播后的画面起来
        val lastRecoveredAt = lastStallRecoveryAtMs
        if (lastRecoveredAt != null && nowMs - lastRecoveredAt < NO_PLAYBACK_RECOVERY_COOLDOWN_MS) {
            return false
        }

        if (consecutiveStallRecoveries >= MAX_NO_PLAYBACK_RECOVERIES) {
            // 连续重试仍无画面，停止自动恢复，避免无限重播；用户换台后计数会重置
            noPlaybackDurationMs = 0L
            return false
        }

        consecutiveStallRecoveries++
        lastStallRecoveryAtMs = nowMs
        noPlaybackDurationMs = 0L
        logWarning(
            "Detected no-playback stall: isReady=${snapshot.isReady}, " +
                "playWhenReady=${snapshot.playWhenReady}, " +
                "isPlaying=${snapshot.isPlaying}, " +
                "position=${snapshot.currentPositionMs}, " +
                "rxDelta=$rxDelta, " +
                "attempt=$consecutiveStallRecoveries/$MAX_NO_PLAYBACK_RECOVERIES"
        )
        onPlaybackStalled("no_playback")
        return true
    }

    fun cancel() {
        playlistWatchJob?.cancel()
        audioGainWatchJob?.cancel()
        decoderModeWatchJob?.cancel()
        netSpeedJob?.cancel()
        heartbeatJob?.cancel()
        cancelReadyStallWatch()
    }

    companion object {
        private const val PLAYLIST_WATCH_INTERVAL_MS = 1200L
        private const val HEARTBEAT_INTERVAL_MS = 10000L
        private const val NET_SPEED_UPDATE_MS = 1000L
        private const val READY_STALL_CHECK_INTERVAL_MS = 5000L
        private const val READY_STALL_TIMEOUT_MS = 300000L
        private const val READY_STALL_ADVANCE_TOLERANCE_MS = 1000L
        private const val READY_STALL_RECOVERY_COOLDOWN_MS = 300000L

        /** 期望播放却无画面，持续该时长即判定卡死 */
        private const val NO_PLAYBACK_TIMEOUT_MS = 15000L

        /** 两次自动恢复之间的最小间隔（给重播留出起播时间） */
        private const val NO_PLAYBACK_RECOVERY_COOLDOWN_MS = 20000L

        /** 一个检查周期内流量低于该值即视为"没有数据进来"；直播流同期通常有数百 KB */
        private const val NO_DATA_BYTES_THRESHOLD = 2048L

        /** 连续自动恢复上限，避免源彻底失效时无限重播 */
        private const val MAX_NO_PLAYBACK_RECOVERIES = 3

        fun formatSpeed(bytesPerSecond: Double): String {
            return when {
                bytesPerSecond >= 1024.0 * 1024.0 -> String.format(Locale.US, "%.2f MB/s", bytesPerSecond / (1024.0 * 1024.0))
                bytesPerSecond >= 1024.0 -> String.format(Locale.US, "%.0f KB/s", bytesPerSecond / 1024.0)
                else -> String.format(Locale.US, "%.0f B/s", bytesPerSecond)
            }
        }
    }
}
