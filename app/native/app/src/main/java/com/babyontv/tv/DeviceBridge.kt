package com.babyontv.tv

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.tts.TextToSpeech
import android.webkit.JavascriptInterface
import org.json.JSONObject
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.TimeUnit

open class DeviceBridge(protected val activity: Activity, private val connectionAllowed: Boolean = false, private val web: android.webkit.WebView? = null) {
    
    /** 仅允许配对页调用 lanInfo，防止学习页/锁屏页未授权获取局域网信息（必须在 UI 线程读 WebView.url） */
    private fun isPairPage(): Boolean {
        val view = web ?: return false
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return view.url?.contains("#/pair") == true
        }
        var result = false
        val latch = java.util.concurrent.CountDownLatch(1)
        activity.runOnUiThread {
            try { result = view.url?.contains("#/pair") == true } catch (_: Exception) { }
            latch.countDown()
        }
        try { latch.await(500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { }
        return result
    }

    @JavascriptInterface
    fun apiToken(): String = AdminAuth.deviceToken

    /** 连接页（家长已验证）里的按钮：权限设置 / 修改密码 */
    @JavascriptInterface
    fun openPermissions() {
        if (!connectionAllowed) return
        activity.runOnUiThread { activity.startActivity(Intent(activity, SettingsActivity::class.java)) }
    }

    /**
     * 面板里的权限项点击：跳到对应的系统设置页。
     * 只有电视本机 WebView 打开面板时才有这座桥；手机浏览器打开面板时不存在，
     * 由前端退化成提示「请在电视上打开权限与设置」。
     */
    @JavascriptInterface
    fun openSettings(key: String) {
        if (!connectionAllowed) return
        activity.runOnUiThread { PermissionIntents.openByKey(activity, key) }
    }

    /**
     * 电视 WebView 里保存导出文件：fetch→blob→<a download> 在老电视内核里会被拦掉，
     * 直接原生下载并写入「下载」目录，返回绝对路径给前端提示。
     */
    @JavascriptInterface
    fun downloadFile(url: String): String {
        if (!connectionAllowed) return ""
        if (!url.startsWith(Prefs.localBase(activity))) return ""
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 60000
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            val dir = activity.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS) ?: activity.filesDir
            val name = url.substringAfterLast("/").substringBefore("?").ifEmpty { "babyontv-export.zip" }
            val file = java.io.File(dir, name)
            file.writeBytes(bytes)
            Diag.info("UI", "downloadFile ok size=" + bytes.size + " path=" + file.absolutePath)
            file.absolutePath
        } catch (ex: Exception) {
            Diag.error("UI", "downloadFile failed", ex)
            ""
        }
    }

    /** 网页在 HTTP 局域网环境下拿不到 Clipboard API，交给原生写剪贴板最稳（切主线程兼容 API 21–25） */
    @JavascriptInterface
    fun copyText(value: String): Boolean {
        if (!connectionAllowed) return false
        var ok = false
        val latch = java.util.concurrent.CountDownLatch(1)
        activity.runOnUiThread {
            try {
                val manager = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                if (manager != null) {
                    manager.setPrimaryClip(android.content.ClipData.newPlainText("BabyOnTV", value))
                    ok = true
                }
            } catch (e: Exception) {
                Diag.warn("UI", "copyText failed: ${e.message}")
            } finally {
                latch.countDown()
            }
        }
        try { latch.await(1, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
        return ok
    }

    @JavascriptInterface
    fun changePassword() {
        if (!connectionAllowed) return
        activity.runOnUiThread { (activity as? ParentActivity)?.changePassword() }
    }

    @JavascriptInterface
    fun deviceInfo(): String = JSONObject().put("platform", if (isTv(activity)) "android-tv" else "android")
        .put("model", Build.MODEL).put("version", BuildConfig.VERSION_NAME).put("night", TvUi.systemNight(activity)).toString()

    @JavascriptInterface
    fun lanInfo(): String {
        // 仅配对页或已授权页面放行；先判 connectionAllowed 短路，避免无谓切主线程读 WebView.url
        return if (connectionAllowed || isPairPage()) DeviceRuntime.connection(activity).toString() else "{}"
    }

    @JavascriptInterface
    fun openParent() {
        activity.runOnUiThread {
            activity.startActivity(Intent(activity, ParentActivity::class.java))
        }
    }

    @JavascriptInterface
    fun exitToLauncher() {
        val status = DeviceRuntime.learning.status()
        if (status.getString("reason").isNotEmpty() || (status.optLong("remainingSeconds") <= 0 && status.optLong("freeQuotaSeconds") <= 0 && !status.optBoolean("free"))) return
        activity.runOnUiThread {
            GateService.hideGates()
            // 答题结束回到「上一个任务」，绝不能主动跳桌面，否则正在播放的视频会被顶掉。
            // GateActivity 是独立任务（singleInstance + 独立 taskAffinity），finish 之后系统会自动
            // 把下面的任务（视频应用等）带回前台；主界面则直接把整个任务压到后台。
            if (activity is GateActivity) activity.finish()
            else activity.moveTaskToBack(true)
        }
    }

    /**
     * 答题解锁后回到解题前的画面。
     *
     * 先收起管控页并把自己的任务退到后台，正常情况下之前那个应用就会回到前台；
     * 如果几百毫秒后前台仍是我们自己或桌面（部分机型会把答题页当成独立任务，
     * finish 之后露出的是桌面），再显式把记下的应用拉起来。
     */
    @JavascriptInterface
    fun resumePrevious() {
        val appCtx = activity.applicationContext
        activity.runOnUiThread {
            GateService.hideGates()
            val target = GateService.rememberedActive()
            if (activity is GateActivity) activity.finish() else activity.moveTaskToBack(true)
            if (target == null || target == appCtx.packageName || Foreground.isLauncher(target)) return@runOnUiThread
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                val now = try { Foreground.current(appCtx) } catch (_: Exception) { null }
                if (now == null || now == appCtx.packageName || Foreground.isLauncher(now)) launchPackage(appCtx, target)
            }, 700)
        }
    }

    @JavascriptInterface
    fun backToQuiz() {
        activity.runOnUiThread {
            activity.startActivity(Intent(activity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
            if (activity is ParentActivity) activity.finish()
        }
    }

    /** 播放 data/audio 里预生成的离线语音（题干 / 选项 / 对错音效） */
    @JavascriptInterface
    fun playAudio(filename: String) {
        activity.runOnUiThread { AudioPlayer.play(activity, filename) }
    }

    @JavascriptInterface
    fun stopAudio() {
        activity.runOnUiThread { AudioPlayer.stop() }
    }

    /** 没有离线音频时的系统 TTS 兜底（全局复用 applicationContext，避免 Activity 泄漏与初始化竞态） */
    @JavascriptInterface
    fun readAloud(text: String) {
        if (text.isBlank()) return
        val appCtx = activity.applicationContext
        activity.runOnUiThread { speakFallback(appCtx, text) }
    }

    @JavascriptInterface
    fun stopReading() {
        activity.runOnUiThread { stopFallbackSpeech() }
    }

    companion object {
        private var sharedTts: TextToSpeech? = null
        private var ttsReady = false
        private var pendingSpeech: String? = null

        fun speakFallback(appCtx: Context, text: String) {
            if (sharedTts == null) {
                pendingSpeech = text
                sharedTts = TextToSpeech(appCtx.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        ttsReady = true
                        sharedTts?.language = Locale.CHINESE
                        pendingSpeech?.let { p ->
                            pendingSpeech = null
                            sharedTts?.speak(p, TextToSpeech.QUEUE_FLUSH, null, "botv_read")
                        }
                    }
                }
            } else if (!ttsReady) {
                pendingSpeech = text
            } else {
                sharedTts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "botv_read")
            }
        }

        fun stopFallbackSpeech() {
            pendingSpeech = null
            try { sharedTts?.stop() } catch (_: Exception) { }
        }
        /** 把记下的受控应用拉回前台；失败只记日志，不影响管控 */
        fun launchPackage(context: android.content.Context, pkg: String): Boolean = try {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            if (intent == null) false else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                context.startActivity(intent)
                Diag.info("UI", "resumed previous app $pkg")
                true
            }
        } catch (e: Exception) {
            Diag.warn("UI", "resume $pkg failed: ${e.message}")
            false
        }

        fun isTv(context: Context): Boolean = BuildConfig.FLAVOR == "tv"
    }
}
