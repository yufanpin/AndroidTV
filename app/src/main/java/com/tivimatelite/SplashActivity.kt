package com.tivimatelite

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.tivimatelite.databinding.ActivitySplashBinding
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
     * on-demand 分支：不做全量预热。
     * 旧分支在这里一次性解析 84 台（4.3s + 84 次上游请求），正是要消除的风控源头。
     * 现在清单零解析、点台才解析，预热只会把方案打回原形。
     */
    private fun warmUpMiguKernel() {
        // 故意空实现，保留方法名避免动调用点；真需要的预热由点台后的按需缓存承担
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
