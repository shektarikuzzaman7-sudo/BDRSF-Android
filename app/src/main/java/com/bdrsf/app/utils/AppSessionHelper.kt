package com.bdrsf.app.utils

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.webkit.CookieManager
import com.bdrsf.app.config.WebAppConfig
import org.json.JSONObject

object AppSessionHelper {
    private const val KEY_REMEMBERED_LOGIN_ID = "verified_login_id"

    fun isInternetAvailable(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val network = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(network) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } else {
                @Suppress("DEPRECATION")
                cm.activeNetworkInfo?.isConnected == true
            }
        } catch (_: Exception) {
            true
        }
    }

    fun clearSessionCookiesPreservingLoginId() {
        try {
            val cookieManager = CookieManager.getInstance()
            val urlForCookies = WebAppConfig.BASE_URL
            val existingCookieStr = cookieManager.getCookie(urlForCookies).orEmpty()
            val preservedLoginId = existingCookieStr.split(";")
                .map { it.trim() }
                .firstOrNull { it.startsWith("$KEY_REMEMBERED_LOGIN_ID=") }
                ?.substringAfter("=")
                ?.trim()

            cookieManager.removeSessionCookies(null)
            if (!preservedLoginId.isNullOrBlank()) {
                cookieManager.setCookie(
                    urlForCookies,
                    "$KEY_REMEMBERED_LOGIN_ID=$preservedLoginId; path=/; SameSite=Lax"
                )
            }
            cookieManager.flush()
        } catch (_: Exception) {
        }
    }

    fun buildAppInfoJson(context: Context): JSONObject {
        val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        return JSONObject().apply {
            put("packageName", context.packageName)
            put("versionName", pInfo.versionName ?: "1.0.0")
            put(
                "versionCode",
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pInfo.longVersionCode
                else @Suppress("DEPRECATION") pInfo.versionCode.toLong()
            )
            put("osVersion", Build.VERSION.RELEASE)
            put("sdkVersion", Build.VERSION.SDK_INT)
            put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("isNative", true)
        }
    }
}
