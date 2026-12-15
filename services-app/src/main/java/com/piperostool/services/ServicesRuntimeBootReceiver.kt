package com.piperostool.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restore the audit schedule after reboot or replacement. Binder starts on demand. */
class ServicesRuntimeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED || intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            ServicesHealthAuditWork.schedule(context.applicationContext)
        }
    }
}
