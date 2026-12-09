package com.piperostool.services

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.piperos.services.sdk.PiperServicesSdk

class MainActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val padding = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(padding, padding, padding, padding)
        }
        root.addView(ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            contentDescription = getString(R.string.app_name)
        }, LinearLayout.LayoutParams((104 * resources.displayMetrics.density).toInt(), (104 * resources.displayMetrics.density).toInt()))
        root.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 24f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = padding / 2 })
        root.addView(TextView(this).apply {
            text = getString(R.string.app_version)
            textSize = 14f
            gravity = Gravity.CENTER
        })
        status = TextView(this).apply {
            text = getString(R.string.service_not_checked)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, padding, 0, padding)
        }
        root.addView(status)
        root.addView(Button(this).apply {
            text = getString(R.string.check_host)
            setOnClickListener { checkHost() }
        })
        setContentView(root)
        checkHost()
    }

    private fun checkHost() {
        status.text = getString(R.string.service_checking)
        PiperServicesSdk.request(this, PiperServicesSdk.OP_HEALTH) { response ->
            status.text = if (response.ok) {
                val host = if (response.values.getBoolean("piperostool_host_installed")) getString(R.string.host_installed) else getString(R.string.host_missing)
                getString(R.string.service_available, response.values.getString("service_version") ?: "?", host)
            } else {
                getString(R.string.service_unavailable, response.error ?: getString(R.string.unknown_error))
            }
        }
    }
}
