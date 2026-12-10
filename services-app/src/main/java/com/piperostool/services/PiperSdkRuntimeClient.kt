package com.piperostool.services

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import com.piperos.services.sdk.IPiperSdkRuntime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Services-to-SDK IPC. This makes the separately installed SDK runtime a real dependency. */
internal object PiperSdkRuntimeClient {
    private const val SDK_PACKAGE = "com.piperostool.sdk"
    private const val SDK_BIND_ACTION = "com.piper.os.sdk.action.BIND_RUNTIME"
    private const val SDK_SERVICE_CLASS = "com.piperostool.sdkdemo.PiperSdkRuntimeService"
    private const val SDK_ROOT_CERT_SHA256 = "3D2A1FDB37E6A8207D411529556928948B68A767D3D7119FF1E03BAA4916B3C4"
    private const val SDK_API_VERSION = 1
    private const val BIND_RETRY_DELAY_MS = 250L

    data class Status(val available: Boolean, val version: String? = null, val error: String? = null, val latencyMs: Long = 0L)

    fun check(context: Context): Status {
        val started = android.os.SystemClock.elapsedRealtime()
        if (!isTrustedPackage(context)) {
            return Status(false, error = "PiperOS SDK is missing or not trusted", latencyMs = android.os.SystemClock.elapsedRealtime() - started)
        }
        val latch = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val bound = AtomicBoolean(false)
        var result = Status(false, error = "PiperOS SDK runtime timed out")
        lateinit var connection: ServiceConnection
        fun finish(value: Status) {
            if (!finished.compareAndSet(false, true)) return
            result = value.copy(latencyMs = android.os.SystemClock.elapsedRealtime() - started)
            if (bound.compareAndSet(true, false)) runCatching { context.unbindService(connection) }
            latch.countDown()
        }
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val runtime = IPiperSdkRuntime.Stub.asInterface(binder)
                val response = runCatching { runtime?.health() ?: throw IllegalStateException("SDK returned no Binder") }
                    .getOrElse { Bundle().apply { putBoolean("ok", false); putString("error", it.message) } }
                val api = response.getInt("sdk_api_version", 0)
                val version = response.getString("sdk_version")
                val ok = response.getBoolean("ok") && api == SDK_API_VERSION && isVersionAtLeast(version, "1.0.3")
                finish(Status(ok, version,
                    if (ok) null else response.getString("error") ?: "PiperOS SDK 1.0.3 or newer is required"))
            }
            override fun onServiceDisconnected(name: ComponentName?) = finish(Status(false, error = "PiperOS SDK disconnected"))
            override fun onBindingDied(name: ComponentName?) = finish(Status(false, error = "PiperOS SDK binding died"))
            override fun onNullBinding(name: ComponentName?) = finish(Status(false, error = "PiperOS SDK returned no endpoint"))
        }
        val intent = Intent(SDK_BIND_ACTION).setComponent(ComponentName(SDK_PACKAGE, SDK_SERVICE_CLASS))
        var didBind = false
        var bindError: String? = null
        for (attempt in 0..1) {
            val bindResult = runCatching {
                context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            }
            if (bindResult.getOrDefault(false)) {
                didBind = true
                break
            }
            bindError = bindResult.exceptionOrNull()?.let {
                "PiperOS SDK bind failed: ${it.javaClass.simpleName}: ${it.message ?: "no detail"}"
            } ?: "PiperOS SDK bindService returned false for $SDK_SERVICE_CLASS"
            if (attempt == 0 && bindResult.exceptionOrNull() == null) Thread.sleep(BIND_RETRY_DELAY_MS)
        }
        if (!didBind) return Status(false, error = bindError, latencyMs = android.os.SystemClock.elapsedRealtime() - started)
        bound.set(true)
        if (!latch.await(2_500L, TimeUnit.MILLISECONDS)) {
            if (bound.compareAndSet(true, false)) runCatching { context.unbindService(connection) }
            return Status(false, error = "PiperOS SDK runtime timed out", latencyMs = android.os.SystemClock.elapsedRealtime() - started)
        }
        return result
    }

    private fun isVersionAtLeast(actual: String?, minimum: String): Boolean {
        val actualParts = Regex("\\d+").findAll(actual.orEmpty()).take(3).mapNotNull { it.value.toIntOrNull() }.toList()
        val minimumParts = Regex("\\d+").findAll(minimum).take(3).mapNotNull { it.value.toIntOrNull() }.toList()
        if (actualParts.size < 3 || minimumParts.size < 3) return false
        for (index in 0..2) if (actualParts[index] != minimumParts[index]) return actualParts[index] > minimumParts[index]
        return true
    }

    private fun isTrustedPackage(context: Context): Boolean {
        val digest = SDK_ROOT_CERT_SHA256.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return runCatching {
            context.packageManager.hasSigningCertificate(SDK_PACKAGE, digest, PackageManager.CERT_INPUT_SHA256)
        }.getOrDefault(false)
    }
}
