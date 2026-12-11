package com.piperostool.services

import android.app.Activity
import android.app.NotificationManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.piperos.services.sdk.PiperServicesSdk

/** Opened through PiperOS Tool settings; intentionally not listed in the launcher. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var connectionDetails: TextView
    private lateinit var permissions: TextView
    private lateinit var logOutput: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val refreshLogs = object : Runnable {
        override fun run() {
            if (::logOutput.isInitialized) logOutput.text = RuntimeLog.read(this@MainActivity)
            handler.postDelayed(this, 1200L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(12, 18, 32)
        window.navigationBarColor = Color.rgb(12, 18, 32)
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(24))
            setBackgroundColor(Color.rgb(12, 18, 32))
        }
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)
        root.addView(scroll, ViewGroup.LayoutParams(-1, -1))
        content.addView(ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            contentDescription = getString(R.string.app_name)
        }, LinearLayout.LayoutParams(dp(76), dp(76)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        content.addView(label(getString(R.string.app_name), 25f, true, Color.WHITE), margin(top = 10, bottom = 4))
        content.addView(label(getString(R.string.app_version), 14f, false, 0xFFB9C8DC.toInt()))
        section(content, "TRẠNG THÁI DỊCH VỤ")
        status = label(getString(R.string.service_checking), 16f, true, Color.WHITE)
        connectionDetails = label("Services API 2 · đang chờ kiểm tra SDK và PiperOS Tool", 13f, false, 0xFFB9C8DC.toInt())
        content.addView(card(status, connectionDetails))
        content.addView(Button(this).apply {
            text = getString(R.string.check_host)
            setOnClickListener { checkHost() }
        }, margin(top = 12))
        section(content, "QUYỀN")
        val notificationsEnabled = if (Build.VERSION.SDK_INT >= 33) {
            getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        } else true
        permissions = label(
            "Services không yêu cầu quyền runtime để cung cấp Binder. Thông báo hệ thống: ${if (notificationsEnabled) "được bật" else "đang tắt trong cài đặt máy"}.",
            14f, false, 0xFFDBEAFE.toInt()
        )
        content.addView(card(permissions))
        section(content, "LOG THỰC TẾ")
        logOutput = label(RuntimeLog.read(this), 12f, false, 0xFFCBDAEE.toInt()).apply { setTextIsSelectable(true) }
        val logScroll = ScrollView(this).apply {
            isFillViewport = false
            isNestedScrollingEnabled = true
            addView(logOutput, ViewGroup.LayoutParams(-1, -2))
        }
        card().apply {
            addView(logScroll, LinearLayout.LayoutParams(-1, dp(220)))
            content.addView(this)
        }
        setContentView(root)
        RuntimeLog.add(this, "Dashboard mở · Services ${PiperOSServicesService.SERVICE_VERSION}")
        handler.post(refreshLogs)
        checkHost()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun checkHost() {
        status.text = getString(R.string.service_checking)
        val started = android.os.SystemClock.elapsedRealtime()
        PiperServicesSdk.request(this, PiperServicesSdk.OP_HEALTH) { response ->
            val serviceMs = android.os.SystemClock.elapsedRealtime() - started
            if (response.ok) {
                val host = response.values.getBoolean("piperostool_host_reachable")
                val hostMs = response.values.getLong("piperostool_host_latency_ms", -1L)
                val sdkVersion = response.values.getString("sdk_version") ?: "?"
                val sdkMs = response.values.getLong("sdk_latency_ms", -1L)
                status.text = getString(
                    R.string.service_available,
                    response.values.getString("service_version") ?: "?",
                    if (host) getString(R.string.host_installed) else getString(R.string.host_missing)
                )
                connectionDetails.text = "SDK $sdkVersion · ${sdkMs}ms · Services ${serviceMs}ms · PiperOS Tool ${if (host) "đã phản hồi" else "chưa phản hồi"} · ${hostMs}ms"
            } else {
                status.text = getString(R.string.service_unavailable, response.error ?: getString(R.string.unknown_error))
                connectionDetails.text = "Không xác thực được kết nối SDK/Services · ${serviceMs}ms"
            }
            RuntimeLog.add(this, "Health check · ${if (response.ok) "ok" else "failed"} · ${serviceMs}ms")
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(label(title, 13f, true, 0xFF72A7FF.toInt()), margin(top = 22, bottom = 8))
    }

    private fun card(vararg children: TextView): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            background = GradientDrawable().apply {
                setColor(0xFF182438.toInt())
                cornerRadius = 22f * resources.displayMetrics.density
                setStroke((1 * resources.displayMetrics.density).toInt(), 0xFF344660.toInt())
            }
        }
        children.forEachIndexed { index, child -> box.addView(child, if (index == 0) ViewGroup.LayoutParams(-1, -2) else margin(top = 6)) }
        return box
    }

    private fun label(value: String, size: Float, bold: Boolean, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        gravity = if (size >= 24f) Gravity.CENTER else Gravity.START
    }

    private fun margin(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = (top * resources.displayMetrics.density).toInt()
        bottomMargin = (bottom * resources.displayMetrics.density).toInt()
    }
}
