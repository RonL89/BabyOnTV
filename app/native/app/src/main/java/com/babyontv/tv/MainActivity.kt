package com.babyontv.tv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.PopupWindow
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.widget.Button

open class MainActivity : Activity() {
    protected lateinit var web: WebView
    private var webReleased = false
    private var page = "quiz"
    private val remote = RemoteKeys { startActivity(Intent(this, ParentActivity::class.java)) }
    private var brandPressTime = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AdminAuth.configured(this)) {
            startActivity(Intent(this, ParentActivity::class.java)); finish(); return
        }
        if (!Prefs.onboarded(this)) {
            startActivity(Intent(this, OnboardingActivity::class.java)); finish(); return
        }
        DeviceRuntime.ensure(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersive()
        if (DeviceBridge.isTv(this)) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        val reason = intent.getStringExtra("reason")
        page = if (this is GateActivity && reason != null && reason != "timeup") "lock?reason=$reason" else "quiz"
        createWeb()
        GateService.ensureRunning(this, "app")
    }

    /** 每次回到学习页都检查一次 */
    private fun checkCrashReport() {
        if (!CrashDetector.hasPending(this)) return
        CrashDetector.clear(this)
    }

    private fun createWeb() {
        // 先配置 WebView settings，再注入 JS 接口，最后 loadUrl —— 彻底消除桥接竞态
        web = WebView(this).apply {
            WebShell.configureSettings(this, this@MainActivity)
            addJavascriptInterface(DeviceBridge(this@MainActivity, false, this), "BOTVNative")
            // TV 端监听品牌区长按（屏幕顶部 12% 以内），重建 WebView 后仍生效
            if (DeviceBridge.isTv(this@MainActivity)) {
                setOnTouchListener { _, event ->
                    when (event.action) {
                        android.view.MotionEvent.ACTION_DOWN ->
                            brandPressTime = if (event.y < resources.displayMetrics.heightPixels * 0.12f)
                                System.currentTimeMillis() else 0L
                        android.view.MotionEvent.ACTION_UP -> {
                            if (brandPressTime > 0 && System.currentTimeMillis() - brandPressTime >= 1500L) {
                                startActivity(Intent(this@MainActivity, ParentActivity::class.java))
                            }
                            brandPressTime = 0
                        }
                        android.view.MotionEvent.ACTION_CANCEL -> brandPressTime = 0
                    }
                    false
                }
            }
        }
        setContentView(web)
        // 清理缓存 + 版本号 cache-busting，覆盖安装后强制刷新
        web.clearCache(true)
        val sep = if ('?' in page) "&" else "?"
        web.loadUrl(Prefs.localBase(this) + "#/$page${sep}v=" + BuildConfig.VERSION_CODE)
        web.requestFocus()
        webReleased = false
    }

    @Suppress("DEPRECATION")
    private fun applyImmersive() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    /** 供 GateService 调用：安全获取可用的 WebView 引用 */
    internal fun getWebView(): WebView? = if (::web.isInitialized && !webReleased) web else null

    override fun onStop() {
        super.onStop()
        MediaPause.release(this)
        AudioPlayer.stop()
        if (DeviceBridge.isTv(this) && ::web.isInitialized && !webReleased) {
            (web.parent as? android.view.ViewGroup)?.removeView(web)
            web.destroy()
            webReleased = true
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val reason = intent?.getStringExtra("reason")
        val next = if (this is GateActivity && reason != null && reason != "timeup") "lock?reason=$reason" else "quiz"
        val samePage = next == page
        page = next
        // WebView 已被 onStop 销毁时不在这里加载：onResume 会 createWeb() 统一加载，
        // 两处都加载就是「回到答题页整页闪两下」的来源。
        if (::web.isInitialized && !webReleased && !samePage) {
            web.loadUrl(Prefs.localBase(this) + "#/$page")
            web.evaluateJavascript("window.BOTV_RESUME&&BOTV_RESUME()", null)
        }
    }

    override fun onResume() {
        super.onResume()
        // 只要回到答题页就立即清除家长免密态，下次进入家长中心必须重新输密码
        AdminAuth.clearVerified()
        if (Prefs.onboarded(this)) GateService.ensureRunning(this, "app")
        if (this is GateActivity && !DeviceRuntime.learning.status().optBoolean("free")) MediaPause.pause(this)
        if (webReleased) createWeb()
        checkCrashReport()
        if (::web.isInitialized && !webReleased) web.evaluateJavascript("window.BOTV_RESUME&&BOTV_RESUME()", null)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (MediaPause.handleVolumeKey(this, event)) return true
        // 手机 / 平板的回车键交给网页输入框
        if (!DeviceBridge.isTv(this) && event.keyCode == KeyEvent.KEYCODE_ENTER) return super.dispatchKeyEvent(event)
        // TV 端 MENU 键直达原生家长中心（需输密码）
        if (DeviceBridge.isTv(this) && event.keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_DOWN) {
            startActivity(Intent(this, ParentActivity::class.java))
            return true
        }
        val view = if (::web.isInitialized && !webReleased) web else null
        return remote.handle(view, event) || super.dispatchKeyEvent(event)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // 兜底拦截平板侧滑返回手势，交由前端根据剩余时长决定是否允许退出
        if (::web.isInitialized && !webReleased) {
            web.evaluateJavascript("window.TV&&TV.back()", null)
        }
    }

    override fun onDestroy() {
        if (::web.isInitialized && !webReleased) web.destroy()
        super.onDestroy()
    }
}