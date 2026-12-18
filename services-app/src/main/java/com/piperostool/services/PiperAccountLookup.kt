package com.piperostool.services

import android.content.Context
import android.os.Bundle
import android.util.Patterns
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import java.util.concurrent.TimeUnit

/** Runs only after the broker has verified the Tool caller and the SDK grant. */
internal object PiperAccountLookup {
    private const val APP_NAME = "piper-account-lookup"

    @Suppress("DEPRECATION")
    fun execute(context: Context, args: Bundle): Bundle {
        val email = args.getString("email").orEmpty().trim()
        val appId = args.getString("firebase_app_id").orEmpty()
        val apiKey = args.getString("firebase_api_key").orEmpty()
        val project = args.getString("firebase_project_id").orEmpty()
        if (email.length > 254 || !Patterns.EMAIL_ADDRESS.matcher(email).matches() ||
            appId.length !in 10..256 || apiKey.length !in 10..256 || project.length !in 3..128) {
            return error()
        }
        return try {
            val app = synchronized(this) {
                val existing = FirebaseApp.getApps(context).firstOrNull { it.name == APP_NAME }
                if (existing != null) {
                    require(existing.options.applicationId == appId && existing.options.apiKey == apiKey &&
                        existing.options.projectId == project)
                    existing
                } else {
                    FirebaseApp.initializeApp(context, FirebaseOptions.Builder()
                        .setApplicationId(appId).setApiKey(apiKey).setProjectId(project).build(), APP_NAME)
                }
            }
            val methods = Tasks.await(FirebaseAuth.getInstance(app).fetchSignInMethodsForEmail(email), 12, TimeUnit.SECONDS)
            // Email enumeration protection can return an empty list for an existing account.
            Bundle().apply {
                putBoolean("ok", true)
                putString("state", if (methods.signInMethods.orEmpty().isNotEmpty()) "existing" else "undetermined")
            }
        } catch (_: Exception) {
            error()
        }
    }

    private fun error() = Bundle().apply {
        putBoolean("ok", false)
        putString("error", "Firebase account lookup unavailable")
    }
}
