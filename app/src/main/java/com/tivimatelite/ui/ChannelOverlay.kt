package com.tivimatelite.ui

import android.graphics.Color
import android.view.View
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 换台浮层要显示的内容。
 *
 * @param badge 左侧大字，通常是补零后的频道序号；数字输入尚未提交时是用户按下的原始数字串。
 * @param name 频道名，例如 `CCTV-01`；为空时该行隐藏。
 * @param meta 辅助信息，例如 `共 187 个频道 · 线路 1/3`；为空时该行隐藏。
 * @param isPreview 数字输入预览态（尚未真正切台），用琥珀色强调条与正式切换区分。
 */
data class ChannelOverlayInfo(
    val badge: String,
    val name: String? = null,
    val meta: String? = null,
    val isPreview: Boolean = false
)

/**
 * 换台浮层控制器：负责填内容、淡入、自动淡出。
 *
 * 动画只用 alpha + 轻微位移，不改变布局尺寸，避免在低端盒子（S905L3 一类）
 * 上因为重新测量布局造成掉帧。所有调用都发生在主线程（MainScope）。
 */
class ChannelOverlay(
    private val scope: CoroutineScope,
    private val root: View,
    private val numberText: TextView,
    private val nameText: TextView,
    private val metaText: TextView,
    private val accent: View
) {
    private var hideJob: Job? = null
    private var visible = false

    private val enterOffsetPx: Float = 14f * root.resources.displayMetrics.density

    /**
     * 显示浮层。
     *
     * @param autoHideMs 大于 0 时由浮层自己负责到点隐藏；传 0 表示由调用方控制隐藏时机
     *   （数字输入场景需要与“输入缓冲提交”共用一套计时）。
     */
    fun show(info: ChannelOverlayInfo, autoHideMs: Long = DEFAULT_AUTO_HIDE_MS) {
        numberText.text = info.badge

        nameText.text = info.name.orEmpty()
        nameText.visibility = if (info.name.isNullOrBlank()) View.GONE else View.VISIBLE

        metaText.text = info.meta.orEmpty()
        metaText.visibility = if (info.meta.isNullOrBlank()) View.GONE else View.VISIBLE

        accent.setBackgroundColor(if (info.isPreview) ACCENT_PREVIEW else ACCENT_NORMAL)

        hideJob?.cancel()
        root.animate().cancel()
        if (root.visibility != View.VISIBLE) {
            root.visibility = View.VISIBLE
            root.alpha = 0f
            root.translationY = enterOffsetPx
        }
        root.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(FADE_IN_MS)
            .start()
        visible = true

        if (autoHideMs > 0) {
            hideJob = scope.launch {
                delay(autoHideMs)
                hide()
            }
        }
    }

    /** 立即淡出；重复调用安全。 */
    fun hide() {
        hideJob?.cancel()
        hideJob = null
        if (!visible) return
        visible = false
        root.animate().cancel()
        root.animate()
            .alpha(0f)
            .translationY(enterOffsetPx)
            .setDuration(FADE_OUT_MS)
            .withEndAction {
                // 动画期间可能又被 show() 唤醒，这里再确认一次状态
                if (!visible) root.visibility = View.GONE
            }
            .start()
    }

    companion object {
        /** 换台信息停留时长：够看清序号与台名，又不至于压在画面上太久 */
        const val DEFAULT_AUTO_HIDE_MS = 2400L
        private const val FADE_IN_MS = 140L
        private const val FADE_OUT_MS = 220L
        private val ACCENT_NORMAL = Color.parseColor("#FF4C8DFF")
        private val ACCENT_PREVIEW = Color.parseColor("#FFF0A63C")
    }
}
