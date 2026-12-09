package com.piperos.services.sdk

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Client SDK for the separately installed PiperOS Services companion. */
object PiperServicesSdk {
    const val SDK_VERSION = "1.0.0.PRE"
    const val SERVICE_API_VERSION = 1
    const val SERVICES_PACKAGE = "com.piperostool.services"
    const val ACTION_BIND = "com.piper.os.services.action.BIND"

    const val OP_HEALTH = "health"
    const val OP_PHONE_ASSISTANT_STATUS = "phone_assistant_status"
    const val OP_PHONE_ASSISTANT_REFRESH = "phone_assistant_refresh"
    const val OP_UPDATE_ENQUEUE = "update_enqueue"
    const val OP_UPDATE_CANCEL = "update_cancel"

    data class Response(val ok: Boolean, val values: Bundle, val error: String? = null)
    data class Health(val available: Boolean, val apiVersion: Int, val serviceVersion: String? = null, val error: String? = null)

    private const val REQUEST_TIMEOUT_MS = 5_000L
    // SHA-256 of the PiperOS Services v1.0.0.PRE root signing certificate.
    private const val SERVICES_ROOT_CERT_SHA256 = "7524F93E859F83B87F68C1E42A25B5D8B9EAE81F130E28728A0DB658D756E473"
    private val callbacks = Executors.newCachedThreadPool()

    /** Bind, verify the Services signing lineage, and execute one request off the UI thread. */
    fun request(
        context: Context,
        operation: String,
        payload: Bundle = Bundle(),
        callback: (Response) -> Unit
    ) {
        val appContext = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        val completed = AtomicBoolean(false)
        val bound = AtomicBoolean(false)
        lateinit var connection: ServiceConnection

        fun finish(response: Response) {
            if (!completed.compareAndSet(false, true)) return
            main.removeCallbacksAndMessages(connection)
            if (bound.compareAndSet(true, false)) runCatching { appContext.unbindService(connection) }
            main.post { callback(response) }
        }

        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                callbacks.execute {
                    val response = try {
                        if (!isTrustedServicesPackage(appContext)) {
                            Response(false, Bundle(), "PiperOS Services is missing or its signing identity does not match")
                        } else {
                            val remote = IPiperServices.Stub.asInterface(binder)
                                ?: throw RemoteException("PiperOS Services returned an invalid Binder")
                            val result = remote.request(operation, Bundle(payload))
                            Response(
                                ok = result.getBoolean("ok"),
                                values = result,
                                error = result.getString("error")
                            )
                        }
                    } catch (error: Exception) {
                        Response(false, Bundle(), error.message ?: "PiperOS Services request failed")
                    }
                    finish(response)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                finish(Response(false, Bundle(), "PiperOS Services disconnected"))
            }

            override fun onBindingDied(name: ComponentName?) {
                finish(Response(false, Bundle(), "PiperOS Services binding died"))
            }

            override fun onNullBinding(name: ComponentName?) {
                finish(Response(false, Bundle(), "PiperOS Services returned no endpoint"))
            }
        }

        val timeout = Runnable {
            finish(Response(false, Bundle(), "PiperOS Services request timed out"))
        }
        val intent = Intent(ACTION_BIND).setPackage(SERVICES_PACKAGE)
        val didBind = runCatching {
            appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!didBind) {
            finish(Response(false, Bundle(), "PiperOS Services is not installed or available"))
            return
        }
        bound.set(true)
        main.postAtTime(timeout, connection, android.os.SystemClock.uptimeMillis() + REQUEST_TIMEOUT_MS)
    }

    /** Synchronous health probe. Call from a worker thread. */
    fun checkNow(context: Context, timeoutMs: Long = REQUEST_TIMEOUT_MS): Health {
        val latch = CountDownLatch(1)
        var health = Health(false, 0, error = "PiperOS Services check timed out")
        request(context, OP_HEALTH) { response ->
            health = if (!response.ok) {
                Health(false, 0, error = response.error ?: "PiperOS Services check failed")
            } else {
                val api = response.values.getInt("service_api_version", 0)
                Health(
                    available = api == SERVICE_API_VERSION,
                    apiVersion = api,
                    serviceVersion = response.values.getString("service_version"),
                    error = if (api == SERVICE_API_VERSION) null else "Service API version mismatch"
                )
            }
            latch.countDown()
        }
        if (!latch.await(timeoutMs.coerceIn(250L, REQUEST_TIMEOUT_MS + 1_000L), TimeUnit.MILLISECONDS)) {
            return Health(false, 0, error = "PiperOS Services check timed out")
        }
        return health
    }

    fun refreshPhoneAssistant(context: Context, callback: (Response) -> Unit = {}) =
        request(context, OP_PHONE_ASSISTANT_REFRESH, callback = callback)

    fun enqueueUpdate(context: Context, metadata: Bundle, callback: (Response) -> Unit = {}) =
        request(context, OP_UPDATE_ENQUEUE, metadata, callback)

    fun cancelUpdate(context: Context, metadata: Bundle, callback: (Response) -> Unit = {}) =
        request(context, OP_UPDATE_CANCEL, metadata, callback)

    private fun isTrustedServicesPackage(context: Context): Boolean {
        val pin = SERVICES_ROOT_CERT_SHA256
        if (pin.length != 64) return false
        val digest = runCatching { pin.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }.getOrNull() ?: return false
        return runCatching {
            context.packageManager.hasSigningCertificate(
                SERVICES_PACKAGE,
                digest,
                PackageManager.CERT_INPUT_SHA256
            )
        }.getOrDefault(false)
    }
}
