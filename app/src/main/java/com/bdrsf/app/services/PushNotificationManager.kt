package com.bdrsf.app.services

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.bdrsf.app.bridge.AndroidBridge
import com.bdrsf.app.bridge.WebBridgeContract
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject

class PushNotificationManager(
    private val activity: AppCompatActivity,
    private val getBridge: () -> AndroidBridge?,
    private val evaluateJs: (String) -> Unit
) {
    companion object {
        private const val PREFS_BATTERY_PROMPT = "bdrsf_battery_prompt_prefs"
        private const val KEY_BATTERY_PROMPTED = "battery_exemption_prompted"
    }

    private var isTokenReceiverRegistered = false
    private var isLivePushReceiverRegistered = false

    private val notificationPermissionLauncher: ActivityResultLauncher<String> =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            fetchAndSyncFcmToken()
            requestBatteryOptimizationExemptionIfNeeded()
        }

    private val newTokenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.bdrsf.app.ACTION_NEW_FCM_TOKEN") {
                val token = intent.getStringExtra("fcm_token").orEmpty()
                if (token.isNotBlank()) {
                    BdrsfFirebaseMessagingService.saveTokenLocally(activity.applicationContext, token)
                    pushTokenToWebView(token)
                }
            }
        }
    }

    private val livePushReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.bdrsf.app.ACTION_LIVE_PUSH_EVENT") {
                val title = intent.getStringExtra("title").orEmpty()
                val message = intent.getStringExtra("message").orEmpty()
                val type = intent.getStringExtra("type").orEmpty().ifBlank { "info" }
                val unread = intent.getIntExtra(
                    "unread_count",
                    BdrsfFirebaseMessagingService.getUnreadCount(activity.applicationContext)
                )
                BdrsfFirebaseMessagingService.applyLauncherBadge(activity.applicationContext, unread)
                getBridge()?.let { bridge ->
                    val script = WebBridgeContract.buildPushAlertScript(title, message, type)
                    bridge.evaluateJavascript(script)
                }
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun registerReceivers() {
        if (!isTokenReceiverRegistered) {
            val tokenFilter = IntentFilter("com.bdrsf.app.ACTION_NEW_FCM_TOKEN")
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    activity.registerReceiver(newTokenReceiver, tokenFilter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    activity.registerReceiver(newTokenReceiver, tokenFilter)
                }
                isTokenReceiverRegistered = true
            } catch (_: Exception) {
            }
        }

        if (!isLivePushReceiverRegistered) {
            val pushFilter = IntentFilter("com.bdrsf.app.ACTION_LIVE_PUSH_EVENT")
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    activity.registerReceiver(livePushReceiver, pushFilter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    activity.registerReceiver(livePushReceiver, pushFilter)
                }
                isLivePushReceiverRegistered = true
            } catch (_: Exception) {
            }
        }
    }

    fun unregisterReceivers() {
        if (isTokenReceiverRegistered) {
            try { activity.unregisterReceiver(newTokenReceiver) } catch (_: Exception) {}
            isTokenReceiverRegistered = false
        }
        if (isLivePushReceiverRegistered) {
            try { activity.unregisterReceiver(livePushReceiver) } catch (_: Exception) {}
            isLivePushReceiverRegistered = false
        }
    }

    fun requestPermissionAndSync() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        fetchAndSyncFcmToken()
        requestBatteryOptimizationExemptionIfNeeded()
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemptionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val powerManager = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                if (powerManager.isIgnoringBatteryOptimizations(activity.packageName)) return

                val prefs = activity.getSharedPreferences(PREFS_BATTERY_PROMPT, Context.MODE_PRIVATE)
                if (prefs.getBoolean(KEY_BATTERY_PROMPTED, false)) return
                prefs.edit().putBoolean(KEY_BATTERY_PROMPTED, true).apply()

                val batteryIntent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${activity.packageName}")
                )
                activity.startActivity(batteryIntent)
            } catch (_: Exception) {
            }
        }
    }

    fun fetchAndSyncFcmToken() {
        val saved = BdrsfFirebaseMessagingService.getSavedToken(activity.applicationContext)
        if (!saved.isNullOrBlank()) pushTokenToWebView(saved)

        try {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (!task.isSuccessful) return@addOnCompleteListener
                val token = task.result?.trim().orEmpty()
                if (token.isNotEmpty()) {
                    BdrsfFirebaseMessagingService.saveTokenLocally(activity.applicationContext, token)
                    pushTokenToWebView(token)
                }
            }
        } catch (_: Exception) {
        }
    }

    fun pushTokenToWebView(token: String) {
        if (token.isBlank()) return
        val escaped = JSONObject.quote(token)
        evaluateJs("(function(){ if (typeof window.bdrsfSyncFcmTokenToServer === 'function') { window.bdrsfSyncFcmTokenToServer($escaped); } })();")
    }

    fun restorePersistedLauncherBadge() {
        val currentUnread = BdrsfFirebaseMessagingService.getUnreadCount(activity.applicationContext)
        BdrsfFirebaseMessagingService.applyLauncherBadge(activity.applicationContext, currentUnread)
    }

    fun extractTargetUrl(sourceIntent: Intent?): String? {
        if (sourceIntent == null) return null
        val extras = sourceIntent.extras ?: return null
        val rawUrl = extras.getString("fcm_target_url")
            ?: extras.getString("url")
            ?: extras.getString("link_url")
            ?: sourceIntent.getStringExtra("fcm_target_url")
        val pageParam = extras.getString("page")
        val notifId = extras.getString("notif_id") ?: extras.getString("notification_id")

        val isFromPush = extras.getBoolean("from_notification", false) ||
            sourceIntent.action == "com.bdrsf.app.ACTION_OPEN_NOTIFICATION" ||
            sourceIntent.action == "FLUTTER_NOTIFICATION_CLICK" ||
            extras.containsKey("google.message_id") ||
            extras.containsKey("gcm.message_id") ||
            !rawUrl.isNullOrBlank() ||
            !pageParam.isNullOrBlank()

        return if (isFromPush) {
            BdrsfFirebaseMessagingService.resolveTargetUrl(rawUrl, pageParam, notifId)
        } else null
    }
}
