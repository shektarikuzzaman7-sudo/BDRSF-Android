// File: app/src/main/java/com/bdrsf/app/config/WebAppConfig.kt
package com.bdrsf.app.config

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView

/**
 * BDRSF সার্বজনীন ওয়েবভিউ কনফিগারেশন ও সেশন/ক্যাশ ম্যানেজার।
 */
object WebAppConfig {

    const val BASE_URL: String = "https://bdrsf.com"
    const val APP_USER_AGENT_TAG: String = "BDRSF-Android-NativeClient/1.0"
    const val JS_BRIDGE_NAME: String = "AndroidBridge"

    private const val CACHE_RESET_DELAY_MS = 3000L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var cacheModeResetRunnable: Runnable? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun applyDefaultSettings(context: Context, webView: WebView) {
        val settings: WebSettings = webView.settings

        // JavaScript ও স্টোরেজ ইঞ্জিন (লগইন সেশন স্থায়ী রাখতে DOM & Database আবশ্যক)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true

        // ভিউপোর্ট ও ডিসপ্লে অ্যাডজাস্টমেন্ট
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false

        // ক্যাশ পলিসি (ডিফল্ট অনলাইন-ফার্স্ট ক্যাশিং)
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        // ফাইল ও কনটেন্ট সিকিউরিটি
        settings.allowFileAccess = false
        settings.allowContentAccess = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

        // কাস্টম অ্যাপ ইউজার-এজেন্ট যুক্ত করা
        val defaultUserAgent: String = settings.userAgentString.orEmpty()
        if (!defaultUserAgent.contains(APP_USER_AGENT_TAG)) {
            settings.userAgentString = if (defaultUserAgent.isBlank()) {
                APP_USER_AGENT_TAG
            } else {
                "$defaultUserAgent $APP_USER_AGENT_TAG"
            }
        }

        // স্থায়ী কুকি পলিসি কনফিগারেশন
        setupPersistentCookies(webView)
    }

    /**
     * অ্যাপ কেটে দেওয়ার পরেও যাতে লগইন সেশন না হারায় সেজন্য পারসিস্টেন্ট কুকি চালু করা
     */
    private fun setupPersistentCookies(webView: WebView) {
        try {
            val cookieManager: CookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(webView, true)
            cookieManager.flush()
        } catch (_: Exception) {
        }
    }

    /**
     * র‍্যামে থাকা সেশন কুকি তাৎক্ষণিকভাবে ডিভাইসের ফিজিক্যাল স্টোরেজে সংরক্ষণ করে
     */
    fun syncCookies() {
        try {
            val cookieManager: CookieManager = CookieManager.getInstance()
            cookieManager.flush()
        } catch (_: Exception) {
        }
    }

    /**
     * লগইন সেশন বা কুকি নষ্ট না করে শুধুমাত্র ওয়েবসাইটের ক্যাশ (CSS, JS, HTML)
     * মেমোরি থেকে সম্পূর্ণ ডিলিট করে নো-ক্যাশ মোডে নতুন আপডেট লোড করে।
     */
    fun forceRefreshWithCacheBypass(webView: WebView) {
        try {
            webView.clearCache(true)
            webView.settings.cacheMode = WebSettings.LOAD_NO_CACHE
            webView.reload()

            cacheModeResetRunnable?.let { mainHandler.removeCallbacks(it) }
            val resetTask = Runnable {
                try {
                    webView.settings.cacheMode = WebSettings.LOAD_DEFAULT
                } catch (_: Exception) {
                }
            }
            cacheModeResetRunnable = resetTask
            mainHandler.postDelayed(resetTask, CACHE_RESET_DELAY_MS)
        } catch (_: Exception) {
            try {
                webView.reload()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * বর্তমান ইউআরএল হোমপেজ বা ড্যাশবোর্ড কি না তা যাচাই করে
     */
    fun isHomeOrDashboard(url: String?): Boolean {
        if (url.isNullOrBlank()) return true
        val cleanUrl = url.trimEnd('/')
        val baseClean = BASE_URL.trimEnd('/')
        if (cleanUrl == baseClean || cleanUrl == "$baseClean/index.php") {
            return true
        }
        return try {
            val uri = Uri.parse(url)
            val page = uri.getQueryParameter("page")
            page == "dashboard" || page == "home"
        } catch (_: Exception) {
            false
        }
    }
}
