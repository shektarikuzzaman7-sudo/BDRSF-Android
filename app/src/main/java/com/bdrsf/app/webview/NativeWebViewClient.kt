// File: app/src/main/java/com/bdrsf/app/webview/NativeWebViewClient.kt
package com.bdrsf.app.webview

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.util.Log
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.bdrsf.app.config.AppSecurityConfig
import java.net.URISyntaxException
import java.util.Locale

/**
 * BDRSF নেটিভ ওয়েবভিউ ক্লায়েন্ট।
 * সুরক্ষিত URL রাউটিং, পেমেন্ট গেটওয়ে, থার্ড-পার্টি অ্যাপ স্কিম এবং মেইন-ফ্রেম এরর হ্যান্ডলিং নিয়ন্ত্রণ করে।
 */
class NativeWebViewClient(
    private val activity: Activity,
    private val onPageStartedListener: (() -> Unit)? = null,
    private val onPageFinishedListener: (() -> Unit)? = null,
    private val onErrorReceivedListener: ((errorCode: Int, description: String, failingUrl: String) -> Unit)? = null
) : WebViewClient() {

    companion object {
        private const val TAG = "NativeWebViewClient"
    }

    private fun isActivityAlive(): Boolean = !activity.isFinishing && !activity.isDestroyed

    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        val url = request?.url?.toString() ?: return false
        return handleCustomUrlRouting(view, url)
    }

    @Suppress("DEPRECATION")
    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return handleCustomUrlRouting(view, url)
    }

    /**
     * সার্বজনীন URL রাউটিং এবং স্কিম হ্যান্ডলার
     */
    private fun handleCustomUrlRouting(view: WebView?, url: String): Boolean {
        if (!isActivityAlive()) return true

        val uri = try {
            Uri.parse(url.trim())
        } catch (e: Exception) {
            Log.e(TAG, "Malformed URL: $url", e)
            return false
        }

        val scheme = uri.scheme?.lowercase(Locale.ROOT)?.trim().orEmpty()

        // ১. অনুমোদিত ইন্টারনাল ডোমেন হলে ওয়েবভিউতেই পেজ লোড হবে
        if (AppSecurityConfig.isWhitelistedUrl(url)) {
            return false
        }

        // ২. অনুমোদিত পেমেন্ট গেটওয়ে ডোমেইন (bKash, Nagad, SSLCommerz Web) হলে ওয়েবভিউতে চলবে
        if (AppSecurityConfig.isAllowedPaymentGateway(url)) {
            return false
        }

        // ৩. Android Intent Scheme হ্যান্ডলিং (বিকাশ, নগদ বা ব্যাংকিং অ্যাপ সরাসরি ওপেন হওয়া)
        if (scheme == "intent") {
            return try {
                val intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                val packageManager = activity.packageManager
                val resolveInfo = packageManager.resolveActivity(intent, 0)

                if (resolveInfo != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    activity.startActivity(intent)
                } else {
                    val fallbackUrl = intent.getStringExtra("browser_fallback_url")?.trim()
                    if (!fallbackUrl.isNullOrBlank() &&
                        (AppSecurityConfig.isWhitelistedUrl(fallbackUrl) ||
                            AppSecurityConfig.isAllowedPaymentGateway(fallbackUrl))
                    ) {
                        view?.loadUrl(fallbackUrl)
                    } else {
                        val appPackage = intent.`package`?.trim()
                        if (!appPackage.isNullOrBlank()) {
                            openGooglePlayStore(appPackage)
                        }
                    }
                }
                true
            } catch (e: URISyntaxException) {
                Log.e(TAG, "Intent URI syntax error: $url", e)
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to resolve intent scheme", e)
                true
            }
        }

        // ৪. অনুমোদিত এক্সটার্নাল কমিউনিকেশন স্কিম (WhatsApp, Tel, Mailto, SMS)
        if (AppSecurityConfig.isAllowedExternalScheme(url)) {
            return try {
                val externalIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(externalIntent)
                true
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(activity, "অ্যাপটি আপনার ডিভাইসে ইনস্টল করা নেই", Toast.LENGTH_SHORT).show()
                true
            } catch (e: Exception) {
                Log.e(TAG, "Error opening external scheme: $url", e)
                true
            }
        }

        // ৫. বাইরের সাধারণ http/https ওয়েব লিঙ্ক হলে বাহ্যিক ব্রাউজারে ওপেন হবে
        if (scheme == "http" || scheme == "https") {
            return try {
                val browserIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(browserIntent)
                true
            } catch (e: Exception) {
                Log.e(TAG, "Could not open browser for URL: $url", e)
                true
            }
        }

        return true
    }

    private fun openGooglePlayStore(packageName: String) {
        if (!isActivityAlive() || packageName.isBlank()) return
        try {
            val playIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(playIntent)
        } catch (_: ActivityNotFoundException) {
            try {
                val webIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=$packageName")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(webIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open Play Store web fallback for $packageName", e)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open Play Store for $packageName", e)
        }
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        if (isActivityAlive() && !url.isNullOrBlank() && url != "about:blank") {
            onPageStartedListener?.invoke()
        }
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        if (isActivityAlive()) {
            onPageFinishedListener?.invoke()
        }
    }

    override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
        super.onReceivedError(view, request, error)
        if (!isActivityAlive()) return
        if (request?.isForMainFrame == true) {
            val errorCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                error?.errorCode ?: -1
            } else {
                -1
            }
            if (errorCode == ERROR_UNSUPPORTED_SCHEME || errorCode == -1) return

            val errorDescription = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                error?.description?.toString() ?: "ইন্টারনেট সংযোগ বিচ্ছিন্ন রয়েছে"
            } else {
                "নেটওয়ার্ক সংযোগে ত্রুটি ঘটেছে"
            }
            val failingUrl = request.url?.toString().orEmpty()
            Log.e(TAG, "MainFrame Error: [$errorCode] $errorDescription on $failingUrl")
            onErrorReceivedListener?.invoke(errorCode, errorDescription, failingUrl)
        }
    }

    @Suppress("DEPRECATION")
    override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
        super.onReceivedError(view, errorCode, description, failingUrl)
        if (!isActivityAlive()) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            if (errorCode == -1) return
            val currentUrl = view?.url.orEmpty()
            if (failingUrl.isNullOrBlank() || failingUrl == currentUrl) {
                Log.e(TAG, "Legacy Web Error: [$errorCode] $description on $failingUrl")
                onErrorReceivedListener?.invoke(
                    errorCode,
                    description ?: "নেটওয়ার্ক সংযোগ ব্যর্থ হয়েছে",
                    failingUrl.orEmpty()
                )
            }
        }
    }

    override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
        super.onReceivedHttpError(view, request, errorResponse)
        if (!isActivityAlive()) return
        if (request?.isForMainFrame == true) {
            val statusCode = errorResponse?.statusCode ?: 0
            Log.e(TAG, "HTTP Error: $statusCode on ${request.url}")
            if (statusCode >= 500) {
                onErrorReceivedListener?.invoke(
                    statusCode,
                    "সার্ভার সাময়িকভাবে ব্যস্ত রয়েছে (HTTP $statusCode)",
                    request.url?.toString().orEmpty()
                )
            }
        }
    }

    override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
        Log.e(TAG, "SSL Certificate Error: ${error?.primaryError}. Aborting connection.")
        handler?.cancel()
    }
}
