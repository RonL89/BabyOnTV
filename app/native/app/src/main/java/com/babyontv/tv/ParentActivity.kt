package com.babyontv.tv

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.webkit.WebView
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

/**
 * 家长验证与原生「家长中心」。
 *
 * - 电视端：大按钮横排，支持遥控器方向键 + 确定键一键操作（不裁切聚焦缩放描边）。
 * - 手机 / 竖屏平板端：自动切换为 2 列网格排版，按钮文字清晰不挤压。
 * - 使用显式页面状态机（AUTH / CHANGE_PWD / HUB / WEB），返回键与生命周期行为准确无闪烁。
 */
class ParentActivity : Activity() {
    private enum class Page { NONE, AUTH, CHANGE_PWD, HUB, WEB }

    private var verified = false
    private var page = Page.NONE
    private var web: WebView? = null
    private var stoppedAt = 0L
    private var statusRefresh: (() -> Unit)? = null
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var qrRetryTask: Runnable? = null
    private val tv get() = DeviceBridge.isTv(this)
    private val large get() = TvUi.isLargeScreen(this)
    private val narrow get() = !tv && resources.configuration.screenWidthDp < 720
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DeviceRuntime.ensure(this)
        if (tv) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        if (AdminAuth.configured(this) && AdminAuth.recentlyVerified()) {
            verified = true
            showHub()
        } else {
            form(!AdminAuth.configured(this))
        }
    }

    fun changePassword() = form(true, true)

    private fun hideIme() {
        currentFocus?.let {
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(it.windowToken, 0)
        }
    }

    private fun cancelQrRetry() {
        qrRetryTask?.let { uiHandler.removeCallbacks(it) }
        qrRetryTask = null
    }

    private fun destroyWeb() {
        cancelQrRetry()
        web?.destroy()
        web = null
    }

    private fun form(setup: Boolean, changing: Boolean = false) {
        destroyWeb()
        statusRefresh = null
        page = if (changing) Page.CHANGE_PWD else Page.AUTH
        val p = TvUi.palette(this)
        val showQr = tv && !setup && !changing
        val content = LinearLayout(this).apply {
            orientation = if (showQr) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            gravity = if (showQr) Gravity.CENTER else if (tv) Gravity.CENTER_HORIZONTAL else Gravity.NO_GRAVITY
            setPadding(dp(if (showQr) 48 else 24), dp(if (tv) 28 else 40), dp(if (showQr) 48 else 24), dp(32))
            setBackgroundColor(p.bg)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }
        content.addView(column, LinearLayout.LayoutParams(if (showQr) dp(440) else if (tv) dp(552) else -1, -2))
        fun text(value: String, size: Float, color: Int = p.text) = TextView(this).apply {
            text = value; textSize = size; setTextColor(color); setPadding(0, dp(8), 0, dp(8))
        }
        column.addView(text(if (changing) "修改管理密码" else if (setup) "设置管理密码" else "家长验证", if (tv) 32f else 28f).apply { paint.isFakeBoldText = true })
        column.addView(text(if (setup) "请设置 6–64 位密码，进入家长中心或手机扫码管理都需要验证。" else "请输入管理密码", 15f, p.text2))
        val secret = android.widget.EditText(this).apply {
            hint = if (changing) "新密码" else "管理密码"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            TvUi.field(this)
        }
        column.addView(secret, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val confirm = android.widget.EditText(this).apply {
            hint = "再次输入密码"
            isSingleLine = true
            inputType = secret.inputType
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            TvUi.field(this)
        }
        if (setup) column.addView(confirm, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        val error = text("", 14f, p.warn)
        column.addView(error)
        lateinit var submit: Button
        fun go() {
            if (!submit.isEnabled) return
            val value = secret.text.toString()
            if (setup) {
                if (value.length !in 6..64 || value != confirm.text.toString()) {
                    error.text = "密码需要 6–64 位，两次输入须一致"; return
                }
                submit.isEnabled = false
                submit.text = "正在保存…"
                error.text = ""
                Thread {
                    AdminAuth.setPassword(this, value)
                    AdminAuth.markVerified()
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        if (!Prefs.onboarded(this)) {
                            startActivity(Intent(this, OnboardingActivity::class.java)); finish(); return@runOnUiThread
                        }
                        verified = true
                        Toast.makeText(this, "管理密码已保存", Toast.LENGTH_SHORT).show()
                        showHub()
                    }
                }.start()
            } else {
                submit.isEnabled = false
                submit.text = "正在验证…"
                error.text = ""
                Thread {
                    val ok = AdminAuth.verify(this, value)
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        submit.isEnabled = true
                        submit.text = "验证并进入家长中心"
                        if (ok) { AdminAuth.markVerified(); verified = true; showHub() }
                        else { error.text = "密码错误，连续错误 5 次后需等待一分钟"; secret.setText(""); secret.requestFocus() }
                    }
                }.start()
            }
        }
        submit = TvUi.button(this, if (setup) "保存密码" else "验证并进入家长中心", true) { go() }
        column.addView(submit, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(6) })
        (if (setup) confirm else secret).setOnEditorActionListener { _, _, _ -> go(); true }
        if (!setup || changing) {
            column.addView(TvUi.button(this, if (changing) "取消" else "返回答题") {
                if (changing) showHub() else { AdminAuth.clearVerified(); startActivity(Intent(this, MainActivity::class.java)); finish() }
            }, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(16) })
        }
        if (setup && !changing) {
            column.addView(text(if (tv) "之后在学习页最上方连续短按遥控器 ↑ 5 次，可重新打开家长中心。" else "之后在学习页点右上角「家长」按钮，可重新打开家长中心。", 14f, p.text2))
        }
        if (showQr) {
            val qrCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(24), dp(22), dp(24), dp(22))
                background = GradientDrawable().apply {
                    setColor(p.surface)
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), p.surface2)
                }
            }
            fun populateQr(retryOnEmpty: Boolean) {
                qrCard.removeAllViews()
                qrCard.addView(TvUi.text(this, "手机扫码直接管理", 20f, p.text, true).apply {
                    gravity = Gravity.CENTER
                })
                val conn = DeviceRuntime.connection(this)
                val ip = conn.optString("ip", "")
                val port = conn.optInt("port", 8099)
                if (ip.isNotEmpty()) {
                    val url = "http://$ip:$port/admin/"
                    val qrBox = LinearLayout(this).apply {
                        gravity = Gravity.CENTER
                        setPadding(dp(10), dp(10), dp(10), dp(10))
                        background = GradientDrawable().apply {
                            setColor(Color.WHITE)
                            cornerRadius = dp(14).toFloat()
                        }
                    }
                    val qrImg = ImageView(this).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        try {
                            setImageBitmap(QrCode.bitmap(url, 8, 4))
                        } catch (_: Throwable) { }
                    }
                    qrBox.addView(qrImg, LinearLayout.LayoutParams(dp(208), dp(208)))
                    qrCard.addView(qrBox, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(16) })
                    qrCard.addView(TvUi.text(this, url, 15f, p.warn, true).apply {
                        gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
                    qrCard.addView(TvUi.text(this, "手机扫码后输入管理密码即可操作\n（需与电视连接同一 Wi-Fi）", 13f, p.text2).apply {
                        gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
                } else {
                    qrCard.addView(TvUi.text(this, if (retryOnEmpty) "正在获取 Wi-Fi 地址…" else "未连接 Wi-Fi\n暂无法使用手机扫码管理", 15f, p.text2).apply {
                        gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(24); bottomMargin = dp(16) })
                    if (retryOnEmpty) {
                        cancelQrRetry()
                        val task = Runnable {
                            qrRetryTask = null
                            if (!isFinishing && page == Page.AUTH) populateQr(false)
                        }
                        qrRetryTask = task
                        uiHandler.postDelayed(task, 3000L)
                    }
                }
            }
            populateQr(true)
            content.addView(qrCard, LinearLayout.LayoutParams(dp(300), -2).apply { leftMargin = dp(40) })
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(p.bg)
            addView(content)
        })
        secret.requestFocus()
    }

    /** 原生大按钮「家长中心」：TV 横排大按钮、手机/窄屏平板 2 列网格自适应 */
    private fun showHub() {
        hideIme()
        destroyWeb()
        page = Page.HUB
        val p = TvUi.palette(this)
        val padH = dp(if (tv) 76 else 18)
        val padV = dp(if (tv) 32 else 24)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(p.bg)
            setPadding(padH, padV, padH, padV + dp(8))
        }

        // 顶部标题与实时状态
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TvUi.text(this, "家长中心", if (large) 30f else 24f, p.text, true),
            LinearLayout.LayoutParams(0, -2, 1f))
        titleRow.addView(TvUi.text(this, "v${BuildConfig.VERSION_NAME}", if (large) 15f else 12f, p.text3))
        root.addView(titleRow)

        val statusLine = TvUi.text(this, "", if (large) 17f else 14f, p.text2)
        root.addView(statusLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(12) })

        fun refreshStatus() {
            val st = DeviceRuntime.learning.status()
            val cfg = DeviceRuntime.store.config()
            val today = DeviceRuntime.store.todayStats()
            val usedMin = Math.round(today.optDouble("usedMinutes", st.optDouble("usedMinutes", 0.0))).toInt()
            val dailyMin = cfg.optInt("dailyMinutes", 40)
            val remSec = st.optLong("remainingSeconds", 0) + st.optLong("freeQuotaSeconds", 0)
            val remMin = (remSec + 59) / 60
            val stateLabel = when {
                st.optBoolean("free") -> "当前：已临时放行"
                st.optString("reason") == "locked" -> "当前：已手动锁定"
                st.optString("reason") == "quota" -> "当前：今日时长已用完"
                st.optString("reason") == "schedule" -> "当前：非允许观看时段"
                st.optString("reason") == "rounds" -> "当前：今日任务已完成"
                remMin > 0 -> "当前：可观看（剩余约 $remMin 分钟）"
                else -> "当前：等待答题解锁"
            }
            val limitStr = if (dailyMin >= 480) "不限" else "${dailyMin} 分钟"
            statusLine.text = "$stateLabel  ·  今日已用 $usedMin / $limitStr  ·  已答 ${today.optInt("answered", 0)} 题"
        }
        statusRefresh = ::refreshStatus

        fun sectionTitle(label: String) {
            root.addView(TvUi.text(this, label, if (large) 15f else 13f, p.text3, true),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14); bottomMargin = dp(8) })
        }

        // 自适应按钮组：TV/宽屏一行排开；窄屏手机自动 2 列网格；TV 多按钮行自动收紧内边距防 720p 裁字
        fun addButtonGroup(buttons: List<Button>, tvHeightDp: Int) {
            val cols = if (narrow) 2 else buttons.size
            val gap = dp(10)
            val denseTv = tv && cols >= 4
            var i = 0
            while (i < buttons.size) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    clipChildren = false
                    clipToPadding = false
                    if (tv) setPadding(dp(8), dp(4), dp(8), dp(4))
                }
                for (c in 0 until cols) {
                    val idx = i + c
                    if (idx < buttons.size) {
                        val b = buttons[idx]
                        if (narrow) {
                            b.setPadding(dp(12), dp(12), dp(12), dp(12))
                            b.textSize = 14f
                            b.minHeight = dp(46)
                        } else if (denseTv) {
                            b.setPadding(dp(10), dp(10), dp(10), dp(10))
                            b.textSize = 16f
                            b.minHeight = dp(tvHeightDp)
                        }
                        row.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply {
                            if (c > 0) leftMargin = gap
                        })
                    } else {
                        row.addView(android.view.View(this), LinearLayout.LayoutParams(0, 1, 1f).apply {
                            if (c > 0) leftMargin = gap
                        })
                    }
                }
                root.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    if (i > 0) topMargin = gap
                })
                i += cols
            }
        }

        // 1. 一键管控
        sectionTitle("一键管控")
        fun doRemote(action: String, minutes: Int, tip: String) {
            DeviceRuntime.learning.remote(action, minutes, "tv_parent_hub")
            GateService.refreshNow()
            refreshStatus()
            Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
        }
        val firstBtn = TvUi.button(this, "解锁 30 分", true) { doRemote("unlock", 30, "已临时解锁 30 分钟") }
        addButtonGroup(listOf(
            firstBtn,
            TvUi.button(this, "解锁 60 分", false) { doRemote("unlock", 60, "已临时解锁 60 分钟") },
            TvUi.button(this, "立即锁定", false) { doRemote("lock", 0, "已立即锁定") },
            TvUi.button(this, "恢复规则", false) { doRemote("cancel", 0, "已恢复默认规则") },
            TvUi.button(this, "关闭管控", false) { doRemote("indefinite", 0, "已暂时关闭管控") }
        ), 54)

        // 2. 启用科目（识字 / 英语 / 书写）
        sectionTitle("启用科目（点击切换，至少保留 1 科）")
        val allSubjects = listOf("识字", "英语", "书写")
        val subjectBtns = mutableMapOf<String, Button>()

        fun currentSubjects(): MutableSet<String> {
            val arr = DeviceRuntime.store.config().optJSONArray("quizSubjects")
            if (arr == null || arr.length() == 0) return allSubjects.toMutableSet()
            val set = mutableSetOf<String>()
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotEmpty() }?.let { set.add(it) }
            return if (set.isEmpty()) allSubjects.toMutableSet() else set
        }

        fun refreshSubjects() {
            val active = currentSubjects()
            allSubjects.forEach { subj ->
                val on = subj in active
                subjectBtns[subj]?.text = if (on) "✓ $subj" else "$subj（关）"
                subjectBtns[subj]?.alpha = if (on) 1f else 0.55f
            }
        }

        val subjList = allSubjects.map { subj ->
            TvUi.button(this, subj, false) {
                val active = currentSubjects()
                if (subj in active) {
                    if (active.size <= 1) {
                        Toast.makeText(this, "至少保留一个科目", Toast.LENGTH_SHORT).show()
                        return@button
                    }
                    active.remove(subj)
                } else {
                    active.add(subj)
                }
                val nextArr = JSONArray()
                allSubjects.filter { it in active }.forEach { nextArr.put(it) }
                DeviceRuntime.store.saveConfig(JSONObject().put("quizSubjects", nextArr))
                refreshSubjects()
            }.also { subjectBtns[subj] = it }
        }
        addButtonGroup(subjList, 50)
        refreshSubjects()

        // 3. 常用规则（点击直接循环切换）
        sectionTitle("常用规则（点击切换）")
        lateinit var btnTts: Button
        lateinit var btnCount: Button
        lateinit var btnSession: Button
        lateinit var btnDaily: Button
        lateinit var btnWindow: Button

        // 预设允许时段：全天 / 8-21点（晚9点禁看）/ 8-20:30 / 8-20点
        data class WinPreset(val allDay: Boolean, val start: String, val end: String, val label: String)
        val winPresets = listOf(
            WinPreset(true, "08:00", "21:00", "全天"),
            WinPreset(false, "08:00", "21:00", "8-21点"),
            WinPreset(false, "08:00", "20:30", "8-20:30"),
            WinPreset(false, "08:00", "20:00", "8-20点")
        )

        fun refreshRules() {
            val c = DeviceRuntime.store.config()
            val tts = c.optBoolean("ttsEnabled", true)
            val qCount = c.optInt("questionsPerRound", 5)
            val sess = c.optInt("sessionMinutes", 10)
            val daily = c.optInt("dailyMinutes", 40)
            val allDay = c.optBoolean("allDay", true)
            val wStart = c.optString("windowStart", "08:00")
            val wEnd = c.optString("windowEnd", "21:00")
            val winLabel = if (allDay) "全天" else winPresets.firstOrNull { !it.allDay && it.start == wStart && it.end == wEnd }?.label ?: "$wStart-$wEnd"
            btnTts.text = "读题：${if (tts) "开" else "关"}"
            btnCount.text = "每组：$qCount 题"
            btnSession.text = "解锁：$sess 分"
            btnDaily.text = "上限：${if (daily >= 480) "不限" else "${daily}分"}"
            btnWindow.text = "时段：$winLabel"
            refreshStatus()
        }

        fun cycleInt(key: String, choices: List<Int>, fallback: Int) {
            val cur = DeviceRuntime.store.config().optInt(key, fallback)
            val idx = choices.indexOf(cur)
            val next = choices[(idx + 1) % choices.size]
            DeviceRuntime.store.saveConfig(JSONObject().put(key, next))
            refreshRules()
        }

        btnTts = TvUi.button(this, "", false) {
            val cur = DeviceRuntime.store.config().optBoolean("ttsEnabled", true)
            DeviceRuntime.store.saveConfig(JSONObject().put("ttsEnabled", !cur))
            refreshRules()
        }
        btnCount = TvUi.button(this, "", false) { cycleInt("questionsPerRound", listOf(3, 5, 8, 10), 5) }
        btnSession = TvUi.button(this, "", false) { cycleInt("sessionMinutes", listOf(10, 15, 20, 30, 45, 60), 10) }
        btnDaily = TvUi.button(this, "", false) { cycleInt("dailyMinutes", listOf(30, 40, 60, 90, 120, 480), 40) }
        btnWindow = TvUi.button(this, "", false) {
            val c = DeviceRuntime.store.config()
            val allDay = c.optBoolean("allDay", true)
            val wStart = c.optString("windowStart", "08:00")
            val wEnd = c.optString("windowEnd", "21:00")
            val curIdx = winPresets.indexOfFirst { it.allDay == allDay && (allDay || (it.start == wStart && it.end == wEnd)) }
            val next = winPresets[(curIdx + 1) % winPresets.size]
            DeviceRuntime.store.saveConfig(JSONObject()
                .put("allDay", next.allDay)
                .put("windowStart", next.start)
                .put("windowEnd", next.end))
            GateService.refreshNow()
            refreshRules()
        }
        addButtonGroup(listOf(btnTts, btnCount, btnSession, btnDaily, btnWindow), 54)
        refreshRules()

        // 4. 设备与管理
        sectionTitle("设备与管理")
        addButtonGroup(listOf(
            TvUi.button(this, "权限与设置", false) { startActivity(Intent(this, SettingsActivity::class.java)) },
            TvUi.button(this, "手机扫码管理", false) { showPage(Prefs.localBase(this) + "#/pair") },
            TvUi.button(this, "修改管理密码", false) { form(true, true) },
            TvUi.button(this, "返回答题", false) {
                AdminAuth.clearVerified()
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                finish()
            }
        ), 54)

        setContentView(ScrollView(this).apply {
            isFillViewport = true
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(p.bg)
            addView(root)
        })
        firstBtn.requestFocus()
    }

    private fun showPage(url: String) {
        hideIme()
        destroyWeb()
        statusRefresh = null
        page = Page.WEB
        val created = WebView(this).apply {
            WebShell.configureSettings(this, this@ParentActivity)
            addJavascriptInterface(DeviceBridge(this@ParentActivity, true, this), "BOTVNative")
        }
        web = created
        setContentView(created)
        created.loadUrl(url)
        created.requestFocus()
    }

    private fun handleBack(): Boolean {
        if ((page == Page.WEB || page == Page.CHANGE_PWD) && verified) {
            showHub()
            return true
        }
        if (page == Page.HUB) {
            AdminAuth.clearVerified()
        }
        return false
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && handleBack()) return true
        return super.onKeyDown(keyCode, event)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!handleBack()) super.onBackPressed()
    }

    override fun onStop() {
        super.onStop()
        stoppedAt = android.os.SystemClock.elapsedRealtime()
    }

    override fun onStart() {
        super.onStart()
        // 从系统权限页返回时，只要仍在 2 分钟免密窗口内就无需重输密码；超时才重新验证
        if (verified && stoppedAt > 0 && !AdminAuth.recentlyVerified() && android.os.SystemClock.elapsedRealtime() - stoppedAt > 60000) {
            verified = false
            destroyWeb()
            form(false)
        } else if (page == Page.HUB) {
            statusRefresh?.invoke()
        }
    }

    override fun onDestroy() {
        destroyWeb()
        super.onDestroy()
    }
}
