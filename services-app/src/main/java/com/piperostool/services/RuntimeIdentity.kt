package com.piperostool.services

import android.content.Context
import android.content.pm.PackageManager

/** Local identity check for this runtime before serving Binder requests. */
internal object RuntimeIdentity {
    private const val PACKAGE = "com.piperostool.services"
    private const val ROOT = "7524F93E859F83B87F68C1E42A25B5D8B9EAE81F130E28728A0DB658D756E473"
    fun verified(context: Context): Boolean = runCatching {
        if (context.packageName != PACKAGE) return@runCatching false
        val digest = ROOT.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        context.packageManager.hasSigningCertificate(PACKAGE, digest, PackageManager.CERT_INPUT_SHA256)
    }.getOrDefault(false)
}
