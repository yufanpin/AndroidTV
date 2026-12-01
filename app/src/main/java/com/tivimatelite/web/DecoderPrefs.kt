package com.tivimatelite.web

import android.content.Context
import android.content.SharedPreferences
import com.tivimatelite.player.PlayerManager

/**
 * 解码模式持久化：Web 后台可切换"硬解优先 / 仅软解"。
 *
 * 只落盘，由 [PlayerManager] 在下一次 prepare 时读取；切换后重播当前频道即可生效。
 * 取值范围收在 [PlayerManager.DecoderMode] 里，本类只做字符串映射与读写。
 */
object DecoderPrefs {
    private const val PREFS_NAME = "decoder_prefs"
    private const val KEY_MODE = "mode"

    fun load(context: Context): PlayerManager.DecoderMode {
        val raw = getPrefs(context).getString(KEY_MODE, null)
        return PlayerManager.DecoderMode.fromKey(raw)
    }

    fun save(context: Context, mode: PlayerManager.DecoderMode) {
        getPrefs(context).edit().putString(KEY_MODE, mode.key).apply()
        AppLogStore.i("DecoderPrefs", "Decoder mode set to ${mode.key}")
    }

    private fun getPrefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
