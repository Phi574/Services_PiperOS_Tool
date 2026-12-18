package com.piperostool.services

import android.app.Service
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import com.piperos.services.sdk.IPiperServices
import com.piperos.services.sdk.IPiperOSTool
import com.piperos.services.sdk.PiperServicesSdk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID

/** Separately signed IPC broker; private PiperOS app data never leaves the host application. */
class PiperOSServicesService : Service() {
    override fun onCreate() {
        super.onCreate()
        ServicesHealthAuditWork.schedule(this)
    }

    private val bridgeExecutor = Executors.newCachedThreadPool()
    private val retainedRootBindings = ConcurrentHashMap.newKeySet<ServiceConnection>()
    private val binder = object : IPiperServices.Stub() {
        override fun request(operation: String?, payload: Bundle?): Bundle {
            if (!RuntimeIdentity.verified(this@PiperOSServicesService)) return failure("Services signing identity is invalid")
            val op = operation.orEmpty()
            val result = when {
                op == PiperServicesSdk.OP_HEALTH && isTrustedHealthCaller() -> healthResponse()
                op == PiperServicesSdk.OP_HEALTH -> failure("Untrusted caller for PiperOS Services health")
                !isTrustedSdkRuntime() -> failure("Install the signed PiperOS SDK runtime to use Services")
                !isTrustedPiperOsAppCaller() -> failure("This operation is reserved for the signed PiperOS Tool app")
                op == PiperServicesSdk.OP_FEATURE_INVOKE -> executeFeatureRequest(payload ?: Bundle())
                op == PiperServicesSdk.OP_PHONE_ASSISTANT_STATUS -> executeFeatureRequest(featurePayload("phone_assistant", "status", payload))
                op == PiperServicesSdk.OP_PHONE_ASSISTANT_REFRESH -> executeFeatureRequest(featurePayload("phone_assistant", "refresh", payload))
                op == PiperServicesSdk.OP_UPDATE_ENQUEUE -> executeAuthorizedHostOperation(op, payload ?: Bundle(), "download")
                op == PiperServicesSdk.OP_UPDATE_CANCEL -> executeAuthorizedHostOperation(op, payload ?: Bundle(), "cancel")
                else -> forwardToPiperOsApp(op, payload ?: Bundle())
            }
            RuntimeLog.add(this@PiperOSServicesService, "${op.ifBlank { "unknown" }} · ${if (result.getBoolean("ok")) "ok" else "failed"}")
            return result
        }

        override fun getPiperOSTool(): IPiperOSTool? {
            if (!RuntimeIdentity.verified(this@PiperOSServicesService)) return null
            if (!isTrustedSdkRuntime() || !isTrustedPiperOsAppCaller()) {
                RuntimeLog.add(this@PiperOSServicesService, "feature_api · denied")
                return null
            }
            val api = forwardToPiperOsRoot()
            RuntimeLog.add(this@PiperOSServicesService, "feature_api · ${if (api != null) "connected" else "unavailable"}")
            return api
        }
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == PiperServicesSdk.ACTION_BIND) binder else null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notifications = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel("turbo_sound", getString(R.string.turbo_sound_channel), NotificationManager.IMPORTANCE_LOW)
        notifications.createNotificationChannel(channel)
        val notification = Notification.Builder(this, "turbo_sound")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.turbo_sound_channel))
            .setContentText(getString(R.string.turbo_sound_active))
            .setOngoing(true)
            .build()
        startForeground(4103, notification)
        if (!getSharedPreferences("turbo_sound_core", MODE_PRIVATE).getBoolean("enabled", false)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!TurboSoundEngine.restore(applicationContext)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        retainedRootBindings.toList().forEach { connection ->
            runCatching { unbindService(connection) }
        }
        retainedRootBindings.clear()
        bridgeExecutor.shutdownNow()
        TurboSoundEngine.release()
        super.onDestroy()
    }

    private fun healthResponse() = Bundle().apply {
        val sdkStatus = PiperSdkRuntimeClient.check(applicationContext)
        val sdkReady = sdkStatus.available
        val toolStatus = if (sdkReady) forwardToPiperOsApp(PiperServicesSdk.OP_HOST_HEALTH, Bundle()) else failure("SDK is not ready")
        val toolReady = toolStatus.getBoolean("ok")
        putBoolean("ok", sdkReady && toolReady)
        putInt("service_api_version", PiperServicesSdk.SERVICE_API_VERSION)
        putString("service_version", SERVICE_VERSION)
        putString("runtime_mode", "binder_on_demand")
        putInt("background_contract_revision", 1)
        putStringArrayList("capabilities", arrayListOf("phone_assistant", "app_updates", "turbo_sound"))
        putBoolean("sdk_runtime_installed", sdkReady)
        putString("sdk_version", sdkStatus.version)
        putLong("sdk_latency_ms", sdkStatus.latencyMs)
        if (!sdkReady) putString("error", sdkStatus.error ?: "Install the PiperOS SDK runtime to use Services")
        putBoolean("piperostool_host_installed", isPiperOsHostInstalled())
        putBoolean("piperostool_host_reachable", toolReady)
        putString("piperostool_host_version", toolStatus.getString("tool_version"))
        putInt("piperostool_api_version", toolStatus.getInt("tool_api_version", 0))
        putLong("piperostool_host_latency_ms", toolStatus.getLong("latency_ms", -1L))
        if (sdkReady && !toolReady) putString("error", toolStatus.getString("error") ?: "PiperOS Tool host is unavailable")
    }

    private fun isTrustedHealthCaller(): Boolean {
        val callers = packageManager.getPackagesForUid(Binder.getCallingUid()).orEmpty()
        return callers.any { caller ->
            val cert = when (caller) {
                packageName -> return@any true
                PIPEROS_PACKAGE -> HOST_ROOT_CERT_SHA256
                SDK_PACKAGE -> SDK_ROOT_CERT_SHA256
                else -> return@any false
            }
            val digest = cert.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            runCatching { packageManager.hasSigningCertificate(caller, digest, PackageManager.CERT_INPUT_SHA256) }.getOrDefault(false)
        }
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

    /** Every feature request is authorized by the separate SDK before the Tool Binder runs it. */
    private fun executeFeatureRequest(payload: Bundle): Bundle {
        val feature = PiperServicesSdk.Feature.values().firstOrNull {
            it.key == payload.getString(PiperServicesSdk.KEY_FEATURE)
        } ?: return failure("Unknown PiperOS feature")
        val action = payload.getString(PiperServicesSdk.KEY_ACTION).orEmpty()
        val arguments = payload.getBundle(PiperServicesSdk.KEY_ARGUMENTS)?.let(::Bundle) ?: Bundle()
        val operation = if (action == "authorize") arguments.getString(PiperServicesSdk.KEY_OPERATION).orEmpty() else action
        val requestId = UUID.randomUUID().toString()
        val grant = PiperSdkRuntimeClient.authorizeOperation(applicationContext, feature.key, operation, requestId)
        if (!grant.getBoolean("ok") || !grant.getBoolean("authorized") ||
            grant.getString("request_id") != requestId || grant.getString("feature") != feature.key ||
            grant.getString("operation") != operation || grant.getInt("sdk_api_version", 0) != PiperSdkRuntimeClient.SDK_API_VERSION) {
            return failure(grant.getString("error") ?: "PiperOS SDK denied this feature operation")
        }
        arguments.putString(PiperServicesSdk.KEY_OPERATION, operation)
        arguments.putString(PiperServicesSdk.KEY_REQUEST_ID, requestId)
        arguments.putBoolean(PiperServicesSdk.KEY_AUTHORIZED, true)
        if (feature == PiperServicesSdk.Feature.AUTHENTICATION && action == "lookup_email") {
            return PiperAccountLookup.execute(applicationContext, arguments)
        }
        if (feature == PiperServicesSdk.Feature.AUTHENTICATION && action == "authorize" &&
            operation in setOf("sign_in", "sign_up", "password_reset") && requiresNewTool()) {
            showToolUpdateNotice()
            return failure("PiperOS Tool 4.0.4 or newer is required for the new sign-in flow")
        }
        if (feature == PiperServicesSdk.Feature.TURBO_SOUND && action == "authorize") {
            return Bundle().apply {
                putBoolean("ok", true)
                putBoolean("authorized", true)
                putString("feature", feature.key)
                putString("operation", operation)
                putString(PiperServicesSdk.KEY_REQUEST_ID, requestId)
            }
        }
        if (feature == PiperServicesSdk.Feature.TURBO_SOUND && action != "authorize") {
            val result = try {
                TurboSoundEngine.execute(applicationContext, action, arguments)
            } catch (error: Exception) {
                android.util.Log.e("TurboSound", "Operation failed: $action", error)
                return failure(error.message ?: "Turbo Sound could not apply this operation")
            }
            if (result.getBoolean("ok") && action == "enable" && result.getBoolean("enabled")) {
                val started = runCatching {
                    startForegroundService(Intent(applicationContext, PiperOSServicesService::class.java))
                    true
                }.getOrDefault(false)
                if (!started) result.putBoolean("background_persistence_limited", true)
            } else if (result.getBoolean("ok") && action in setOf("enable", "configure", "reset") && !result.getBoolean("enabled")) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return result
        }
        return forwardFeatureToPiperOsApp(feature, action, arguments)
    }

    private fun requiresNewTool(): Boolean = runCatching {
        val info = packageManager.getPackageInfo("com.piper.os.tool", 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode < 129L else info.versionCode < 129
    }.getOrDefault(false)

    private fun showToolUpdateNotice() {
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(this) {
            if (lastUpdateNotice != 0L && now - lastUpdateNotice < 30_000L) return
            lastUpdateNotice = now
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(applicationContext, R.string.auth_tool_update_required,
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private var lastUpdateNotice = 0L

    private fun featurePayload(feature: String, action: String, arguments: Bundle?): Bundle = Bundle().apply {
        putString(PiperServicesSdk.KEY_FEATURE, feature)
        putString(PiperServicesSdk.KEY_ACTION, action)
        putBundle(PiperServicesSdk.KEY_ARGUMENTS, Bundle(arguments ?: Bundle()))
    }

    private fun executeAuthorizedHostOperation(operation: String, payload: Bundle, sdkOperation: String): Bundle {
        val requestId = UUID.randomUUID().toString()
        val grant = PiperSdkRuntimeClient.authorizeOperation(applicationContext, "app_updates", sdkOperation, requestId)
        if (!grant.getBoolean("ok") || !grant.getBoolean("authorized") || grant.getString("request_id") != requestId ||
            grant.getString("feature") != "app_updates" || grant.getString("operation") != sdkOperation ||
            grant.getInt("sdk_api_version", 0) != PiperSdkRuntimeClient.SDK_API_VERSION) {
            return failure(grant.getString("error") ?: "PiperOS SDK denied this update request")
        }
        payload.putString(PiperServicesSdk.KEY_OPERATION, sdkOperation)
        payload.putString(PiperServicesSdk.KEY_REQUEST_ID, requestId)
        payload.putBoolean(PiperServicesSdk.KEY_AUTHORIZED, true)
        return forwardToPiperOsApp(operation, payload)
    }

    private fun forwardFeatureToPiperOsApp(
        feature: PiperServicesSdk.Feature,
        action: String,
        arguments: Bundle
    ): Bundle {
        val latch = CountDownLatch(1)
        val result = AtomicReference<Bundle?>(null)
        lateinit var connection: ServiceConnection
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                bridgeExecutor.execute {
                    val response = runCatching {
                        val host = IPiperServices.Stub.asInterface(service)
                            ?: throw IllegalStateException("PiperOS Tool returned an invalid bridge")
                        val root = host.getPiperOSTool()
                            ?: throw IllegalStateException("PiperOS Tool feature Binder is unavailable")
                        if (root.apiVersion < PIPEROS_TOOL_API_VERSION) {
                            throw IllegalStateException("PiperOS Tool feature API is too old")
                        }
                        val invoke: (String, Bundle) -> Bundle = when (feature) {
                            PiperServicesSdk.Feature.AUTHENTICATION -> { a, b -> root.authentication.invoke(a, b) }
                            PiperServicesSdk.Feature.BROWSER -> { a, b -> root.browser.invoke(a, b) }
                            PiperServicesSdk.Feature.QR -> { a, b -> root.qr.invoke(a, b) }
                            PiperServicesSdk.Feature.MEDIA -> { a, b -> root.media.invoke(a, b) }
                            PiperServicesSdk.Feature.TWO_FACTOR -> { a, b -> root.twoFactor.invoke(a, b) }
                            PiperServicesSdk.Feature.FAKE_MAP_GPS -> { a, b -> root.fakeMapGps.invoke(a, b) }
                            PiperServicesSdk.Feature.VIEW_REMOTE -> { a, b -> root.viewRemote.invoke(a, b) }
                            PiperServicesSdk.Feature.ADB -> { a, b -> root.adb.invoke(a, b) }
                            PiperServicesSdk.Feature.FILES -> { a, b -> root.files.invoke(a, b) }
                            PiperServicesSdk.Feature.PHONE_ASSISTANT -> { a, b -> root.phoneAssistant.invoke(a, b) }
                            PiperServicesSdk.Feature.TURBO_SOUND -> { _, _ -> failure("Turbo Sound must execute inside PiperOS Services") }
                        }
                        invoke(action, Bundle(arguments))
                    }.getOrElse { failure(it.message ?: "PiperOS feature Binder request failed") }
                    result.set(response)
                    latch.countDown()
                }
            }
            override fun onServiceDisconnected(name: ComponentName?) { result.set(failure("PiperOS Tool disconnected")); latch.countDown() }
            override fun onBindingDied(name: ComponentName?) { result.set(failure("PiperOS Tool binding died")); latch.countDown() }
            override fun onNullBinding(name: ComponentName?) { result.set(failure("PiperOS Tool returned no feature Binder")); latch.countDown() }
        }
        val bound = runCatching {
            bindService(Intent(PiperOSServicesHost.ACTION_BIND_HOST).setPackage(PIPEROS_PACKAGE), connection, BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) return failure("PiperOS Tool is not installed or its feature Binder is unavailable")
        return try {
            if (!latch.await(HOST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) failure("Timed out waiting for the PiperOS feature operation")
            else result.get() ?: failure("PiperOS Tool returned no feature result")
        } finally {
            runCatching { unbindService(connection) }
        }
    }

    private fun forwardToPiperOsRoot(): IPiperOSTool? {
        val latch = CountDownLatch(1)
        val root = AtomicReference<IPiperOSTool?>(null)
        val failure = AtomicReference<String?>(null)
        lateinit var connection: ServiceConnection
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                bridgeExecutor.execute {
                    runCatching {
                        val host = IPiperServices.Stub.asInterface(service)
                            ?: throw IllegalStateException("PiperOS Tool returned an invalid root Binder")
                        root.set(host.getPiperOSTool())
                    }.onFailure { failure.set(it.message ?: "PiperOS Tool feature API failed") }
                    latch.countDown()
                }
            }
            override fun onServiceDisconnected(name: ComponentName?) { failure.set("PiperOS Tool disconnected"); latch.countDown() }
            override fun onBindingDied(name: ComponentName?) { failure.set("PiperOS Tool binding died"); latch.countDown() }
            override fun onNullBinding(name: ComponentName?) { failure.set("PiperOS Tool returned no Binder"); latch.countDown() }
        }
        val bound = runCatching {
            bindService(Intent(PiperOSServicesHost.ACTION_BIND_HOST).setPackage(PIPEROS_PACKAGE), connection, BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) return null
        var retained = false
        return try {
            if (!latch.await(HOST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                RuntimeLog.add(this, "feature_api · Tool bind timeout")
                null
            } else {
                failure.get()?.let { RuntimeLog.add(this, "feature_api · $it") }
                root.get()?.also {
                    // Keep the host Service alive while the caller uses its returned Binder.
                    retainedRootBindings += connection
                    retained = true
                }
            }
        } finally {
            if (!retained) runCatching { unbindService(connection) }
        }
    }

    private fun failure(message: String) = Bundle().apply {
        putBoolean("ok", false)
        putString("error", message)
    }

    companion object {
        const val SERVICE_VERSION = "1.0.6.PRE"
        private const val PIPEROS_TOOL_API_VERSION = 2
        const val SDK_API_VERSION = 2
        private const val PIPEROS_PACKAGE = "com.piper.os.tool"
        private const val SDK_PACKAGE = "com.piperostool.sdk"
        private const val SDK_ROOT_CERT_SHA256 = "3D2A1FDB37E6A8207D411529556928948B68A767D3D7119FF1E03BAA4916B3C4"
        private const val HOST_TIMEOUT_MS = 3_500L
        // SHA-256 of PiperOS Tool's established root certificate; its signing lineage remains trusted.
        private const val HOST_ROOT_CERT_SHA256 = "2146EE0C106ED02C127BCFFF4187C433D9FBDC310B8CE1FE0ED0184B33556B36"
    }
}

private object PiperOSServicesHost {
    const val ACTION_BIND_HOST = "com.piper.os.tool.action.BIND_PIPEROS_HOST"
}
