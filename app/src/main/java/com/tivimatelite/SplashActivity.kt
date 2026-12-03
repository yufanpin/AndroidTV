package com.tivimatelite

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.tivimatelite.databinding.ActivitySplashBinding
import com.tivimatelite.migu.MiguBridge
import com.tivimatelite.web.AppLogStore
import com.tivimatelite.web.PlaylistStore
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SplashActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySplashBinding
    private val scope = MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySplashBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // 首次启动播种内置订阅源（只写偏好、不联网，约 0ms）；之后一切以后台配置为准
        PlaylistStore.seedDefaultSourceIfNeeded(this)
        warmUpMiguKernel()
        playSplashAnimation()
        openMainWithDelay()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun playSplashAnimation() {
        binding.splashContent.visibility = View.VISIBLE
        binding.splashContent.post {
            binding.splashContent.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(420)
                .start()
        }
    }

    /**
     * 预热内嵌解析内核：全量解析是秒级阻塞，趁闪屏这 900ms 先跑一遍，
     * 主界面加载频道时大概率已命中缓存，避免首次进台要等好几秒。
     * 失败无所谓——真正拉取时还会重试，这里只是"能快则快"。
     */
    private fun warmUpMiguKernel() {
        Thread({
            runCatching { MiguBridge.buildPlaylist() }
                .onFailure { AppLogStore.w("SplashActivity", "migu 预热失败", it) }
        }, "migu-prewarm").start()
    }

    private fun openMainWithDelay() {
        scope.launch {
            delay(900)
            startActivity(Intent(this@SplashActivity, MainActivity::class.java))
            finish()
            overridePendingTransition(0, 0)
        }
    }
}
