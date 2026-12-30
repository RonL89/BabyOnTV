package com.babyontv.tv

import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/** 局域网 HTTP 服务：孩子端学习页、家长面板与集成 API 全部经由它提供（默认 8099 端口，冲突自动递增重试 8099~8118）。 */
class LanServer(
    private val context: Context,
    private val store: LocalStore,
    private val assets: AssetManager,
    private val port: Int = 8099
) {
    @Volatile private var socket: ServerSocket? = null
    private val serverLock = Any()
    @Volatile private var serverGen = 0
    // 响应一律 Connection: close，浏览器每个请求开一条新连接；它还会预连接几条空连接，
    // 这些空连接要等 soTimeout(8s) 才释放。固定小线程池会被它们占满，后面的真实请求
    // 排队到浏览器超时断开，服务端再往死连接写 → 满屏 Broken pipe。
    // 改成带上限的可伸缩池：空闲线程自动回收，突发并发也不会互相阻塞。
    private val pool = java.util.concurrent.ThreadPoolExecutor(
        8, 64, 30L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue(),
        { r -> Thread(r, "lan-http").apply { isDaemon = true } }
    )
    @Volatile private var running = false
    var boundPort: Int = -1
        private set

    companion object {
        @Volatile private var instance: LanServer? = null
        fun setInstance(server: LanServer?) { instance = server }
        fun getBoundPort(): Int = instance?.boundPort ?: 8099
    }

    /** 最大尝试端口数（8099~8118 共 20 个端口） */
    private val maxPortAttempts = 20

    fun isAlive(): Boolean = running && socket?.isClosed == false

    fun start() {
        val myGen: Int
        synchronized(serverLock) {
            if (isAlive()) return
            running = false
            boundPort = bindAvailablePort(port, maxPortAttempts)
            if (boundPort < 0) {
                Diag.error("HTTP", "LanServer 无法绑定任何端口 $port~${port + maxPortAttempts - 1}")
                return
            }
            Diag.info("HTTP", "LanServer listening on $boundPort")
            running = true
            myGen = ++serverGen
        }
        Thread {
            while (running && serverGen == myGen) {
                val listen = socket
                if (listen == null || listen.isClosed) {
                    if (!running || serverGen != myGen) break
                    var rebound = false
                    synchronized(serverLock) {
                        if (running && serverGen == myGen && (socket == null || socket?.isClosed == true)) {
                            Diag.warn("HTTP", "LanServer socket closed unexpectedly, rebinding...")
                            val newPort = bindAvailablePort(port, maxPortAttempts)
                            if (newPort > 0) {
                                boundPort = newPort
                                Prefs.setLocalPort(context, newPort)
                                WebShell.Companion.PrefsHolder.baseUrl = Prefs.localBase(context)
                                Diag.info("HTTP", "LanServer rebound on $newPort")
                                rebound = true
                            }
                        } else {
                            rebound = true
                        }
                    }
                    if (!rebound) try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                    continue
                }
                try {
                    val client = listen.accept()
                    try {
                        pool.execute { handle(client) }
                    } catch (e: Exception) {
                        try { client.close() } catch (_: Exception) { }
                    }
                } catch (e: Exception) {
                    if (running && serverGen == myGen) try { Thread.sleep(100) } catch (_: InterruptedException) { break }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    fun stop() {
        synchronized(serverLock) {
            running = false
            serverGen++
            try { socket?.close() } catch (e: Exception) { }
            socket = null
        }
    }

    /** 从 startPort 开始递增尝试 maxAttempts 个端口，真正绑定并保留 socket，返回绑定端口；全部失败返回 -1 */
    private fun bindAvailablePort(startPort: Int, maxAttempts: Int): Int {
        for (i in 0 until maxAttempts) {
            tryBind(startPort + i)?.let { return it }
        }
        return -1
    }

    private fun tryBind(p: Int): Int? = try {
        try { socket?.close() } catch (_: Exception) { }
        socket = null
        socket = ServerSocket().apply {
            reuseAddress = true
            bind(java.net.InetSocketAddress(p), 64)
        }
        p
    } catch (e: Exception) {
        null
    }

    private fun handle(client: Socket) {
        client.use { c ->
            c.soTimeout = 8000
            try {
                val input = BufferedInputStream(c.getInputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val path = parts[1].substringBefore('?')
                val query = parts[1].substringAfter('?', "")

                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val length = headers["content-length"]?.toIntOrNull() ?: 0
                if (length !in 0..4000000) return reply(c.getOutputStream(), 413, "text/plain", "Request too large".toByteArray())
                val body = if (length > 0) readBody(input, length) else ""

                val out = c.getOutputStream()
                if (method == "OPTIONS") return reply(out, 204, null, null)
                val local = c.inetAddress?.isLoopbackAddress ?: false
                route(method, path, query, headers, body, out, local)
            } catch (e: Exception) {
                // 客户端先断开是常态（面板取消请求、浏览器关页面），不该记成错误刷满日志；
                // 其它异常必须留痕，否则接口 500 时日志里一条线索都没有。
                if (!isClientGone(e)) Diag.error("HTTP", "handle failed", e)
            }
        }
    }

    private fun route(method: String, path: String, query: String, headers: Map<String, String>, body: String, out: OutputStream, local: Boolean) {
        val q = try {
            if (query.isEmpty()) emptyMap() else query.split("&").associate {
                val kv = it.split("=", limit = 2)
                kv[0] to java.net.URLDecoder.decode(kv.getOrElse(1) { "" }, "UTF-8")
            }
        } catch (_: IllegalArgumentException) {
            return json(out, 400, err("bad_query").put("message", "查询参数编码错误"))
        }
        val deviceAccess = local && headers["x-device-token"] == AdminAuth.deviceToken
        // 导出走的是浏览器原生下载（<a download>），拿不到自定义请求头，令牌只能放查询串
        val downloadToken = if (path == "/api/logs/export") q["token"] else null
        val token = headers["authorization"]?.removePrefix("Bearer ") ?: headers["x-admin-token"] ?: downloadToken
        if (path == "/api/auth" && method == "POST") {
            val input = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
            val remember = input.optBoolean("remember")
            val session = AdminAuth.login(context, input.optString("passphrase"), remember)
            return if (session == null) json(out, 401, err("管理密码错误，连续错 5 次后需等待一分钟"))
                else json(out, 200, JSONObject().put("token", session).put("expiresIn", if (remember) 30 * 86400 else 43200))
        }
        if (path.startsWith("/api/") && path != "/api/hello") {
            val adminKey = headers["x-admin-key"]
            val parent = AdminAuth.valid(token) || (adminKey != null && AdminAuth.verify(context, adminKey))
            if (!deviceAccess && !parent) return json(out, 401, err("unauthorized"))
        }

        if (method != "GET") Diag.info("HTTP", "$method $path")
        try {
        when {
            path == "/api/hello" && method == "GET" -> {
                val info = JSONObject()
                    .put("app", "BabyOnTV")
                    .put("version", BuildConfig.VERSION_NAME)
                    .put("name", Prefs.deviceName(context))
                    .put("ip", localIp() ?: "")
                    .put("port", boundPort)
                    .put("questions", store.countQuestions())
                    .put("needsToken", true)
                    .put("passwordRequired", true)
                return json(out, 200, info)
            }
            path == "/api/state" && method == "GET" -> {
                DeviceRuntime.learning.flushUsage()
                return json(out, 200, JSONObject()
                    .put("config", store.config())
                    .put("today", store.todayStats())
                    .put("questions", store.countQuestions())
                    .put("roundsDoneToday", store.roundsDoneToday())
                    .put("repetition", store.repetitionStats())
                    .put("learning", DeviceRuntime.learning.status()))
            }
            path == "/api/config" && method == "PUT" -> {
                val input = try { JSONObject(body) } catch (e: Exception) { return json(out, 400, err("bad_json")) }
                return json(out, 200, JSONObject().put("config", store.saveConfig(input)))
            }
            path == "/api/history" && method == "GET" -> {
                DeviceRuntime.learning.flushUsage()
                val days = Regex("days=(\\d+)").find(query)?.groupValues?.get(1)?.toIntOrNull() ?: 7
                return json(out, 200, JSONObject().put("items", store.historyDays(days)))
            }
            path == "/api/events" && method == "GET" -> {
                return json(out, 200, JSONObject().put("items", store.recentEvents(q["limit"]?.toIntOrNull() ?: 50)))
            }
            path == "/api/password" && method == "POST" -> {
                val input = JSONObject(body)
                if (!AdminAuth.verify(context, input.optString("current"))) return json(out, 403, err("wrong_password").put("message", "当前密码不正确，连续错误 5 次后需等待一分钟"))
                AdminAuth.setPassword(context, input.optString("password"))
                return json(out, 200, JSONObject().put("ok", true))
            }
            path == "/api/logout" && method == "POST" -> { AdminAuth.forget(context, token); return json(out, 200, JSONObject().put("ok", true)) }
            path == "/api/remote" && method == "POST" -> {
                val parent = AdminAuth.valid(token)
                if (!parent && !deviceAccess) return json(out, 403, err("forbidden").put("message", "请先用管理密码登录"))
                val input = JSONObject(body.ifEmpty { "{}" })
                val status = DeviceRuntime.learning.remote(input.optString("action"), input.optInt("minutes"), if (parent) "panel" else "tv_quick_panel")
                GateService.refreshNow()
                return json(out, 200, JSONObject().put("learning", status))
            }
            path == "/api/logs" && method == "GET" -> return json(out, 200, JSONObject().put("lines", Diag.read(context, q["limit"]?.toIntOrNull()?.coerceIn(50, 3000) ?: 800, q["q"] ?: "")))
            path == "/api/logs" && method == "DELETE" -> { Diag.clear(context); return json(out, 200, JSONObject().put("ok", true)) }
            path == "/api/logs/export" && method == "GET" -> {
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
                return reply(out, 200, "application/zip", Diag.export(context), mapOf("Content-Disposition" to "attachment; filename=\"babyontv-logs-$stamp.zip\""))
            }
            path == "/api/device" && method == "GET" -> return json(out, 200, JSONObject().put("name", Prefs.deviceName(context))
                .put("version", BuildConfig.VERSION_NAME).put("flavor", BuildConfig.FLAVOR).put("ip", localIp() ?: "").put("port", boundPort)
                .put("arch", Build.SUPPORTED_ABIS.joinToString(","))
                .put("android", (if (Build.VERSION.SDK_INT >= 26) android.webkit.WebView.getCurrentWebViewPackage()?.let { it.versionName } else "") ?: "")
                .put("autostart", Watchdog.report(context)).put("monitor", GateService.diagnostics(context)))
            path == "/api/device" && method == "PUT" -> {
                val name = JSONObject(body).optString("name").trim()
                require(name.length in 1..32) { "设备名称需要 1–32 个字" }
                Prefs.setDeviceName(context, name)
                return json(out, 200, JSONObject().put("ok", true).put("name", name))
            }
            path == "/api/quiz/start" && method == "POST" -> {
                if (!deviceAccess) return json(out, 403, err("device_only"))
                return json(out, 200, DeviceRuntime.learning.start())
            }
            path == "/api/quiz/answer" && method == "POST" -> {
                if (!deviceAccess) return json(out, 403, err("device_only"))
                val result = DeviceRuntime.learning.answer(JSONObject(body))
                Diag.info("Quiz", "answer correct=${result.optBoolean("correct")} finished=${result.optBoolean("finished")} reward=${result.optDouble("rewardMinutes", 0.0)}")
                return json(out, 200, result)
            }
        }
        } catch (e: Exception) {
            // 客户端提前断开（刷新页面、切页、关标签、手机休眠）会让写响应抛 Broken pipe /
            // Connection reset。这不是设备故障，记成 ERROR 只会把真问题淹掉，静默丢弃即可。
            if (isClientGone(e)) return
            Diag.error("HTTP", "$method $path failed", e)
            return try {
                json(out, 400, JSONObject().put("error", "bad_request").put("message", e.message ?: "请求格式错误"))
            } catch (_: Exception) { }
        }


        if (path.startsWith("/api/")) return json(out, 404, err("not_found"))
        if (method != "GET") return json(out, 405, err("method_not_allowed"))
        serveStatic(path, out, headers["accept-encoding"]?.contains("gzip") == true, headers["if-none-match"])
    }

    /** gzip 后的静态文件缓存（资源随 APK 固定不变，压缩一次即可） */
    private val gzipCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    // 包含安装时间：同版本号的重新安装 / 调试构建也会让浏览器拿到新页面
    private val etag = "\"" + BuildConfig.VERSION_CODE + "-" + (try { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime } catch (_: Exception) { 0L }) + "\""

    private fun serveStatic(path: String, out: OutputStream, gzip: Boolean, ifNoneMatch: String?) {
        val (assetPath, contentType) = when {
            path == "/" || path == "/index.html" -> "web/index.html" to "text/html; charset=utf-8"
            path.startsWith("/admin/assets/") -> "admin" + path.removePrefix("/admin") to mime(path)
            path == "/admin" -> return reply(out, 301, null, null, mapOf("Location" to "/admin/"))
            path.startsWith("/admin") -> "admin/index.html" to "text/html; charset=utf-8"
            path.startsWith("/assets/") -> "web" + path to mime(path)
            else -> "web/index.html" to "text/html; charset=utf-8"
        }
        if (assetPath.contains("..")) return reply(out, 404, "text/plain; charset=utf-8", "404".toByteArray())
        // 页面本身每次校验（ETag = 版本号，升级后自动失效）
        val cache = "no-cache"
        if (ifNoneMatch == etag) return reply(out, 304, null, null, mapOf("ETag" to etag, "Cache-Control" to cache))
        try {
            val compressible = contentType.startsWith("text/") || contentType.contains("javascript") || contentType.contains("json") || contentType.contains("svg")
            val extra = mutableMapOf("ETag" to etag, "Cache-Control" to cache)
            val bytes = if (gzip && compressible) {
                extra["Content-Encoding"] = "gzip"; extra["Vary"] = "Accept-Encoding"
                gzipCache.getOrPut(assetPath) {
                    val raw = assets.open(assetPath).use { it.readBytes() }
                    ByteArrayOutputStream().also { buf -> java.util.zip.GZIPOutputStream(buf).use { it.write(raw) } }.toByteArray()
                }
            } else assets.open(assetPath).use { it.readBytes() }
            reply(out, 200, contentType, bytes, extra)
        } catch (e: Exception) {
            reply(out, 404, "text/plain; charset=utf-8", "404".toByteArray())
        }
    }

    private fun mime(path: String): String = when {
        path.endsWith(".css") -> "text/css; charset=utf-8"
        path.endsWith(".js") -> "application/javascript; charset=utf-8"
        path.endsWith(".json") -> "application/json; charset=utf-8"
        path.endsWith(".png") -> "image/png"
        path.endsWith(".jpg") -> "image/jpeg"
        path.endsWith(".svg") -> "image/svg+xml"
        path.endsWith(".woff2") -> "font/woff2"
        path.endsWith(".woff") -> "font/woff"
        path.endsWith(".ttf") -> "font/ttf"
        path.endsWith(".txt") -> "text/plain; charset=utf-8"
        else -> "application/octet-stream"
    }

    private fun json(out: OutputStream, code: Int, obj: JSONObject) =
        reply(out, code, "application/json; charset=utf-8", obj.toString().toByteArray())

    private fun err(message: String) = JSONObject().put("error", "request_failed").put("message", message)

    /** 连接已由客户端关闭：写失败属于正常现象，不该进错误日志，也不该再尝试写回去 */
    private fun isClientGone(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            val msg = cur.message.orEmpty().lowercase()
            if (msg.contains("broken pipe") || msg.contains("connection reset") ||
                msg.contains("socket closed") || msg.contains("stream closed") || msg.contains("epipe")) return true
            cur = cur.cause
        }
        return false
    }

    private fun reply(out: OutputStream, code: Int, contentType: String?, bytes: ByteArray?, extra: Map<String, String> = emptyMap()) {
        val body = bytes ?: ByteArray(0)
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(code).append(" ").append(reason(code)).append("\r\n")
        if (contentType != null) head.append("Content-Type: ").append(contentType).append("\r\n")
        head.append("Content-Length: ").append(body.size).append("\r\n")
        head.append("Connection: close\r\n")
        if (!extra.containsKey("Cache-Control")) head.append("Cache-Control: no-store\r\n")
        extra.forEach { (k, v) -> head.append(k).append(": ").append(v).append("\r\n") }
        head.append("Access-Control-Allow-Origin: *\r\n")
        head.append("Access-Control-Allow-Methods: GET,POST,PUT,DELETE,OPTIONS\r\n")
        head.append("Access-Control-Allow-Headers: Content-Type,X-Admin-Token,Authorization,X-Admin-Key,X-Device-Token\r\n")
        head.append("Access-Control-Allow-Private-Network: true\r\n")
        head.append("\r\n")
        out.write(head.toString().toByteArray())
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"; 204 -> "No Content"; 304 -> "Not Modified"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
        301 -> "Moved Permanently"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 413 -> "Payload Too Large"; 429 -> "Too Many Requests"; 500 -> "Internal Server Error"; else -> "OK"
    }

    fun localIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
    } catch (_: Exception) { null }

    private fun readLine(input: BufferedInputStream): String? {
        val buf = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.isEmpty()) null else buf.toString()
            if (b == '\n'.code) {
                if (buf.isNotEmpty() && buf.last() == '\r') buf.setLength(buf.length - 1)
                return buf.toString()
            }
            buf.append(b.toChar())
            if (buf.length > 16384) return buf.toString()
        }
    }

    private fun readBody(input: BufferedInputStream, length: Int): String {
        val bytes = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(bytes, read, length - read)
            if (n < 0) break
            read += n
        }
        return String(bytes, 0, read, Charsets.UTF_8)
    }
}
