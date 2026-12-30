package com.babyontv.tv

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File

/**
 * 离线语音播放器：串行播放队列（同一时刻只响一段，但排队时互不打断）。
 *
 * 为什么需要队列：渲染一道题时前端会连续请求「题干音」和「选项音」。
 * 旧实现 play() 第一句就 stop()，后一条请求会把前一条当场掐掉，
 * 结果孩子听到的永远是选项音，题干本身从来没被读过。
 *
 * 优先级：题干（q_N.mp3）与音效（sfx_*.mp3）打断当前朗读并清空积压；
 * 选项音（q_N_opt_i.mp3）在后面排队，等题干读完再播。
 *
 * 优先用 AssetFileDescriptor 直接播放（构建时已对 mp3 设置 noCompress）；
 * 若 assets 被压缩导致 openFd 失败，则复制到缓存目录再播放。
 *
 * 语音走 STREAM_SYSTEM（用 legacy stream type 固定），刻意避开 STREAM_MUSIC：
 * 海信 VIDAA 的视频播放器不理会暂停键时，MediaPause 会把整个音乐流静音，
 * 若语音也在音乐流上就会被一起压掉，导致答题时「部分题没声音」。
 */
object AudioPlayer {
    /** 积压上限：遥控器连按方向键时避免语音排成长队 */
    private const val MAX_QUEUE = 6
    /** 题干读完后自动衔接播报选项前的自然停顿（毫秒） */
    private const val OPTION_AFTER_STEM_DELAY_MS = 500L
    /** 答错反馈音后衔接“正确答案选X”的自然停顿（毫秒） */
    private const val ANSWER_LABEL_DELAY_MS = 250L
    /** “正确答案选X”后衔接选项内容的紧凑停顿（毫秒） */
    private const val ANSWER_CONTENT_DELAY_MS = 120L

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingAdvance: Runnable? = null
    private var player: MediaPlayer? = null
    private var current = ""
    private var app: Context? = null
    private val queue = ArrayList<String>()

    /** 是否正在朗读（供 MediaPause 在朗读期间不静音，作为双保险） */
    @Volatile
    var speaking: Boolean = false
        private set

    /** 上次发声结束时间（elapsedRealtime），避免 isMusicActive 硬件尾音延迟触发误静音 */
    @Volatile
    var lastSpokeAt: Long = 0L
        private set

    fun recentlySpeaking(windowMs: Long = 2500L): Boolean =
        speaking || (lastSpokeAt > 0L && SystemClock.elapsedRealtime() - lastSpokeAt < windowMs)

    /** 媒体流被强制静音时的独立语音流：TV 或 API<26 走系统流，平板/手机 API 26+ 走无障碍独立语音流 */
    fun fallbackStream(): Int = if (BuildConfig.FLAVOR == "tv" || Build.VERSION.SDK_INT < 26) {
        AudioManager.STREAM_SYSTEM
    } else {
        AudioManager.STREAM_ACCESSIBILITY
    }

    /** 当前正在播放的文件名（诊断用） */
    @Volatile
    var currentFile: String = ""
        private set

    fun play(context: Context, filename: String) {
        if (filename.isEmpty()) return
        synchronized(lock) {
            app = context.applicationContext
            if (filename.contains(',')) {
                // 顺序播报序列（如答错后连播 sfx_wrong.mp3,sfx_ans_2.mp3,q_5_opt_2.mp3）
                val parts = filename.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.isEmpty()) return
                cancelPendingLocked()
                queue.clear()
                for (i in 1 until parts.size) queue.add(parts[i])
                startLocked(parts[0])
                return
            }
            if (isForeground(filename)) {
                // 题干与音效优先：打断当前朗读与等待，丢掉还在排队的旧内容
                cancelPendingLocked()
                queue.clear()
                if (current == filename && player != null) return
                startLocked(filename)
            } else {
                // 选项音策略：
                // 1. 若当前正在播题干/音效，只保留最新 1 条选项排队（覆盖旧排队项），绝不积压滞后；
                // 2. 若当前已播完题干（正在停顿等待、正在播旧选项音或空闲），直接打断并立刻播当前焦点，指哪读哪！
                if (current == filename && player != null) return
                if (player != null && isForeground(current)) {
                    queue.clear()
                    queue.add(filename)
                    Diag.info("Audio", "queue latest=" + filename)
                } else {
                    cancelPendingLocked()
                    queue.clear()
                    startLocked(filename)
                }
            }
        }
    }

    /** 题干 q_<n>.mp3 与音效 sfx_*.mp3 属于「必须马上听到」的一类 */
    private fun isForeground(file: String): Boolean {
        if (file.startsWith("sfx_")) return true
        if (!file.startsWith("q_")) return false
        val rest = file.substring(2)
        val dot = rest.indexOf('.')
        if (dot <= 0 || rest.substring(dot) != ".mp3") return false
        for (ch in rest.substring(0, dot)) if (!ch.isDigit()) return false
        return true
    }

    fun stop() {
        synchronized(lock) {
            cancelPendingLocked()
            queue.clear()
            if (speaking) lastSpokeAt = SystemClock.elapsedRealtime()
            releaseLocked()
            current = ""
            currentFile = ""
            speaking = false
        }
    }

    private fun cancelPendingLocked() {
        pendingAdvance?.let { mainHandler.removeCallbacks(it) }
        pendingAdvance = null
    }

    private fun releaseLocked() {
        val p = player ?: return
        player = null
        try { if (p.isPlaying) p.stop() } catch (_: Exception) { }
        try { p.release() } catch (_: Exception) { }
    }

    /** 播完/出错后接上队列里的下一段；没有下一段就收工 */
    private fun advanceLocked() {
        if (queue.isEmpty()) {
            current = ""
            currentFile = ""
            speaking = false
            return
        }
        startLocked(queue.removeAt(0))
    }

    private fun startLocked(filename: String) {
        releaseLocked()
        val context = app ?: return
        current = filename
        val mp = MediaPlayer()
        try {
            try {
                // 平时走正常 STREAM_MUSIC（音量键可控、所有设备均有声）；
                // 仅当后台视频无视暂停键被 MediaPause 强行静音时，切到独立语音通道避开媒体流静音：
                // - TV / 老系统走 STREAM_SYSTEM；
                // - 平板 / 手机（API 26+）走 USAGE_ASSISTANCE_ACCESSIBILITY，不受静音/免打扰影响。
                if (MediaPause.isMuted()) {
                    if (BuildConfig.FLAVOR == "tv" || Build.VERSION.SDK_INT < 26) {
                        @Suppress("DEPRECATION")
                        mp.setAudioAttributes(AudioAttributes.Builder()
                            .setLegacyStreamType(AudioManager.STREAM_SYSTEM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    } else {
                        mp.setAudioAttributes(AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    }
                } else {
                    mp.setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                }
            } catch (_: Throwable) { }
            val afd = try {
                context.assets.openFd("audio/" + filename)
            } catch (e: Exception) {
                null
            }
            if (afd != null) {
                mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
            } else {
                val dir = File(context.cacheDir, "audio").apply { mkdirs() }
                val target = File(dir, filename)
                if (!target.exists() || target.length() == 0L) {
                    context.assets.open("audio/" + filename).use { input ->
                        target.outputStream().use { out -> input.copyTo(out) }
                    }
                }
                mp.setDataSource(target.absolutePath)
            }
            mp.setOnCompletionListener {
                synchronized(lock) {
                    if (player === mp) {
                        player = null
                        lastSpokeAt = SystemClock.elapsedRealtime()
                        Diag.info("Audio", "play done file=" + filename + " queued=" + queue.size)
                        try { mp.release() } catch (_: Exception) { }
                        val nextDelayMs = when {
                            queue.isEmpty() -> 0L
                            filename == "sfx_wrong.mp3" && queue[0].startsWith("sfx_ans_") -> ANSWER_LABEL_DELAY_MS
                            filename.startsWith("sfx_ans_") && !isForeground(queue[0]) -> ANSWER_CONTENT_DELAY_MS
                            isForeground(filename) && !isForeground(queue[0]) -> OPTION_AFTER_STEM_DELAY_MS
                            else -> 0L
                        }
                        if (nextDelayMs > 0L) {
                            // 题干/反馈音读完后自然停顿再播下一段；停顿期间按键随时可打断
                            current = ""
                            currentFile = ""
                            speaking = false
                            cancelPendingLocked()
                            val task = Runnable {
                                synchronized(lock) {
                                    pendingAdvance = null
                                    if (player == null && queue.isNotEmpty()) advanceLocked()
                                }
                            }
                            pendingAdvance = task
                            mainHandler.postDelayed(task, nextDelayMs)
                        } else {
                            advanceLocked()
                        }
                    }
                }
            }
            mp.setOnErrorListener { _, what, extra ->
                synchronized(lock) {
                    if (player === mp) {
                        player = null
                        lastSpokeAt = SystemClock.elapsedRealtime()
                        Diag.warn("Audio", "play error file=" + filename + " what=" + what + " extra=" + extra)
                        try { mp.release() } catch (_: Exception) { }
                        advanceLocked()
                    }
                }
                true
            }
            mp.prepare()
            mp.start()
            player = mp
            speaking = true
            lastSpokeAt = SystemClock.elapsedRealtime()
            currentFile = filename
            Diag.info("Audio", "play ok file=" + filename + " musicMuted=" + MediaPause.isMuted())
        } catch (t: Throwable) {
            try { mp.release() } catch (e: Exception) { }
            speaking = false
            current = ""
            currentFile = ""
            Diag.warn("Audio", "play fail file=" + filename + " err=" + t.javaClass.simpleName + ":" + t.message +
                " musicMuted=" + MediaPause.isMuted())
            advanceLocked()
        }
    }
}
