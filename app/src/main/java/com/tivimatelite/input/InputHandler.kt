package com.tivimatelite.input

import android.view.KeyEvent
import com.tivimatelite.ui.ChannelOverlayInfo
import com.tivimatelite.web.AppLogStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 遥控器数字键输入：缓冲数字 → 预览目标频道 → 超时后提交切台。
 *
 * 与换台浮层的分工：本类只负责「输入中」的预览内容（序号位置显示原始数字，
 * 琥珀色强调条），真正的切台由 ChannelSwitcher 完成并显示正式信息。
 */
class InputHandler(
    private val scope: CoroutineScope,
    private val channelCountProvider: () -> Int,
    private val onChannelRequest: (Int) -> Unit,
    private val showOverlay: (ChannelOverlayInfo) -> Unit,
    private val hideOverlay: () -> Unit,
    /** 按序号取台名，用于输入预览时立刻显示"将要切到哪个台" */
    private val channelNameProvider: (Int) -> String? = { null },
    private val onOutOfRange: (Int) -> Unit = { number ->
        AppLogStore.w(TAG, "Numeric channel out of range: $number")
    }
) {
    private val numericInputBuffer = StringBuilder(4)
    private var overlayHideJob: Job? = null
    private var numericCommitJob: Job? = null

    fun handleKeyCode(keyCode: Int): Boolean = handleNumericKey(keyCode)

    fun handleNumericKey(keyCode: Int): Boolean {
        val digit = keyCodeToDigit(keyCode) ?: return false
        if (numericInputBuffer.length >= MAX_NUMERIC_INPUT_DIGITS) numericInputBuffer.clear()
        numericInputBuffer.append(digit)
        showInputPreview()

        numericCommitJob?.cancel()
        numericCommitJob = scope.launch {
            delay(NUMERIC_INPUT_COMMIT_MS)
            commitNumericInput()
        }
        return true
    }

    /** 渲染预览内容并启动隐藏计时（计时由本类持有，便于随输入续命）。 */
    fun showOverlayWithTimeout(info: ChannelOverlayInfo, timeoutMs: Long = OVERLAY_HIDE_MS) {
        showOverlay(info)
        overlayHideJob?.cancel()
        overlayHideJob = scope.launch {
            delay(timeoutMs)
            hideOverlay()
        }
    }

    fun cancel() {
        overlayHideJob?.cancel()
        numericCommitJob?.cancel()
    }

    private suspend fun commitNumericInput() {
        val digits = numericInputBuffer.toString()
        numericInputBuffer.clear()

        val number = digits.toIntOrNull()
        val channelCount = channelCountProvider()
        if (number == null || number <= 0 || channelCount == 0) return

        val targetIndex = number - 1
        if (targetIndex !in 0 until channelCount) {
            onOutOfRange(number)
            return
        }
        onChannelRequest(targetIndex)
    }

    /**
     * 输入预览：序号位显示用户按下的原始数字，右侧同步给出目标台名。
     * 无效输入也即时反馈，避免用户按完等不到任何提示。
     */
    private fun showInputPreview() {
        val digits = numericInputBuffer.toString()
        val total = channelCountProvider()
        val number = digits.toIntOrNull()

        val info = when {
            number == null || number <= 0 -> ChannelOverlayInfo(
                badge = digits,
                name = "输入频道号",
                meta = "继续按数字键，松手后自动切换",
                isPreview = true
            )

            total <= 0 -> ChannelOverlayInfo(
                badge = digits,
                name = null,
                meta = "频道列表加载中",
                isPreview = true
            )

            number > total -> ChannelOverlayInfo(
                badge = digits,
                name = "无此频道",
                meta = "当前共 $total 个频道",
                isPreview = true
            )

            else -> ChannelOverlayInfo(
                badge = digits,
                name = channelNameProvider(number - 1),
                meta = "即将切换到第 $number 个频道",
                isPreview = true
            )
        }

        showOverlayWithTimeout(info)
    }

    private fun keyCodeToDigit(keyCode: Int): Int? {
        return when (keyCode) {
            KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> 0
            KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> 1
            KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> 2
            KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> 3
            KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> 4
            KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> 5
            KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6 -> 6
            KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> 7
            KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> 8
            KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> 9
            else -> null
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val MAX_NUMERIC_INPUT_DIGITS = 4
        private const val OVERLAY_HIDE_MS = 1500L
        private const val NUMERIC_INPUT_COMMIT_MS = 900L
    }
}
