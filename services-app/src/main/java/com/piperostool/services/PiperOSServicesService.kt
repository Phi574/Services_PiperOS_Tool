package com.piperostool.services

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import com.piperos.services.sdk.IPiperServices
import com.piperos.services.sdk.PiperServicesSdk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Separately signed IPC broker; private PiperOS app data never leaves the host application. */
class PiperOSServicesService : Service() {
    private val bridgeExecutor = Executors.newCachedThreadPool()
    private val binder = object : IPiperServices.Stub() {
        override fun request(operation: String?, payload: Bundle?): Bundle {
            val op = operation.orEmpty()
            val result = when {
                op == PiperServicesSdk.OP_HEALTH -> healthResponse()
                !isTrustedSdkRuntime() -> failure("Install the signed PiperOS SDK runtime to use Services")
                !isTrustedPiperOsAppCaller() -> failure("This operation is reserved for the signed PiperOS Tool app")
                else -> forwardToPiperOsApp(op, payload ?: Bundle())
            }
            RuntimeLog.add(this@PiperOSServicesService, "${op.ifBlank { "unknown" }} · ${if (result.getBoolean("ok")) "ok" else "failed"}")
            return result
        }
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == PiperServicesSdk.ACTION_BIND) binder else null

    private fun healthResponse() = Bundle().apply {
        val sdkStatus = PiperSdkRuntimeClient.check(applicationContext)
        val sdkReady = sdkStatus.available
        val toolStatus = if (sdkReady) forwardToPiperOsApp(PiperServicesSdk.OP_HOST_HEALTH, Bundle()) else failure("SDK is not ready")
        val toolReady = toolStatus.getBoolean("ok")
        putBoolean("ok", sdkReady && toolReady)
        putInt("service_api_version", PiperServicesSdk.SERVICE_API_VERSION)
        putString("service_version", SERVICE_VERSION)
        putStringArrayList("capabilities", arrayListOf("phone_assistant", "app_updates"))
        putBoolean("sdk_runtime_installed", sdkReady)
        putString("sdk_version", sdkStatus.version)
        putLong("sdk_latency_ms", sdkStatus.latencyMs)
        if (!sdkReady) putString("error", sdkStatus.error ?: "Install the PiperOS SDK runtime to use Services")
        putBoolean("piperostool_host_installed", isPiperOsHostInstalled())
        putBoolean("piperostool_host_reachable", toolReady)
        putString("piperostool_host_version", toolStatus.getString("tool_version"))
        putLong("piperostool_host_latency_ms", toolStatus.getLong("latency_ms", -1L))
        if (sdkReady && !toolReady) putString("error", toolStatus.getString("error") ?: "PiperOS Tool host is unavailable")
    }

    private fun isTrustedSdkRuntime(): Boolean = PiperSdkRuntimeClient.check(applicationContext).available

    private fun isPiperOsHostInstalled(): Boolean = runCatching {
        packageManager.getPackageInfo(PIPEROS_PACKAGE, 0)
        true
    }.getOrDefault(false)

    private fun isTrustedPiperOsAppCaller(): Boolean {
        val packages = packageManager.getPackagesForUid(Binder.getCallingUid()).orEmpty()
        if (PIPEROS_PACKAGE !in packages) return false
        val digest = HOST_ROOT_CERT_SHA256.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return runCatching {
            packageManager.hasSigningCertificate(PIPEROS_PACKAGE, digest, PackageManager.CERT_INPUT_SHA256)
        }.getOrDefault(false)
    }

    private fun forwardToPiperOsApp(operation: String, payload: Bundle): Bundle {
        val latch = CountDownLatch(1)
        val response = AtomicReference<Bundle>(null)
        lateinit var connection: ServiceConnection
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                bridgeExecutor.execute {
                    val result = runCatching {
                        val host = IPiperServices.Stub.asInterface(service)
                            ?: throw IllegalStateException("PiperOS Tool returned an invalid bridge")
                        host.request(operation, Bundle(payload))
                    }.getOrElse { failure(it.message ?: "Could not reach PiperOS Tool") }
                    response.set(result)
                    latch.countDown()
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                response.set(failure("PiperOS Tool disconnected"))
                latch.countDown()
            }
        }

        val bound = runCatching {
            bindService(
                Intent(PiperOSServicesHost.ACTION_BIND_HOST).setPackage(PIPEROS_PACKAGE),
                connection,
                BIND_AUTO_CREATE
            )
        }.getOrDefault(false)
        if (!bound) return failure("PiperOS Tool is not installed or its host bridge is unavailable")
        return try {
            if (!latch.await(HOST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                failure("Timed out waiting for PiperOS Tool")
            } else {
                response.get() ?: failure("PiperOS Tool returned no response")
            }
        } finally {
            runCatching { unbindService(connection) }
        }
    }

    private fun failure(message: String) = Bundle().apply {
        putBoolean("ok", false)
        putString("error", message)
    }

    companion object {
        const val SERVICE_VERSION = "1.0.2"
        private const val PIPEROS_PACKAGE = "com.piper.os.tool"
        private const val HOST_TIMEOUT_MS = 3_500L
        // SHA-256 of PiperOS Tool's established root certificate; its signing lineage remains trusted.
        private const val HOST_ROOT_CERT_SHA256 = "2146EE0C106ED02C127BCFFF4187C433D9FBDC310B8CE1FE0ED0184B33556B36"
    }
}

private object PiperOSServicesHost {
    const val ACTION_BIND_HOST = "com.piper.os.tool.action.BIND_PIPEROS_HOST"
}
