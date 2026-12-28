package com.babyontv.tv

import android.content.Context

object Prefs {
    private const val FILE = "botv"
    private fun sp(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 端口兜底：历史版本在绑定失败时可能写入 -1，导致 localBase 变成非法地址 */
    fun localPort(c: Context): Int = sp(c).getInt("local_port", 8099).let { if (it in 1024..65535) it else 8099 }
    fun setLocalPort(c: Context, port: Int) {
        if (port !in 1024..65535) return
        sp(c).edit().putInt("local_port", port).apply()
    }

    fun localBase(c: Context): String = "http://127.0.0.1:" + localPort(c) + "/"

    fun onboarded(c: Context): Boolean = sp(c).getBoolean("onboarded", false)
    fun setOnboarded(c: Context, v: Boolean) = sp(c).edit().putBoolean("onboarded", v).apply()

    fun deviceName(c: Context): String =
        sp(c).getString("device_name", android.os.Build.MODEL ?: "客厅电视") ?: "客厅电视"
    fun setDeviceName(c: Context, v: String) = sp(c).edit().putString("device_name", v).apply()

    fun setServiceRunning(c: Context, v: Boolean) = sp(c).edit().putBoolean("service_running", v).apply()
}
