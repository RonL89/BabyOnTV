package com.babyontv.tv

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.DownloadListener
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.net.URL

class WebShell(private val context: Context) {

    @SuppressLint("SetJavaScriptEnabled")
    fun create(url: String): WebView {
        val web = WebView(context)
        configureSettings(web, context)
        web.loadUrl(url)
        return web
    }

    companion object {
        /** 只允许加载本机学习页，外链一律拦截 */
        fun isAllowed(url: String?): Boolean {
            if (url == null || url == "about:blank") return true
            val base = PrefsHolder.baseUrl ?: return false
            return try {
                val target = URL(url)
                val source = URL(base)
                target.protocol == source.protocol && target.host == source.host && target.port == source.port
            } catch (_: Throwable) {
                false
            }
        }

        /** 仅配置 WebView settings，不执行 loadUrl —— 供桥接先注入场景使用 */
        @SuppressLint("SetJavaScriptEnabled")
        fun configureSettings(web: WebView, context: Context) {
            WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
            web.setBackgroundColor(TvUi.background(context))
            web.isFocusable = true
            web.isFocusableInTouchMode = true

            val s = web.settings
            s.javaScriptEnabled = true
            s.domStorageEnabled = true
            s.databaseEnabled = true
            s.cacheMode = WebSettings.LOAD_NO_CACHE
            s.loadsImagesAutomatically = true
            s.blockNetworkImage = false
            s.mediaPlaybackRequiresUserGesture = false
            s.allowFileAccess = false
            s.setSupportZoom(false)
            s.builtInZoomControls = false
            s.displayZoomControls = false
            val isTv = DeviceBridge.isTv(context)
            s.useWideViewPort = !isTv
            s.loadWithOverviewMode = !isTv
            web.setInitialScale(if (isTv) 100 else 0)
            s.userAgentString = s.userAgentString + " BabyOnTV/" + BuildConfig.VERSION_NAME + " (Android)"

            web.webViewClient = object : WebViewClient() {
                private val mainHandler = Handler(Looper.getMainLooper())
                private var retryCount = 0
                private var retryTask: Runnable? = null
                private var hadError = false

                private fun cancelRetry() {
                    retryTask?.let { mainHandler.removeCallbacks(it) }
                    retryTask = null
                }

                private fun handleMainError(view: WebView?, failingUrl: String?, desc: String) {
                    val v = view ?: return
                    val target = failingUrl?.takeIf { it.startsWith("http://127.0.0.1:") } ?: return
                    hadError = true
                    Diag.warn("WebShell", "load error ($desc) url=$target retry=$retryCount")
                    DeviceRuntime.ensureServerAlive(context)
                    cancelRetry()
                    val latestBase = Prefs.localBase(context)
                    val hashPart = if ("#" in target) target.substring(target.indexOf('#')) else "#/quiz"
                    val reloadUrl = latestBase + hashPart
                    if (retryCount < 5) {
                        retryCount++
                        val html = "<!doctype html><html><meta charset='utf-8'><body style='margin:0;height:100vh;display:-webkit-flex;display:flex;-webkit-align-items:center;align-items:center;-webkit-justify-content:center;justify-content:center;background:#14171f;color:#c5ccdb;font-family:sans-serif;font-size:20px;'>正在连接学习页（第 ${retryCount} 次重试）…</body></html>"
                        v.loadDataWithBaseURL("about:blank", html, "text/html", "utf-8", null)
                        val task = Runnable {
                            retryTask = null
                            try { v.loadUrl(reloadUrl) } catch (_: Throwable) { }
                        }
                        retryTask = task
                        mainHandler.postDelayed(task, 1500L)
                    } else {
                        val safeUrl = reloadUrl.replace("'", "%27")
                        val html = "<!doctype html><html><meta charset='utf-8'><body style='margin:0;padding:32px;height:100vh;box-sizing:border-box;display:-webkit-flex;display:flex;-webkit-flex-direction:column;flex-direction:column;-webkit-align-items:center;align-items:center;-webkit-justify-content:center;justify-content:center;background:#14171f;color:#f4f6fa;font-family:sans-serif;text-align:center;'><div style='font-size:24px;font-weight:700;margin-bottom:12px;'>学习页暂时无法连接</div><div style='font-size:15px;color:#9aa3b5;margin-bottom:24px;line-height:1.6;'>如果开启了代理/VPN（如 V2rayNG），请在分应用代理中将「宝宝请听题」设为绕过模式。</div><button onclick=\"location.href='$safeUrl'\" style='background:#ff8a3d;color:#fff;border:0;border-radius:12px;padding:12px 32px;font-size:18px;font-weight:600;'>重新加载</button><script>window.TV={move:function(){return false;},select:function(){location.href='$safeUrl';},back:function(){}};</script></body></html>"
                        v.loadDataWithBaseURL("about:blank", html, "text/html", "utf-8", null)
                    }
                }

                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    return !isAllowed(url)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (url != null && url.startsWith("http://127.0.0.1:")) hadError = false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!hadError && url != null && url.startsWith("http://127.0.0.1:")) {
                        retryCount = 0
                        cancelRetry()
                    }
                }

                @Suppress("DEPRECATION")
                override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                    if (Build.VERSION.SDK_INT < 23) handleMainError(view, failingUrl, "$errorCode:$description")
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    if (Build.VERSION.SDK_INT >= 23 && request?.isForMainFrame == true) {
                        handleMainError(view, request.url?.toString(), "${error?.errorCode}:${error?.description}")
                    }
                }
            }
            web.webChromeClient = WebChromeClient()

            // 支持 /api/logs/export 的文件下载
            web.setDownloadListener(object : DownloadListener {
                override fun onDownloadStart(url: String, userAgent: String, contentDisposition: String, mimetype: String, contentLength: Long) {
                    try {
                        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                        intent.data = android.net.Uri.parse(url)
                        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    } catch (e: Throwable) {
                        com.babyontv.tv.Diag.error("WebShell.download", "download failed", e)
                    }
                }
            })
        }

        object PrefsHolder {
            @Volatile
            var baseUrl: String? = null
        }
    }
}
